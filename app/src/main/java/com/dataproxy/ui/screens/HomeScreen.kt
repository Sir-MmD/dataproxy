package com.dataproxy.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bolt
import androidx.compose.material.icons.rounded.BrightnessAuto
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DarkMode
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.LightMode
import androidx.compose.material.icons.rounded.Lock
import androidx.compose.material.icons.rounded.Router
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dataproxy.network.ProxyNetworkProvider
import com.dataproxy.network.CellularTechMonitor
import com.dataproxy.network.NetworkMode
import com.dataproxy.service.ProxyService
import com.dataproxy.ui.components.PowerButton
import com.dataproxy.ui.components.PowerState
import com.dataproxy.ui.components.SpeedometerCard
import com.dataproxy.ui.components.StatusDot
import com.dataproxy.ui.components.TrafficStatsCard
import com.dataproxy.ui.theme.Accent
import com.dataproxy.ui.theme.Danger
import com.dataproxy.ui.theme.OutlineSoft
import com.dataproxy.ui.theme.OutlineStrong
import com.dataproxy.ui.theme.SurfaceLow
import com.dataproxy.ui.theme.TextMuted
import com.dataproxy.ui.theme.TextPrimary
import com.dataproxy.ui.theme.TextSecondary
import com.dataproxy.ui.theme.ThemeMode
import com.dataproxy.ui.theme.Warning
import com.dataproxy.ui.viewmodel.MainViewModel

@Composable
fun HomeScreen(
    viewModel: MainViewModel,
    onToggle: () -> Unit,
    onOpenListen: () -> Unit,
    onOpenDevices: () -> Unit,
    onOpenAuth: () -> Unit,
    onOpenAntiKill: () -> Unit,
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onHeaderClick: () -> Unit,
) {
    val serviceState by viewModel.serviceState.collectAsStateWithLifecycle()
    val totals by viewModel.totals.collectAsStateWithLifecycle()
    val maxConnections by viewModel.maxConnections.collectAsStateWithLifecycle()
    var showMaxConnectionsDialog by remember { mutableStateOf(false) }
    val rates by viewModel.rates.collectAsStateWithLifecycle()
    val rateUnit by viewModel.rateUnit.collectAsStateWithLifecycle()
    val cellular by viewModel.cellular.collectAsStateWithLifecycle()
    val cellularTech by viewModel.cellularTech.collectAsStateWithLifecycle()
    val bindAddress by viewModel.bindAddress.collectAsStateWithLifecycle()
    val port by viewModel.port.collectAsStateWithLifecycle()
    val networkMode by viewModel.networkMode.collectAsStateWithLifecycle()
    val authEnabled by viewModel.authEnabled.collectAsStateWithLifecycle()
    val devices by viewModel.devices.collectAsStateWithLifecycle()
    val activeDeviceCount = devices.count { it.activeConnections > 0 }

    val powerState = when (serviceState) {
        is ProxyService.State.Running -> PowerState.On
        is ProxyService.State.Starting -> PowerState.Starting
        is ProxyService.State.Paused -> PowerState.Paused
        is ProxyService.State.Error -> PowerState.Error
        else -> PowerState.Off
    }
    val statusLabel = when (val s = serviceState) {
        is ProxyService.State.Running -> "Online · ${s.bindAddress}:${s.port}"
        is ProxyService.State.Starting -> "Starting on ${s.bindAddress}:${s.port}"
        is ProxyService.State.Paused -> "Paused · ${s.bindAddress}:${s.port}"
        is ProxyService.State.Error -> s.message.take(60)
        else -> "Proxy offline"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 18.dp)
            .padding(top = 8.dp, bottom = 12.dp),
    ) {
        Header(
            cellular = cellular,
            tech = cellularTech,
            networkMode = networkMode,
            powerState = powerState,
            themeMode = themeMode,
            onCycleTheme = onCycleTheme,
            onNetworkClick = onHeaderClick,
            onOpenAntiKill = onOpenAntiKill,
        )
        Spacer(Modifier.height(10.dp))
        Box(
            modifier = Modifier.fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            PowerButton(
                state = powerState,
                statusLabel = statusLabel,
                pausedReason = (serviceState as? ProxyService.State.Paused)?.reason
                    ?.replaceFirstChar { it.lowercase() }.orEmpty(),
                onClick = onToggle,
            )
        }
        Spacer(Modifier.height(14.dp))
        SpeedometerCard(
            upBps = rates.upBps,
            downBps = rates.downBps,
            rateUnit = rateUnit,
            onCycleRateUnit = { viewModel.cycleRateUnit() },
        )
        Spacer(Modifier.height(10.dp))
        TrafficStatsCard(
            bytesUp = totals.bytesUp,
            bytesDown = totals.bytesDown,
            activeConnections = totals.active,
            maxConnections = maxConnections,
            onEditMaxConnections = { showMaxConnectionsDialog = true },
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NavTile(
                icon = Icons.Rounded.Router,
                title = "Listen",
                subtitle = "$bindAddress:$port",
                onClick = onOpenListen,
                modifier = Modifier.weight(1f),
            )
            NavTile(
                icon = Icons.Rounded.Devices,
                title = "Devices",
                subtitle = when {
                    devices.isEmpty() -> "none"
                    activeDeviceCount == 0 -> "${devices.size} seen"
                    activeDeviceCount == devices.size -> "$activeDeviceCount online"
                    else -> "$activeDeviceCount / ${devices.size} online"
                },
                onClick = onOpenDevices,
                modifier = Modifier.weight(1f),
            )
            NavTile(
                icon = Icons.Rounded.Lock,
                title = "Auth",
                subtitle = if (authEnabled) "required" else "disabled",
                onClick = onOpenAuth,
                modifier = Modifier.weight(1f),
            )
        }
        Spacer(Modifier.weight(1f))
        Footer()
    }

    if (showMaxConnectionsDialog) {
        MaxConnectionsDialog(
            current = maxConnections,
            onDismiss = { showMaxConnectionsDialog = false },
            onConfirm = { viewModel.setMaxConnections(it) },
        )
    }
}

