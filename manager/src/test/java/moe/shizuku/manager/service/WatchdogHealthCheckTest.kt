package moe.shizuku.manager.service

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchdogHealthCheckTest {
    @Test
    fun blockedProbeTimesOutWithoutAccumulatingMoreTransactions() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger()
        WatchdogHealthCheck(100L).use { checker ->
            try {
                val result = checker.check {
                    calls.incrementAndGet()
                    entered.countDown()
                    release.await()
                    WatchdogPolicy.HealthResult(WatchdogPolicy.HealthStatus.HEALTHY, "released")
                }
                assertTrue(entered.await(1, TimeUnit.SECONDS))
                assertEquals(WatchdogPolicy.HealthStatus.ZOMBIE, result.status)
                assertTrue(result.reason.contains("timed out"))
                repeat(10) {
                    val busy = checker.check {
                        calls.incrementAndGet()
                        WatchdogPolicy.HealthResult(WatchdogPolicy.HealthStatus.HEALTHY, "unexpected")
                    }
                    assertFalse(busy.healthy)
                    assertEquals("health check already in progress", busy.reason)
                }
                assertEquals(1, calls.get())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun probeFailureDoesNotDisableFutureChecks() {
        WatchdogHealthCheck(1_000L).use { checker ->
            assertFalse(checker.check { error("remote failure") }.healthy)
            assertTrue(checker.check {
                WatchdogPolicy.HealthResult(WatchdogPolicy.HealthStatus.HEALTHY, "new server")
            }.healthy)
        }
    }
}
