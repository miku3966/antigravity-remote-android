package com.antigravity.keepalive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class IdleKeepAlivePolicyTest {

    @Test
    fun `idle window keeps alive before 20 minutes and expires at 20 minutes`() {
        val timeout = IdleKeepAlivePolicy.DEFAULT_IDLE_TIMEOUT_MS
        assertEquals(20L * 60L * 1000L, timeout)

        val start = 100_000L
        assertFalse(IdleKeepAlivePolicy.isIdleExpired(start, start + timeout - 1L, timeout))
        assertEquals(1L, IdleKeepAlivePolicy.remainingMs(start, start + timeout - 1L, timeout))

        assertTrue(IdleKeepAlivePolicy.isIdleExpired(start, start + timeout, timeout))
        assertEquals(0L, IdleKeepAlivePolicy.remainingMs(start, start + timeout, timeout))

        assertTrue(IdleKeepAlivePolicy.isIdleExpired(start, start + timeout + 60_000L, timeout))
    }

    @Test
    fun `heartbeat debounce allows initial call and throttles rapid touches`() {
        assertTrue(IdleKeepAlivePolicy.shouldDispatchHeartbeat(0L, 500L))
        assertFalse(IdleKeepAlivePolicy.shouldDispatchHeartbeat(1_000L, 10_000L))
        assertFalse(IdleKeepAlivePolicy.shouldDispatchHeartbeat(1_000L, 30_999L))
        assertTrue(IdleKeepAlivePolicy.shouldDispatchHeartbeat(1_000L, 31_000L))
    }
}
