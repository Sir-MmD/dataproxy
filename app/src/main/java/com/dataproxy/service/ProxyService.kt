package com.dataproxy.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.dataproxy.MainActivity
import com.dataproxy.R
import com.dataproxy.network.CellularNetworkProvider
import com.dataproxy.network.NetworkMode
import com.dataproxy.network.PlatformNetworkProvider
import com.dataproxy.network.ProxyNetworkProvider
import com.dataproxy.proxy.AuthConfig
import com.dataproxy.proxy.ConnectionLimiter
import com.dataproxy.proxy.ConnectionRegistry
import com.dataproxy.proxy.HttpProxyServer
import com.dataproxy.proxy.Socks5Server
import com.dataproxy.proxy.SpeedSampler
import com.dataproxy.util.ByteFormatter
import com.dataproxy.util.RateUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.IOException

/**
 * Long-lived host for the SOCKS5 listener and the optional HTTP one.
 *
 * Foreground because:
 * 1. We need to keep TCP accept loops + worker threads alive when the UI
 *    goes away.
 * 2. We hold an outbound [android.net.Network] reference, that gets revoked
 *    if the process drops out of the foreground importance bucket.
 *
 * UI binds with [LocalBinder] for state and start/stop control; everything
 * survives unbind because we [startForeground].
 */
