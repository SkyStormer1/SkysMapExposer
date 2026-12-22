package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.terrain.MemoryGuard
import com.skystormer.skysmapexposer.terrain.TerrainFill
import com.skystormer.skysmapexposer.tiles.MapPrep
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.network.chat.Component
import net.minecraft.network.protocol.game.ClientboundBossEventPacket
import net.minecraft.world.BossEvent
import java.util.Locale
import java.util.UUID
import kotlin.math.abs

/**
 * Shows a native Vanilla Bossbar at the top of the screen while a forced BlueMap update is running
 * (Terrain Fill from Settings, BlueMap world/region Download, or manual Map Prepare/Refresh).
 * Disappears automatically a few seconds after finishing or cancelling, and never shows for
 * automatic background preparation.
 */
object ProgressBossBar {

    enum class Tone { ACTIVE, DONE, FAILED }

    data class Snapshot(
        val title: String,
        val fraction: Float,
        val active: Boolean,
        val done: Boolean,
        val failed: Boolean,
        val endedAt: Long,
    )

    data class Display(val title: String, val fraction: Float, val tone: Tone)

    private class ClientBar(
        id: UUID,
        name: Component,
        color: BossBarColor,
    ) : BossEvent(id, name, color, BossBarOverlay.PROGRESS)

    private val BOSS_BAR_ID: UUID = UUID.nameUUIDFromBytes("skysmapexposer:forced_progress".toByteArray())

    private var shown = false
    private var lastLevel: ClientLevel? = null
    private var lastTitle = ""
    private var lastProgress = -1f
    private var lastColor: BossEvent.BossBarColor? = null

    /** Chooses which forced update to display right now (pure function for testing). */
    fun choose(
        terrain: Snapshot?,
        download: Snapshot?,
        prep: Snapshot?,
        nowMs: Long = System.currentTimeMillis(),
    ): Display? {
        val candidates = listOfNotNull(terrain, download, prep)
        val running = candidates.firstOrNull { it.active }
        if (running != null) {
            return Display(running.title, running.fraction.coerceIn(0f, 1f), Tone.ACTIVE)
        }
        val recent = candidates
            .filter { it.endedAt > 0L && (it.done || it.failed) }
            .filter { snap ->
                val hold = if (snap.failed) HOLD_FAILED_MS else HOLD_DONE_MS
                nowMs - snap.endedAt in 0L until hold
            }
            .maxByOrNull { it.endedAt }
            ?: return null
        val tone = if (recent.failed) Tone.FAILED else Tone.DONE
        val fraction = if (recent.done && !recent.failed) 1f else recent.fraction.coerceIn(0f, 1f)
        return Display(recent.title, fraction, tone)
    }

    /** Client thread, once per tick. Keeps Vanilla's BossHealthOverlay synchronized with active jobs. */
    fun tick(client: Minecraft) {
        val level = client.level
        if (level == null) {
            if (shown) clearOverlay(client)
            lastLevel = null
            return
        }
        val display = if (!Config.progressBossBar) null else choose(
            TerrainFill.bossBarSnapshot()?.takeIf { it.active || !MemoryGuard.game.low } ?: MemoryGuard.bossBarSnapshot(),
            RegionJob.bossBarSnapshot(),
            MapPrep.bossBarSnapshot(),
        )
        if (display == null) {
            if (shown) clearOverlay(client)
            lastLevel = level
            return
        }

        val color = when (display.tone) {
            Tone.ACTIVE -> BossEvent.BossBarColor.BLUE
            Tone.DONE -> BossEvent.BossBarColor.GREEN
            Tone.FAILED -> BossEvent.BossBarColor.RED
        }
        val overlay = client.gui.hud.getBossOverlay()
        val levelChanged = lastLevel !== level
        val titleComponent = Component.literal(display.title)
        val bar = ClientBar(BOSS_BAR_ID, titleComponent, color).apply { progress = display.fraction }

        if (!shown || levelChanged) {
            overlay.update(ClientboundBossEventPacket.createAddPacket(bar))
            shown = true
            lastLevel = level
            lastTitle = display.title
            lastProgress = display.fraction
            lastColor = color
            return
        }

        if (display.title != lastTitle) {
            overlay.update(ClientboundBossEventPacket.createUpdateNamePacket(bar))
            lastTitle = display.title
        }
        if (abs(display.fraction - lastProgress) >= 0.002f || (display.fraction == 1f && lastProgress != 1f)) {
            overlay.update(ClientboundBossEventPacket.createUpdateProgressPacket(bar))
            lastProgress = display.fraction
        }
        if (color != lastColor) {
            overlay.update(ClientboundBossEventPacket.createUpdateStylePacket(bar))
            lastColor = color
        }
    }

