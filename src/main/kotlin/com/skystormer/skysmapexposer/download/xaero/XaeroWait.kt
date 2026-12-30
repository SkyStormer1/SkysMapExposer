package com.skystormer.skysmapexposer.download.xaero

import com.skystormer.skysmapexposer.tiles.FramePacer

/**
 * How long Xaero is given for something, from when this is made or [startAgain] on. Xaero loads and saves its regions a little
 * each frame, so this goes by how long the game has got on for ([FramePacer.played]): with the game slowed down, as in the
 * background, Xaero is waited for that much longer. Client thread.
 */
internal class XaeroWait(private val millis: Long, private val clock: () -> Long = { FramePacer.game.played }) {
    private var since = clock()

    /** Whether Xaero has had all the time it is given. */
    val over: Boolean get() = clock() - since > millis

    /** Gives Xaero all of its time from now on. */
    fun startAgain() {
        since = clock()
    }
}
