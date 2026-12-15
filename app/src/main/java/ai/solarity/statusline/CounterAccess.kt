package ai.solarity.statusline

import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/** A blocked kernel or Binder call cannot create a backlog or unbounded new threads. */
internal class Deadline(name: String, private val limitMs: Long = 140) {
    private val executor = ThreadPoolExecutor(
        0, 1, 10, TimeUnit.SECONDS, ArrayBlockingQueue(1),
        { task -> Thread(task, name).apply { isDaemon = true } }
    )

    fun <T> run(action: () -> T): T? {
        val pending = try {
            executor.submit<T> { action() }
        } catch (_: RejectedExecutionException) {
            return null
        }
        return try {
            pending.get(limitMs, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            pending.cancel(true)
            executor.purge()
            null
        }
    }

    fun close() {
        executor.shutdownNow()
    }
}

/** Revoke in-flight results as well as displayed results. Reconnection starts a new generation. */
internal class Grant(private val invalidate: () -> Unit) {
    private val generation = AtomicLong()
    @Volatile private var granted = false
    val version get() = generation.get()

    @Synchronized
    fun check(allowed: Boolean): Long? {
        if (!allowed) {
            if (granted) disconnect()
            return null
        }
        granted = true
        return version
    }

    // A grant made from the Shizuku manager may not invoke the app request listener.
    // Invalidate cached access probes without destroying the newly bound reader.
    fun connected() { generation.incrementAndGet() }

    @Synchronized
    fun disconnect() {
        val wasGranted = granted
        granted = false
        generation.incrementAndGet()
        if (wasGranted) invalidate()
    }

    fun current(ticket: Long) = granted && version == ticket
}