    fun forget() {
        clearOverlay(Minecraft.getInstance())
        lastLevel = null
    }

    private fun clearOverlay(client: Minecraft) {
        if (shown) {
            runCatching { client.gui.hud.getBossOverlay().update(ClientboundBossEventPacket.createRemovePacket(BOSS_BAR_ID)) }
        }
        shown = false
        lastTitle = ""
        lastProgress = -1f
        lastColor = null
    }

    const val HOLD_DONE_MS = 4_000L
    const val HOLD_FAILED_MS = 3_000L
    private const val MIB = 1024.0 * 1024.0
    private const val GIB = 1024.0 * 1024.0 * 1024.0
    private const val HUNDRED_MIB = 100L shl 20
    private const val ONE_MIB = 1L shl 20

    /** Formats transferred / estimated total bytes using consistent units (`GB`, `MB`, or `KB`). */
    fun formatTransfer(downloadedBytes: Long, estimatedTotalBytes: Long): String {
        val done = downloadedBytes.coerceAtLeast(0L)
        val total = maxOf(done, estimatedTotalBytes).coerceAtLeast(0L)
        return when {
            total >= HUNDRED_MIB -> String.format(Locale.ROOT, "%.2f GB / %.2f GB", done / GIB, total / GIB)
            total >= ONE_MIB -> String.format(Locale.ROOT, "%.1f MB / %.1f MB", done / MIB, total / MIB)
            else -> {
                val doneKb = if (done == 0L) 0L else (done + 1023L) / 1024L
                val totalKb = if (total == 0L) 0L else (total + 1023L) / 1024L
                "$doneKb KB / $totalKb KB"
            }
        }
    }

    /**
     * Dynamically calibrates expected total download bytes across 3D hires and surface tiles:
     * starts from seed averages, subtracts skipped tiles, adapts as real tiles arrive, and
     * converges exactly to [hiresBytes] + [surfaceBytes] when all tiles are processed.
     */
    fun estimateTotalBytes(
        doneHires: Int,
        totalHires: Int,
        fetchedHires: Int,
        hiresBytes: Long,
        seedHiresAvg: Long,
        doneSurface: Int,
        totalSurface: Int,
        fetchedSurface: Int,
        surfaceBytes: Long,
        seedSurfaceAvg: Long,
    ): Long {
        val remHires = (totalHires - doneHires).coerceAtLeast(0).toLong()
        val avgHires = if (fetchedHires > 0) hiresBytes / fetchedHires else seedHiresAvg.coerceAtLeast(0L)
        val remSurface = (totalSurface - doneSurface).coerceAtLeast(0).toLong()
        val avgSurface = if (fetchedSurface > 0) surfaceBytes / fetchedSurface else seedSurfaceAvg.coerceAtLeast(0L)
        return hiresBytes + remHires * avgHires + surfaceBytes + remSurface * avgSurface
    }

    fun estimateSingleTypeTotalBytes(
        doneTiles: Int,
        totalTiles: Int,
        fetchedTiles: Int,
        downloadedBytes: Long,
        seedAvgBytes: Long,
    ): Long = estimateTotalBytes(
        doneHires = 0,
        totalHires = 0,
        fetchedHires = 0,
        hiresBytes = 0L,
        seedHiresAvg = 0L,
        doneSurface = doneTiles,
        totalSurface = totalTiles,
        fetchedSurface = fetchedTiles,
        surfaceBytes = downloadedBytes,
        seedSurfaceAvg = seedAvgBytes,
    )
}
