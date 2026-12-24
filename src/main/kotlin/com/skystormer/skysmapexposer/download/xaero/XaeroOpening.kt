package com.skystormer.skysmapexposer.download.xaero

import xaero.map.MapProcessor
import xaero.map.region.MapRegion
import java.nio.file.Path

/**
 * Region ([x], [z]) of cave [layer], whose files are in [folder], as something Xaero is asked to load ([XaeroWriter.loaded]) and
 * given [wait] milliseconds for, from [since] on. What comes of it when that is over is up to whoever asks. Client thread.
 */
internal class XaeroOpening(
    private val folder: Path, private val layer: Int, val x: Int, val z: Int, private val wait: Long, private var since: Long = System.currentTimeMillis(),
) {
    /** The region, once Xaero has it loaded; asks for it until then. */
    fun loaded(processor: MapProcessor): MapRegion? = XaeroWriter.loaded(processor, folder, x, z, layer)

    /** What Xaero has of the region now, loaded or not; asks for nothing. */
    fun held(processor: MapProcessor): MapRegion? = processor.getLeafMapRegion(layer, x, z, false)

    /** Whether Xaero has had all the time it is given. */
    fun late(now: Long): Boolean = now - since > wait

    /** Gives Xaero its time from [now] on. */
    fun startAgain(now: Long) {
        since = now
    }

    /**
     * Given up on before it loaded: its "being written" mark taken back, so that if Xaero loads it later it neither keeps
     * it in full nor saves it again for nothing.
     */
    fun letGo(processor: MapProcessor?) {
        processor?.let(::held)?.let(XaeroWriter::release)
    }
}
