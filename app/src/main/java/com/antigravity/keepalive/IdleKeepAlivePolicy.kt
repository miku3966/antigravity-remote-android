package com.antigravity.keepalive

/**
 * Pure time-window calculations for automatic idle power-saving fallback.
 */
object IdleKeepAlivePolicy {
    const val DEFAULT_IDLE_TIMEOUT_MS: Long = 20L * 60L * 1000L
    const val ACTIVITY_HEARTBEAT_DEBOUNCE_MS: Long = 30L * 1000L

    fun remainingMs(
        lastActivityElapsedMs: Long,
        nowElapsedMs: Long,
        timeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
    ): Long {
        if (timeoutMs <= 0L) return 0L
        val elapsed = (nowElapsedMs - lastActivityElapsedMs).coerceAtLeast(0L)
        return (timeoutMs - elapsed).coerceAtLeast(0L)
    }

    fun isIdleExpired(
        lastActivityElapsedMs: Long,
        nowElapsedMs: Long,
        timeoutMs: Long = DEFAULT_IDLE_TIMEOUT_MS
    ): Boolean = remainingMs(lastActivityElapsedMs, nowElapsedMs, timeoutMs) == 0L

    fun shouldDispatchHeartbeat(
        lastHeartbeatElapsedMs: Long,
        nowElapsedMs: Long,
        debounceMs: Long = ACTIVITY_HEARTBEAT_DEBOUNCE_MS
    ): Boolean {
        if (lastHeartbeatElapsedMs <= 0L) return true
        return (nowElapsedMs - lastHeartbeatElapsedMs) >= debounceMs
    }
}
