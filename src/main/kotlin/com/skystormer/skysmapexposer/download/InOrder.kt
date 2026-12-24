package com.skystormer.skysmapexposer.download

import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.daemonThreads
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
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

    /** As [hand], for work that comes to something: [done] is told what [work] made, or what [failed] makes of an error, before it stops counting as [pending]. */
    fun <R> make(failed: (Throwable) -> R, done: (R) -> Unit, work: () -> R) = hand({ Log.error("Could not hand over what came of a piece of work", it) }) {
        done(try { work() } catch (e: Throwable) { failed(e) })
    }

    /** Does [work] in its turn, but not counted as [pending]; an error goes in the log as [failure]. */
    fun aside(failure: String, work: () -> Unit) {
        if (!closed.get()) thread.execute { Log.guarded(failure, work) }
    }

    /** Waits, up to [seconds], for what was handed over so far; false if it takes longer. */
    fun await(seconds: Long): Boolean {
        val reached = CountDownLatch(1)
        aside("") { reached.countDown() }
        return closed.get() || reached.await(seconds, TimeUnit.SECONDS)
    }

    /** Once all of it is done, whether or not it went well, [done]; then the thread ends. Only the first close counts. */
    fun close(done: () -> Unit) {
        if (!closed.compareAndSet(false, true)) return
        thread.execute(done)
        thread.shutdown()
    }
}