@Composable
private fun Header(
    cellular: ProxyNetworkProvider.State,
    tech: CellularTechMonitor.TechState,
    networkMode: NetworkMode,
    powerState: PowerState,
    themeMode: ThemeMode,
    onCycleTheme: () -> Unit,
    onNetworkClick: () -> Unit,
    onOpenAntiKill: () -> Unit,
) {
    // Mobile data being off only matters when traffic is meant to use it.
    val pinned = networkMode == NetworkMode.CELLULAR
    val isOff = pinned && tech is CellularTechMonitor.TechState.DataOff
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(listOf(Accent, Color(0xFF1E9C70)))
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.Bolt,
                    contentDescription = null,
                    tint = Color.Black,
                    modifier = Modifier.size(18.dp),
                )
            }
            Spacer(Modifier.height(6.dp))
            ThemeToggleButton(themeMode = themeMode, onClick = onCycleTheme)
        }
        Spacer(Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "DataProxy",
                color = TextPrimary,
                style = MaterialTheme.typography.titleLarge.copy(
                    fontWeight = FontWeight.Bold,
                    fontSize = 20.sp,
                ),
            )
            // Subtitle becomes the off-banner when mobile data is off, so the
            // long phrase has space to breathe instead of fighting the corner.
            Text(
                text = when {
                    isOff -> "Mobile data is OFF"
                    networkMode == NetworkMode.WIFI -> "Proxy Over Wi-Fi"
                    networkMode == NetworkMode.AUTO -> "Proxy Over Default Network"
                    else -> "Socks5 Over Cellular"
                },
                color = if (isOff) Danger else TextMuted,
                style = MaterialTheme.typography.labelSmall,
            )
        }
        // In cellular mode this is purely device-cellular state. The other modes
        // show the mode instead: naming the carrier while traffic leaves over
        // Wi-Fi would say the opposite of what is happening. Tech needs
        // READ_BASIC_PHONE_STATE (auto-granted normal perm, API 33+) or
        // READ_PHONE_STATE (runtime, pre-33). Tapping the indicator re-opens
        // the perms dialog so the user can grant it after the fact.
        val dotColor = if (!pinned) when (powerState) {
            PowerState.On -> Accent
            PowerState.Starting, PowerState.Paused -> Warning
            else -> TextMuted
        } else when (tech) {
            is CellularTechMonitor.TechState.Tech -> Accent
            is CellularTechMonitor.TechState.OperatorOnly -> Accent
            CellularTechMonitor.TechState.DataOff -> Danger
            CellularTechMonitor.TechState.Unknown -> when (cellular) {
                is ProxyNetworkProvider.State.Available -> Accent
                ProxyNetworkProvider.State.Requesting -> Warning
                else -> TextMuted
            }
        }
        val label = if (!pinned) {
            if (networkMode == NetworkMode.WIFI) "WI-FI" else "AUTO"
        } else when (tech) {
            is CellularTechMonitor.TechState.Tech ->
                if (tech.operator.isBlank()) tech.label
                else "${tech.operator} · ${tech.label}"
            is CellularTechMonitor.TechState.OperatorOnly -> tech.operator
            CellularTechMonitor.TechState.DataOff -> "OFF"
            CellularTechMonitor.TechState.Unknown -> when (cellular) {
                is ProxyNetworkProvider.State.Available -> "MOBILE"
                ProxyNetworkProvider.State.Requesting -> "WAIT"
                else -> "-"
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onNetworkClick)
                    .padding(horizontal = 4.dp, vertical = 4.dp),
            ) {
                StatusDot(color = dotColor)
                Spacer(Modifier.width(6.dp))
                Text(
                    text = label,
                    color = if (isOff) Danger else TextSecondary,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontFamily = FontFamily.Monospace,
                        fontSize = if (label.length <= 6) 13.sp else 11.sp,
                    ),
                    maxLines = 1,
                )
            }
            Spacer(Modifier.height(6.dp))
            AntiKillChip(onClick = onOpenAntiKill)
        }
    }
}

