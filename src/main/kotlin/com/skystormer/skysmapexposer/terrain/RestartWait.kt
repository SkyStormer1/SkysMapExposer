package com.skystormer.skysmapexposer.terrain

/** How long live sync waits after an error before it starts again: [FIRST_NS] for a passing one, [AGAIN_NS] while they keep coming. */
internal class RestartWait {
    private var failedAt: Long? = null
    private var until = 0L

    /** It stopped on an error at [now] ([System.nanoTime]). Any thread. */
    @Synchronized
    fun failed(now: Long) {
        until = now + if (failedAt?.let { now - it < KEEPS_FAILING_NS } == true) AGAIN_NS else FIRST_NS
        failedAt = now
    }

    @Synchronized
    fun waiting(now: Long): Boolean = failedAt != null && now - until < 0

    companion object {
        const val FIRST_NS = 2_000_000_000L
        const val AGAIN_NS = 30_000_000_000L
        const val KEEPS_FAILING_NS = 60_000_000_000L
    }
}
