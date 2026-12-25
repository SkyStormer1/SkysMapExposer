package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.DownloadCheck
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import java.nio.file.Files

/** How much a download from BlueMap may write, and whether it goes ahead, asks or stops ([DownloadCheck]). */
class DownloadCheckTest {

    private val gb = 1L shl 30
    private val mb = 1L shl 20

    private fun regions(n: Int) = (0 until n).map { it to 0 }

    @Test
    fun `every region is reckoned a typical downloaded one, your own explored ones not counting`() {
        // A big explored region of your own says nothing about what a download writes.
        val few = DownloadCheck.estimate(regions(10), mapOf(packXZ(0, 0) to 5_000_000L), 200 * 1024L, null, null)
        assertEquals(10, few.regions)
        assertEquals(9, few.newRegions)
        assertEquals(10 * 200 * 1024L, few.bytes)
        assertEquals(200 * 1024L, few.perRegion)
        // But its copy aside, made before it is written, takes room too.
        val copied = DownloadCheck.estimate(regions(10), mapOf(packXZ(0, 0) to 5_000_000L), 200 * 1024L, null, null, copied = mapOf(packXZ(0, 0) to 4_000_000L))
        assertEquals(10 * 200 * 1024L + 4_000_000L, copied.bytes)
        assertEquals(200 * 1024L, copied.perRegion)
        // Less what is not backed up, by your choice; never less than what is written.
        val both = mapOf(packXZ(0, 0) to 4_000_000L, packXZ(1, 0) to 1_000_000L)
        assertEquals(10 * 200 * 1024L + 1_000_000L, DownloadCheck.estimate(regions(10), both, 200 * 1024L, null, null, both, notCopied = 4_000_000L).bytes)
        assertEquals(10 * 200 * 1024L, DownloadCheck.estimate(regions(10), both, 200 * 1024L, null, null, both, notCopied = 9_000_000L).bytes)
    }

    @Test
    fun `a small bounded download on a roomy drive goes ahead`() {
        val small = DownloadCheck.estimate(regions(100), emptyMap(), 256 * 1024L, 500 * gb, 1000 * gb)
        assertEquals(DownloadCheck.Verdict.GO, DownloadCheck.verdict(small, noBorder = false, limited = false))
    }

    @Test
    fun `no world border, more map than looked at, or a big one asks first`() {
        val small = DownloadCheck.estimate(regions(100), emptyMap(), 256 * 1024L, 500 * gb, 1000 * gb)
        assertEquals(DownloadCheck.Verdict.ASK, DownloadCheck.verdict(small, noBorder = true, limited = false))
        assertEquals(DownloadCheck.Verdict.ASK, DownloadCheck.verdict(small, noBorder = false, limited = true))
        val big = DownloadCheck.estimate(regions(5000), emptyMap(), 256 * 1024L, 500 * gb, 1000 * gb)
        assertEquals(DownloadCheck.Verdict.ASK, DownloadCheck.verdict(big, noBorder = false, limited = false))
    }

    @Test
    fun `close to a full drive asks, and past it stops`() {
        // 100 regions of 3 MB: 300 MB, leaving under 2 GB.
        val tight = DownloadCheck.estimate(regions(100), emptyMap(), 3 * mb, 2 * gb, 100 * gb)
        assertEquals(DownloadCheck.Verdict.ASK, DownloadCheck.verdict(tight, noBorder = false, limited = false))
        // A fuller drive than most, but a small download of what is free: no question.
        val roomy = DownloadCheck.estimate(regions(100), emptyMap(), 3 * mb, 20 * gb, 256 * gb)
        assertEquals(DownloadCheck.Verdict.GO, DownloadCheck.verdict(roomy, noBorder = false, limited = false))
        // A quarter of what is free taken: asked.
        val share = DownloadCheck.estimate(regions(1000), emptyMap(), 3 * mb, 10 * gb, 256 * gb)
        assertEquals(DownloadCheck.Verdict.ASK, DownloadCheck.verdict(share, noBorder = false, limited = false))
        val full = DownloadCheck.estimate(regions(100), emptyMap(), 3 * mb, 400 * mb, 100 * gb)
        assertEquals(DownloadCheck.Verdict.NO_ROOM, DownloadCheck.verdict(full, noBorder = false, limited = false))
    }

    @Test
    fun `an unknown drive goes by the rest`() {
        val unknown = DownloadCheck.estimate(regions(100), emptyMap(), 256 * 1024L, null, null)
        assertEquals(DownloadCheck.Verdict.GO, DownloadCheck.verdict(unknown, noBorder = false, limited = false))
    }

    @Test
    fun `both maps' region files are told apart from anything else`() {
        assertEquals(-3 to 7, DownloadCheck.regionOf("-3_7.zip"))
        assertEquals(2 to -1, DownloadCheck.regionOf("2,-1.png"))
        assertEquals(4 to -12, DownloadCheck.regionOf("c.4.-12.jmc"))
        assertNull(DownloadCheck.regionOf("cache.dat"))
    }

    @Test
    fun `sizes are summed by region over the folders given`() {
        val day = Files.createTempDirectory("day")
        val cache = Files.createTempDirectory("cache")
        try {
            Files.write(day.resolve("1,2.png"), ByteArray(100))
            Files.write(cache.resolve("c.1.2.jmc"), ByteArray(50))
            Files.write(cache.resolve("c.3.4.jmc"), ByteArray(5000))
            Files.write(day.resolve("notes.txt"), ByteArray(999))
            val copied = HashMap<Long, Long>()
            val sizes = DownloadCheck.sizesIn(listOf(day, cache, day.resolve("missing")), copied, ofCache = 200L)
            assertEquals(mapOf(packXZ(1, 2) to 150L, packXZ(3, 4) to 5000L), sizes)
            // JourneyMap's chunk cache is copied too, but only what downloads put there: never more than one puts.
            assertEquals(mapOf(packXZ(1, 2) to 150L, packXZ(3, 4) to 200L), copied)
        } finally {
            day.toFile().deleteRecursively()
            cache.toFile().deleteRecursively()
        }
    }
}