@Composable
private fun AntiKillChip(onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(Accent.copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Icon(
            imageVector = Icons.Rounded.Shield,
            contentDescription = null,
            tint = Accent,
            modifier = Modifier.size(14.dp),
        )
        Spacer(Modifier.width(4.dp))
        Text(
            text = "Anti-Kill",
            color = Accent,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.Medium,
            ),
            maxLines = 1,
        )
    }
}

@Composable
private fun ThemeToggleButton(themeMode: ThemeMode, onClick: () -> Unit) {
    val icon = when (themeMode) {
        ThemeMode.System -> Icons.Rounded.BrightnessAuto
        ThemeMode.Light -> Icons.Rounded.LightMode
        ThemeMode.Dark -> Icons.Rounded.DarkMode
    }
    val description = when (themeMode) {
        ThemeMode.System -> "Theme: follow system"
        ThemeMode.Light -> "Theme: light"
        ThemeMode.Dark -> "Theme: dark"
    }
    Box(
        modifier = Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(SurfaceLow)
            .border(1.dp, OutlineSoft, CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = description,
            tint = TextSecondary,
            modifier = Modifier.size(20.dp),
        )
    }
}

@Composable
private fun NavTile(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceLow)
            .border(1.dp, OutlineSoft, RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = Accent,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.weight(1f))
            Icon(
                imageVector = Icons.Rounded.ChevronRight,
                contentDescription = null,
                tint = TextMuted,
                modifier = Modifier.size(16.dp),
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            text = title,
            color = TextPrimary,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = subtitle,
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
        )
    }
}

@Composable
private fun Footer() {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = "DataProxy",
                color = TextSecondary,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.SemiBold,
                ),
            )
            Spacer(Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .size(3.dp)
                    .clip(CircleShape)
                    .background(TextMuted),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "v1.5",
                color = TextMuted,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                ),
            )
        }
        Spacer(Modifier.height(2.dp))
        Text(
            text = "By Sir.MmD",
            color = TextMuted,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun MaxConnectionsDialog(
    current: Int,
    onDismiss: () -> Unit,
    onConfirm: (Int) -> Unit,
) {
    // Blank rather than "0" when already unlimited: a field showing "0"
    // reads as "closed to new connections", not "no cap".
    var text by remember { mutableStateOf(if (current > 0) current.toString() else "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceLow,
        titleContentColor = TextPrimary,
        textContentColor = TextSecondary,
        title = { Text("Max connections", fontWeight = FontWeight.SemiBold) },
        text = {
            Column {
                Text(
                    "Caps how many connections the proxy admits at once, SOCKS5 " +
                        "and HTTP together. " +
                        "Leave blank or 0 for no cap. Applies to new connections " +
                        "immediately, no restart needed.",
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { v -> text = v.filter { it.isDigit() }.take(6) },
                    placeholder = { Text("∞") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = TextStyle(
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        color = TextPrimary,
                    ),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Accent,
                        unfocusedBorderColor = OutlineStrong,
                        focusedLabelColor = Accent,
                        unfocusedLabelColor = TextSecondary,
                        cursorColor = Accent,
                        focusedTextColor = TextPrimary,
                        unfocusedTextColor = TextPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onConfirm(text.toIntOrNull() ?: 0)
                onDismiss()
            }) {
                Text("Save", color = Accent, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextSecondary)
            }
        },
    )
}
