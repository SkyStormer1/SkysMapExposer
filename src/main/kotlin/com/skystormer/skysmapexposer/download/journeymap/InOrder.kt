package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.daemonThreads
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** Work done one piece at a time on a thread of its own ([name]), in the order handed over, and an end that always comes ([close]). */
internal class InOrder(name: String) {
    private val thread = Executors.newSingleThreadExecutor(daemonThreads(name))
    private val waiting = AtomicInteger()
    private val closed = AtomicBoolean()

    /** Pieces handed over and not yet done. */
    val pending: Int get() = waiting.get()

    /** Does [work] after what was handed over before; what goes wrong with it is told to [failed], and the rest goes on. */
    fun hand(failed: (Throwable) -> Unit, work: () -> Unit) {
        if (closed.get()) return
        waiting.incrementAndGet()
        thread.execute {
            try {
                work()
            } catch (e: Throwable) {
                failed(e)
            } finally {
                waiting.decrementAndGet()
            }
        }
    }

    /** Once all of it is done, whether or not it went well, [done]; then the thread ends. Only the first close counts. */
    fun close(done: () -> Unit) {
        if (!closed.compareAndSet(false, true)) return
        thread.execute(done)
        thread.shutdown()
    }
}
