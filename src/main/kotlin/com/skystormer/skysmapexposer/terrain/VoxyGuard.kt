package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.FailurePause
import com.skystormer.skysmapexposer.said

/**
 * Keeps trouble with Voxy to Voxy: live sync goes on for your map and the other mods, as it does when one of those has some
 * ([CopySync]). After [LIMIT] errors in a row Voxy is left alone for a while, longer each time, and is to be opened anew
 * ([reopen]), as it may have closed the world it had. Live sync's thread, but where noted.
 */
internal class VoxyGuard(
    clock: () -> Long = System::nanoTime,
    private val warn: (String) -> Unit,
    /** Voxy works again after it was left alone: what it missed is to be looked for. */
    private val isBack: () -> Unit,
) {
    private val pause = FailurePause(LIMIT, FIRST_PAUSE_NS, LONGEST_PAUSE_NS, clock)
    private var warned = 0
    private var leftAlone = false

    /** What is wrong with Voxy now, or null. Any thread. */
    @Volatile var error: String? = null
        private set

    /** Whether Voxy is to be opened anew: set here, and taken back by whoever does it, on the client thread. */
    @Volatile var reopen = false

    /**
     * What [work] on Voxy gives, or null where it failed, or while Voxy is left alone. Then nothing is settled. Voxy counts as
     * working again once [proves] says that this shows it: that it could be read says nothing of whether it can be written to.
     */
    fun <T : Any> ask(proves: (T) -> Boolean = { true }, work: () -> T?): T? {
        if (!pause.mayTry()) return null
        return try {
            work()?.also { if (proves(it)) worked() }
        } catch (e: InterruptedException) {
            throw e
        } catch (e: Exception) {
            failed(e)
            null
        } catch (e: LinkageError) {
            failed(e)
            null
        }
    }

    /**
     * Once Voxy was left alone long enough, sees by [read] whether it is there again. Nothing else might ask it any more, as
     * live sync has gone past all ground by then. If it then can't be written to, it is left alone at once, and longer.
     */
    fun lookAgain(read: () -> Any?) {
        if (leftAlone && ask({ false }, read) != null) noLongerAlone()
    }

    private fun worked() {
        pause.succeeded()
        error = null
        if (leftAlone) noLongerAlone()
    }

    private fun noLongerAlone() {
        leftAlone = false
        isBack()
    }

    private fun failed(e: Throwable) {
        error = e.said
        if (warned++ < MOST_WARNED) warn("Voxy live sync: $e")
        pause.failed()
        if (pause.mayTry()) return
        leftAlone = true
        reopen = true
    }

    private companion object {
        const val LIMIT = 3
        const val FIRST_PAUSE_NS = 30_000_000_000L
        const val LONGEST_PAUSE_NS = 10 * 60_000_000_000L
        const val MOST_WARNED = 5
    }
}
