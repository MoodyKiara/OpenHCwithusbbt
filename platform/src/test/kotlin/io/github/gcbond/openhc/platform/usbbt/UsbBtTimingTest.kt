package io.github.gcbond.openhc.platform.usbbt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UsbBtTimingTest {

    @Test
    fun `exponential backoff grows cleanly across attempts`() {
        val policy = UsbBtTiming.RetryPolicy(
            timeoutMs = 1_000,
            maxAttempts = 4,
            backoffBaseMs = 200L,
            backoffMultiplier = 2.0,
        )
        assertEquals(0L, policy.backoffFor(0))
        assertEquals(200L, policy.backoffFor(1))
        assertEquals(400L, policy.backoffFor(2))
        assertEquals(800L, policy.backoffFor(3))
    }

    @Test
    fun `runTimed retries until success and records sleeps`() {
        var now = 1_000L
        val sleeps = mutableListOf<Long>()
        var call = 0
        val policy = UsbBtTiming.RetryPolicy(timeoutMs = 500, maxAttempts = 3, backoffBaseMs = 100L, backoffMultiplier = 3.0)

        val (result, timing) = UsbBtTiming.runTimed(
            name = "reset",
            policy = policy,
            sleeper = { ms ->
                sleeps += ms
                now += ms
            },
            clock = { now },
        ) {
            call++
            now += 15L
            if (call < 3) Result.failure(IllegalStateException("timeout $call")) else Result.success("ok")
        }

        assertEquals("ok", result.getOrThrow())
        assertTrue(timing.success)
        assertEquals(3, timing.attempts)
        assertEquals(listOf(100L, 300L), sleeps)
        assertEquals(445L, timing.durationMs)
    }

    @Test
    fun `runTimed reports failure when all attempts fail`() {
        val policy = UsbBtTiming.RetryPolicy(timeoutMs = 500, maxAttempts = 2, backoffBaseMs = 10L)
        val (result, timing) = UsbBtTiming.runTimed<String>(
            name = "readBdAddr",
            policy = policy,
            sleeper = {},
            clock = { 0L },
        ) {
            Result.failure(RuntimeException("no response"))
        }

        assertTrue(result.isFailure)
        assertFalse(timing.success)
        assertEquals(2, timing.attempts)
        assertEquals("no response", timing.lastError)
    }
}
