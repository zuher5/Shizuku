package moe.shizuku.manager.service

import java.io.Closeable
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** At most one remote probe may remain blocked, including after its deadline. */
internal class WatchdogHealthCheck(private val timeoutMs: Long = 3_000L) : Closeable {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "watchdog-health-check").apply { isDaemon = true }
    }

    fun check(probe: () -> WatchdogPolicy.HealthResult): WatchdogPolicy.HealthResult {
        if (!running.compareAndSet(false, true)) {
            return zombie("health check already in progress")
        }
        val future = executor.submit(Callable {
            try {
                probe()
            } finally {
                running.set(false)
            }
        })
        return try {
            future.get(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: TimeoutException) {
            // Binder ignores thread interruption. Keep ownership until the
            // actual probe returns; another check must not queue behind it.
            zombie("binder transaction timed out after ${timeoutMs}ms")
        } catch (e: ExecutionException) {
            zombie("binder check failed: ${e.cause?.message}")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            zombie("binder check interrupted")
        }
    }

    private fun zombie(reason: String) =
        WatchdogPolicy.HealthResult(WatchdogPolicy.HealthStatus.ZOMBIE, reason)

    override fun close() {
        executor.shutdownNow()
    }
}
