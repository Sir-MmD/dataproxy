package com.dataproxy.proxy

import java.util.concurrent.atomic.AtomicInteger

/**
 * One admission count shared by the SOCKS5 and HTTP listeners.
 *
 * The cap the user sets is for the app, not per listener, and it exists to
 * bound relay threads, which both listeners draw from the same pool. Separate
 * counters would quietly admit twice what the Active tile shows as the limit.
 *
 * Build a new one per start/stop cycle. Connections from a stopped cycle keep
 * unwinding for a while and release their slots late, which must not be
 * credited to the cycle that replaced it.
 *
 * [maxConnections] is read on every attempt, so changing the cap while the
 * proxy runs applies to the next connection. 0 or less means unlimited.
 */
class ConnectionLimiter(private val maxConnections: () -> Int) {
    private val live = AtomicInteger(0)

    /** Takes a slot if one is free. Every success needs exactly one [release]. */
    fun tryAcquire(): Boolean {
        val cap = maxConnections()
        // Compare-and-set rather than check-then-increment: two accept loops
        // call this at once and could otherwise both take the last slot.
        while (true) {
            val n = live.get()
            if (cap > 0 && n >= cap) return false
            if (live.compareAndSet(n, n + 1)) return true
        }
    }

    fun release() {
        live.decrementAndGet()
    }
}