class ProxyService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * Incremented by every [fullCleanup], i.e. on every start AND every stop.
     * Bumping only on start would leave a stop-with-no-restart exposed: a
     * stale onFatal would still match the current cycle and flip the UI from
     * Stopped to Error after the user deliberately stopped.
     *
     * A Socks5Server's accept loop can be
     * descheduled mid-teardown and resume after a stop+restart has already
     * completed; its onFatal would then tear down the server that replaced it,
     * leaving the UI in Error with a healthy proxy killed underneath. The
     * server's own latch narrows that to a single statement, this closes it,
     * because the check is on live service state rather than on the dead
     * server's fields.
     */
    private val cycleId = java.util.concurrent.atomic.AtomicLong(0L)

    // Lazy singletons, one per network mode, reused by every start/stop cycle.
    // Never rebuilt per cycle: see PlatformNetworkProvider for the race.
    private val cellular by lazy { CellularNetworkProvider(applicationContext) }
    private val wifi by lazy { PlatformNetworkProvider(applicationContext, NetworkMode.WIFI) }
    private val auto by lazy { PlatformNetworkProvider(applicationContext, NetworkMode.AUTO) }
    private val registry = ConnectionRegistry()
    private val sampler = SpeedSampler()

    private var server: Socks5Server? = null
    private var httpServer: HttpProxyServer? = null
    /** The provider the current cycle started, for [fullCleanup] to stop. */
    private var outbound: ProxyNetworkProvider? = null
    /** Fixed for the length of a cycle, the setting is locked while running. */
    @Volatile private var mode: NetworkMode = NetworkMode.CELLULAR
    private var startJob: Job? = null
    private var publishJob: Job? = null
    private var networkWatchJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val _state = MutableStateFlow<State>(State.Stopped)
    val state: StateFlow<State> = _state.asStateFlow()
    val devices: StateFlow<List<ConnectionRegistry.DeviceSummary>> = registry.devices
    val totals: StateFlow<ConnectionRegistry.Totals> = registry.totals
    val rates: StateFlow<SpeedSampler.Rates> = sampler.rates
    // Computed: defers cellular's by-lazy init until first read (post-onCreate).
    val cellularState: StateFlow<ProxyNetworkProvider.State> get() = cellular.state

    sealed interface State {
        data object Stopped : State
        data class Starting(val bindAddress: String, val port: Int) : State
        data class Running(val bindAddress: String, val port: Int) : State
        /** Listeners still bound; the outbound network is gone, so connects fail. */
        data class Paused(val bindAddress: String, val port: Int, val reason: String) : State
        data class Error(val message: String, val kind: ErrorKind = ErrorKind.Generic) : State

        enum class ErrorKind { Generic, MobileDataUnavailable, BindFailed }
    }

    inner class LocalBinder : Binder() {
        val service: ProxyService get() = this@ProxyService
    }

    private val binder = LocalBinder()

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                val addr = intent.getStringExtra(EXTRA_BIND_ADDRESS) ?: "0.0.0.0"
                val port = intent.getIntExtra(EXTRA_PORT, DEFAULT_PORT)
                startProxy(addr, port)
            }
            ACTION_STOP -> {
                stopProxy()
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        stopProxy()
        scope.coroutineContext[Job]?.cancel()
    }

    // ----------------------------------------------------------------- control

    fun startProxy(bindAddress: String, port: Int) {
        when (_state.value) {
            is State.Running, is State.Starting, is State.Paused -> return
            is State.Stopped, is State.Error -> Unit
        }

        // Clear-state + kill: wipe everything from any previous cycle before
        // we touch the network again. Idempotent on a clean slate.
        fullCleanup()
        val myCycle = cycleId.get()

        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        val cycleMode = NetworkMode.fromKey(prefs.getString(PREF_NETWORK_MODE, null))
        val httpEnabled = prefs.getBoolean(PREF_HTTP_ENABLED, false)
        val httpPort = prefs.getInt(PREF_HTTP_PORT, DEFAULT_HTTP_PORT)
        mode = cycleMode

        _state.value = State.Starting(bindAddress, port)
        // Ahead of every early exit below. BootReceiver gets here through
        // startForegroundService(), and returning without this call crashes the
        // app with ForegroundServiceDidNotStartInTimeException.
        startForegroundNow(bindAddress, port)

        if (httpEnabled && httpPort == port) {
            failStart("SOCKS5 and HTTP can't share port $port", State.ErrorKind.BindFailed)
            return
        }

        val network: ProxyNetworkProvider = when (cycleMode) {
            NetworkMode.CELLULAR -> cellular
            NetworkMode.WIFI -> wifi
            NetworkMode.AUTO -> auto
        }
        outbound = network
        try {
            network.start()
        } catch (e: RuntimeException) {
            // Too many outstanding requests, or a vendor permission quirk.
            Log.e(TAG, "network request failed", e)
            failStart("Android refused the network request")
            return
        }
        startJob = scope.launch {
            val net = network.awaitAvailable(15_000L)
            if (cycleId.get() != myCycle || _state.value !is State.Starting) return@launch
            if (net == null) {
                when (cycleMode) {
                    NetworkMode.CELLULAR -> failStart(
                        "Mobile data is unavailable. Turn it on to start the proxy.",
                        State.ErrorKind.MobileDataUnavailable,
                    )
                    NetworkMode.WIFI -> failStart("Wi-Fi is not connected")
                    NetworkMode.AUTO -> failStart("No network connection")
                }
                return@launch
            }
            // New per cycle and shared by both listeners, see ConnectionLimiter.
            val limiter = ConnectionLimiter(::currentMaxConnections)
            val onFatal: (Throwable) -> Unit = { e ->
                if (cycleId.get() == myCycle) {
                    // The listener can die after a successful bind (the accept
                    // loop giving up), so only report BindFailed when the bind
                    // is actually what failed, otherwise the UI blames the
                    // listen address for something unrelated.
                    //
                    // Keyed on Starting, not Running: a bind failure is only
                    // observable while starting. Testing for Running would
                    // send the Paused case (network dropped, listener still
                    // bound, accept loop then dies) down the BindFailed branch
                    // and blame an address that bound successfully long ago.
                    failStart(
                        e.message ?: "Listener failed",
                        if (_state.value is State.Starting) State.ErrorKind.BindFailed
                        else State.ErrorKind.Generic,
                    )
                }
            }
            val srv = Socks5Server(
                bindAddress = bindAddress,
                port = port,
                network = network,
                registry = registry,
                onFatal = onFatal,
                authProvider = ::currentAuthConfig,
                limiter = limiter,
            )
            server = srv
            srv.start()
            // Everything from the staleness check above to here is
            // non-suspending, so cancelling startJob cannot stop it. A Stop
            // landing in that window ran fullCleanup() while srv.running was
            // still false, so server?.stop() early-returned and then nulled
            // the field, leaving a bound, accepting listener on the port with
            // nothing holding a reference to it. Only a force-stop cleared it,
            // and tapping Stop during the 15s network wait is the ordinary
            // way to hit it. Re-check the cycle now that the outcome is known.
            if (cycleId.get() != myCycle) {
                // Deliberately does NOT null `server`: this coroutine is the
                // stale one, so a write here could land after a successor has
                // already stored its own instance and would orphan it,
                // exactly the bug being fixed. The next fullCleanup() stops
                // this (a no-op once stopped) and clears the field safely.
                srv.stop()
                return@launch
            }
            // Bind failed: onFatal has already reported it and cleaned up.
            if (!srv.running) return@launch

            if (httpEnabled) {
                val http = HttpProxyServer(
                    bindAddress = bindAddress,
                    port = httpPort,
                    network = network,
                    registry = registry,
                    // Names the port, or the message would be read as being
                    // about the SOCKS5 address shown on Home.
                    onFatal = { e -> onFatal(IOException("HTTP port $httpPort: ${e.message}", e)) },
                    authProvider = ::currentAuthConfig,
                    limiter = limiter,
                )
                httpServer = http
                http.start()
                // Same stale-cycle window as above, and the same rule: stop the
                // local instances, never the fields, which may by now belong to
                // a successor.
                if (cycleId.get() != myCycle) {
                    http.stop()
                    srv.stop()
                    return@launch
                }
                if (!http.running) return@launch
            }

            _state.value = State.Running(bindAddress, port)
            acquireWakeLock()
            startSampling()
            startNetworkWatch(network, bindAddress, port)
            updateNotification(bindAddress, port, totals.value, rates.value)
        }
    }

    /** Report an error and tear the cycle down, leaving the service startable. */
    private fun failStart(message: String, kind: State.ErrorKind = State.ErrorKind.Generic) {
        _state.value = State.Error(message, kind)
        fullCleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    fun stopProxy() {
        _state.value = State.Stopped
        fullCleanup()
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    /**
     * Cancel every coroutine, close both servers, unregister the network
     * callback, and reset counters. Called on both start (to wipe leftover
     * state) and stop. Idempotent.
     */
    private fun fullCleanup() {
        cycleId.incrementAndGet()
        startJob?.cancel(); startJob = null
        publishJob?.cancel(); publishJob = null
        networkWatchJob?.cancel(); networkWatchJob = null
        httpServer?.stop(); httpServer = null
        server?.stop(); server = null
        outbound?.stop(); outbound = null
        registry.reset()
        sampler.reset()
        releaseWakeLock()
    }

    /**
     * Listen for the outbound network dropping while the proxy is up.
     * Drop → Paused (listeners stay, new connects fail until it is back).
     * Recovery → back to Running.
     */
    private fun startNetworkWatch(network: ProxyNetworkProvider, addr: String, port: Int) {
        networkWatchJob?.cancel()
        networkWatchJob = scope.launch {
            network.state.collect { ns ->
                val cur = _state.value
                when (ns) {
                    is ProxyNetworkProvider.State.Available -> {
                        if (cur is State.Paused) {
                            _state.value = State.Running(addr, port)
                            updateNotification(addr, port, totals.value, rates.value)
                        }
                    }
                    is ProxyNetworkProvider.State.Lost,
                    is ProxyNetworkProvider.State.Unavailable -> {
                        if (cur is State.Running) {
                            _state.value = State.Paused(
                                addr, port,
                                when (mode) {
                                    NetworkMode.CELLULAR -> "Waiting for mobile data"
                                    NetworkMode.WIFI -> "Waiting for Wi-Fi"
                                    NetworkMode.AUTO -> "Waiting for a network"
                                },
                            )
                            updateNotification(addr, port, totals.value, rates.value)
                        }
                    }
                    else -> Unit
                }
            }
        }
    }

    // -------------------------------------------------------------- foreground

    private fun startForegroundNow(addr: String, port: Int) {
        val notif = buildNotification(addr, port, totals.value, rates.value)
        if (Build.VERSION.SDK_INT >= 34) {
            // specialUse (not dataSync): dataSync foreground services can't be
            // started from a BOOT_COMPLETED receiver on Android 15+, which would
            // break auto-start-on-boot. specialUse is exempt from that rule and
            // works for both UI-initiated and boot-initiated starts. DataProxy
            // ships via GitHub, not Play, so the Play specialUse review gate
            // (which doesn't affect runtime) is a non-issue. See BootReceiver.
            startForeground(
                NOTIF_ID,
                notif,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun startSampling() {
        publishJob = scope.launch {
            while (true) {
                val (up, down) = registry.snapshotBytes()
                sampler.sample(up, down)
                registry.publish()
                when (val s = _state.value) {
                    is State.Running -> updateNotification(s.bindAddress, s.port, totals.value, rates.value)
                    is State.Paused -> updateNotification(s.bindAddress, s.port, totals.value, rates.value)
                    else -> Unit
                }
                delay(1000L)
            }
        }
    }

    private fun updateNotification(
        addr: String, port: Int,
        totals: ConnectionRegistry.Totals,
        rates: SpeedSampler.Rates,
    ) {
        val mgr = getSystemService(NotificationManager::class.java)
        mgr.notify(NOTIF_ID, buildNotification(addr, port, totals, rates))
    }

    private fun buildNotification(
        addr: String, port: Int,
        totals: ConnectionRegistry.Totals,
        rates: SpeedSampler.Rates,
    ): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stopIntent = PendingIntent.getService(
            this, 1,
            Intent(this, ProxyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val paused = _state.value as? State.Paused
        val title = if (paused != null) "DataProxy · paused" else "DataProxy · $addr:$port"
        val rateUnit = RateUnit.fromKey(
            getSharedPreferences(PREFS_NAME, MODE_PRIVATE).getString(PREF_RATE_UNIT, null)
        )
        // Cellular is what the app is for and goes unlabelled. Anything else
        // is called out, traffic is not leaving where people expect it to.
        val via = when (mode) {
            NetworkMode.CELLULAR -> ""
            NetworkMode.WIFI -> "Wi-Fi  ·  "
            NetworkMode.AUTO -> "Auto  ·  "
        }
        val sub = paused?.reason
            ?: "$via${totals.active} conn  ·  ↑${rateText(rates.upBps, rateUnit)}  ↓${rateText(rates.downBps, rateUnit)}"
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_proxy)
            .setContentTitle(title)
            .setContentText(sub)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setContentIntent(openIntent)
            .addAction(R.drawable.ic_power, "Stop", stopIntent)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun ensureChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "DataProxy",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Ongoing proxy status"
                setShowBadge(false)
                enableVibration(false)
                enableLights(false)
            }
            mgr.createNotificationChannel(ch)
        }
    }

    private fun rateText(bytesPerSec: Long, unit: RateUnit): String {
        val (number, label) = ByteFormatter.rate(bytesPerSec, unit)
        return "$number$label"
    }

    /**
     * Read auth settings live from the same shared prefs the UI writes to.
     * Each new connection, SOCKS5 or HTTP, re-reads, so toggling auth on the
     * Auth screen takes effect without restarting the proxy.
     */
    private fun currentAuthConfig(): AuthConfig {
        val prefs = getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
        return AuthConfig(
            enabled = prefs.getBoolean(PREF_AUTH_ENABLED, false),
            username = prefs.getString(PREF_AUTH_USERNAME, "") ?: "",
            password = prefs.getString(PREF_AUTH_PASSWORD, "") ?: "",
        )
    }

    /**
     * Read the connection cap live, same reasoning as [currentAuthConfig]:
     * [ConnectionLimiter] calls this on every accept(), so raising or lowering
     * it from the Active tile takes effect immediately, no restart.
     */
    private fun currentMaxConnections(): Int =
        getSharedPreferences(PREFS_NAME, MODE_PRIVATE)
            .getInt(PREF_MAX_CONNECTIONS, Socks5Server.DEFAULT_MAX_CONNECTIONS)

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "DataProxy::ProxyWakeLock",
        ).apply { setReferenceCounted(false); acquire() }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }

    companion object {
        const val ACTION_START = "com.dataproxy.ACTION_START"
        const val ACTION_STOP = "com.dataproxy.ACTION_STOP"
        const val EXTRA_BIND_ADDRESS = "extra.bindAddress"
        const val EXTRA_PORT = "extra.port"
        const val DEFAULT_PORT = 1080
        const val DEFAULT_HTTP_PORT = 8080

        private const val TAG = "ProxyService"
        private const val CHANNEL_ID = "dataproxy.status"
        private const val NOTIF_ID = 1001

        // Mirrored by [com.dataproxy.ui.viewmodel.MainViewModel], must match.
        const val PREFS_NAME = "dataproxy_prefs"
        const val PREF_AUTH_ENABLED = "auth_enabled"
        const val PREF_AUTH_USERNAME = "auth_username"
        const val PREF_AUTH_PASSWORD = "auth_password"
        // 0 means unlimited; see Socks5Server.DEFAULT_MAX_CONNECTIONS for the
        // default applied when this key is absent.
        const val PREF_MAX_CONNECTIONS = "max_connections"
        // Last-chosen listen address + port. Written by MainViewModel; read by
        // BootReceiver so an auto-start uses the same endpoint as the UI.
        const val PREF_BIND_ADDRESS = "bind_address"
        const val PREF_PORT = "port"
        // Written by MainViewModel; read by startProxy itself, so a boot start
        // picks them up without BootReceiver having to pass them along.
        const val PREF_HTTP_ENABLED = "http_enabled"
        const val PREF_HTTP_PORT = "http_port"
        const val PREF_NETWORK_MODE = "network_mode"
        // Written by MainViewModel; read here fresh on every notification
        // rebuild so a toggle made while the proxy is running takes effect
        // on the next update without a restart.
        const val PREF_RATE_UNIT = "rate_unit"

        fun startIntent(ctx: Context, addr: String, port: Int) =
            Intent(ctx, ProxyService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_BIND_ADDRESS, addr)
                .putExtra(EXTRA_PORT, port)

        fun stopIntent(ctx: Context) =
            Intent(ctx, ProxyService::class.java).setAction(ACTION_STOP)
    }
}
