package com.skystormer.skysmapexposer.download.journeymap

import com.skystormer.skysmapexposer.download.TickGuard
import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.backups.Backups
import com.skystormer.skysmapexposer.backups.LiveCopies
import com.skystormer.skysmapexposer.backups.VisitedLand
import com.skystormer.skysmapexposer.Clock
import com.skystormer.skysmapexposer.biomes.journeymap.JourneyMapImportedBiomes
import com.skystormer.skysmapexposer.download.InOrder
import com.skystormer.skysmapexposer.download.BlockGuesser
import com.skystormer.skysmapexposer.download.LandPatch
import com.skystormer.skysmapexposer.download.LivePatch
import com.skystormer.skysmapexposer.download.MapLayers
import com.skystormer.skysmapexposer.download.PatchTurns
import com.skystormer.skysmapexposer.download.RegionJob
import com.skystormer.skysmapexposer.download.WorldMapLivePatch
import com.skystormer.skysmapexposer.download.WorldMapPatchQueue
import com.skystormer.skysmapexposer.journeymap.JourneyMapFiles
import com.skystormer.skysmapexposer.overlay.MapAge
import com.skystormer.skysmapexposer.overlay.journeymap.JourneyMapTerrain
import com.skystormer.skysmapexposer.serverdata.MapLand
import com.skystormer.skysmapexposer.sharing.SharedTerrain
import com.skystormer.skysmapexposer.sharing.journeymap.JourneyMapShared
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.core.RegistryAccess
import java.nio.file.Path
import java.util.BitSet
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * Applies [LivePatch]es into JourneyMap's day map, editing held
 * regions in memory on the client thread and disk-only regions on a single background writer.
 */
internal object JourneyMapLiveSync {

    internal class MergeResult(
        val changed: Boolean,
        val synced: BitSet,
        val external: BitSet,
        /** Of [synced], the chunks your map had nothing of before (or only from before the season): their biome is now a guess. */
        val fresh: BitSet = BitSet(),
    )

    private class Written(
        val patch: LivePatch,
        val folder: Path,
        val pixels: IntArray?,
        val synced: BitSet,
        val external: BitSet,
        val before: IntArray? = null,
        val fresh: BitSet = BitSet(),
        /** Nothing was written, and it is worth trying again. */
        val failed: Boolean = false,
        /** When it was looked at which chunks may be written. */
        val since: Long = 0L,
    )

    private val queue = WorldMapPatchQueue(MAX_QUEUE)
    private val writer = InOrder("SkysMapExposer JM live sync")
    private val written = ConcurrentLinkedQueue<Written>()
    private val turns = PatchTurns()
    /** Patches off the queue, painted by JourneyMap where it can ([LivePatch.painted]). */
    private val painted = ConcurrentLinkedQueue<LivePatch>()
    /** A patch that waits for its region: for its copy to be made, or for JourneyMap to save what it let go of. It goes first after that. */
    private var afterCopy: LivePatch? = null
    /** What came of the copy [patch] waited for: the chunks to leave alone after all, or why it could not be made. */
    private class Copied(val patch: LivePatch, val touched: BitSet, val leave: BitSet, val failed: Throwable?)
    @Volatile private var copied: Copied? = null

    fun queueFull(): Boolean = queue.isFull() || writer.pending >= MAX_WRITING

    fun enqueue(patch: WorldMapLivePatch): Boolean {
        queue.enqueue(patch)
        return true
    }

    /** Drops what is not written yet. What is written is still noted, or it would be taken for yours from then on. */
    fun forget() {
        // The server's land goes on after a change of settings, so it goes back in line. BlueMap's is looked for anew.
        (generateSequence { painted.poll() } + listOfNotNull(afterCopy)).forEach { if (it.isCurrent) it.putBack(failed = false) }
        queue.clear()
        afterCopy = null
        copied = null
        // Those of the server you are still on are noted at the next tick.
        val left = written.filter { !it.patch.isCurrent && written.remove(it) }
        if (left.isNotEmpty()) writer.aside("Could not note what was written while leaving") { left.forEach(::noteLate) }
    }

    /** Notes what was written for a server you have left. On [writer], and never waits for the next server's ticks. */
    private fun noteLate(done: Written) {
        if (done.failed) return
        Log.guarded("Could not note a region written while leaving") {
            val visits = done.patch.records?.visits
            noteLate(done.patch, done.synced, done.external, done.fresh) { x, z -> (visits?.lastSeenMillis(done.patch.dimension, x, z) ?: 0L) >= done.since }
            done.patch.records?.saveLate()
        }
    }

    /** Puts the [synced] chunks on record, but not those you have [seen] since they were looked at: they count as yours. */
    internal fun noteLate(patch: LivePatch, synced: BitSet, external: BitSet, fresh: BitSet, seen: (Int, Int) -> Boolean) {
        for (index in 0 until LivePatch.CHUNKS_PER_REGION) {
            if (!synced.get(index) && !external.get(index)) continue
            if (!seen(patch.regionX * 32 + (index and 31), patch.regionZ * 32 + (index shr 5))) continue
            synced.clear(index)
            external.clear(index)
        }
        if (patch is MapLand.Patch && !patch.isCave) patch.oldBiomes = withGuess(patch, synced)
        noteChunks(patch, synced, fresh)
        patch.recordOutcome(synced, external)
    }

    /** The patch this tick works on, to go back in line if it hits an error. */
    private var inHand: LivePatch? = null

    fun tick() {
        TickGuard.run("Worldmap live sync", { afterError() }) { tickInner() }
    }

    private fun afterError() {
        // Often the same one: it waits for its copy.
        val asked = setOfNotNull(inHand, afterCopy)
        inHand = null
        afterCopy = null
        asked.forEach { if (it.isCurrent) it.putBack(failed = true) }
    }

    private fun tickInner() {
        inHand = null
        while (true) {
            val done = written.poll() ?: break
            afterWrite(done)
        }
        val owner = LiveCopies.owner() ?: return
        if (RegionJob.running != null || Backups.busyReason() != null) {
            return
        }
        if (writer.pending >= MAX_WRITING) return

        val patch = afterCopy ?: painted.poll() ?: return paintNext()
        afterCopy = null
        inHand = patch
        if (!patch.isCurrent) return
        if (!patch.switchedOn) return patch.putBack(failed = false)

        val level = Minecraft.getInstance().level ?: return patch.putBack(failed = false)
        val folder = JourneyMapFiles.layerFolder(patch.dimension, patch.layer) ?: return patch.putBack(failed = true)
        // JourneyMap turned to another of the server's worlds since.
        if (patch.drawn?.let { !JourneyMapFiles.sameFolder(it.folder, folder) } == true) return patch.putBack(failed = false)
        val biomes = JourneyMapImportedBiomes.folder(patch.dimension)
        val origin = Backups.Origin(patch.dimension, patch.layer, folder, Backups.server())
        val sure = Backups.isSure(patch.dimension, patch.layer)
        val copies = LiveCopies.of(owner) ?: return notCopied(patch, "no folder for copies")
        patch.map = folder

        // You may have come there since this was planned, so it is looked at once more right before writing.
        val since = System.currentTimeMillis()
        val skipChunks = computeFreshOrLoaded(patch, level)
        val oldChunks = computeOldChunks(patch, folder)
        val rx = patch.regionX
        val rz = patch.regionZ
        val holder = JourneyMapFiles.heldToChange(folder.parent, patch.dimension, patch.layer, rx, rz)
        // It holds the day picture of every region it has, but only those cave layers it has shown.
        if (holder != null || (patch.layer == MapLayers.SURFACE && JourneyMapFiles.held(folder.parent, rx, rz))) {
            if (holder != null) {
                val pixels = JourneyMapFiles.pixelsOf(holder)
                if (pixels != null) {
                    val before = pixels.copyOf()
                    var result = mergePatch(pixels, patch, oldChunks, skipChunks)
                    if (result.changed) {
                        val leave = copyHeld(patch, before, copies, origin, sure, result.synced) ?: return
                        if (!leave.isEmpty) {
                            before.copyInto(pixels)
                            result = mergePatch(pixels, patch, oldChunks, both(skipChunks, leave))
                        }
                    }
                    if (result.changed) {
                        if (!JourneyMapFiles.replaceHeld(holder, pixels)) return patch.putBack(failed = true)
                        JourneyMapTerrain.changed(patch.dimension, rx, rz)
                    }
                    if (biomes != null && !result.synced.isEmpty) {
                        val synced = result.synced.clone() as BitSet
                        writer.aside("Could not keep the biomes of a region") { keepBiomes(patch, biomes, synced) }
                    }
                    noteWritten(patch, result.synced, result.fresh)
                    keepInCache(patch, folder, result.synced, level, copies)
                    patch.recordOutcome(result.synced, result.external)
                    return
                }
                // This picture is owned by JourneyMap, but is still loading or unreadable.
                // A disk-only edit here could overwrite terrain it holds and is about to save.
                return patch.putBack(failed = true)
            }
        }

        // JourneyMap may only just have let go of it, with new land that is not in the file yet: this one goes first once it is.
        // It may well hold the region, but not this cave layer of it.
        if (!JourneyMapFiles.held(folder.parent, rx, rz) && !JourneyMapFiles.isInFile(folder.parent, rx, rz)) {
            afterCopy = patch
            return
        }

        writer.make(
            failed = { e ->
                Log.warn("Worldmap live sync: could not update JourneyMap region {}, {}: {}", rx, rz, e.toString())
                Written(patch, folder, null, BitSet(), BitSet(), failed = true)
            },
            done = { result ->
                written.add(result)
                // You left meanwhile, so there may be no tick to note it for a long time.
                if (!patch.isCurrent && written.remove(result)) noteLate(result)
            },
        ) {
            val file = JourneyMapFiles.regionFile(folder, rx, rz)
            val pixels = JourneyMapFiles.read(file)
            if (pixels == null) {
                Written(patch, folder, null, BitSet(), BitSet(), failed = true)
            } else {
                val before = pixels.copyOf()
                var merged = mergePatch(pixels, patch, oldChunks, skipChunks)
                if (merged.changed) {
                    val minute = Clock.nowMinutes()
                    val leave = copies.before(origin, file.fileName.toString(), visitedIn(patch, origin, sure), JourneyMapFiles.landIn(before), merged.synced, minute)
                    if (!leave.isEmpty) {
                        before.copyInto(pixels)
                        merged = mergePatch(pixels, patch, oldChunks, both(skipChunks, leave))
                    }
                }
                if (merged.changed) JourneyMapFiles.write(file, pixels)
                if (biomes != null) keepBiomes(patch, biomes, merged.synced)
                Written(patch, folder, pixels.takeIf { merged.changed }, merged.synced, merged.external, before.takeIf { merged.changed }, merged.fresh, since = since)
            }
        }
    }

    private fun visitedIn(patch: LivePatch, origin: Backups.Origin, sure: Boolean) =
        VisitedLand.of(patch.records, patch.dimension, patch.regionX, patch.regionZ, origin.folder, sure)

    private fun both(a: BitSet?, b: BitSet): BitSet = (b.clone() as BitSet).apply { a?.let(::or) }

    /** The biomes of the [synced] chunks, which JourneyMap's pictures have no room for. On [writer]. */
    private fun keepBiomes(patch: LivePatch, biomes: Path, synced: BitSet) {
        if (synced.isEmpty) return
        try {
            if (patch is LandPatch) return JourneyMapImportedBiomes.add(biomes, patch.regionX, patch.regionZ, only(patch.land, synced))
            if (patch !is WorldMapLivePatch) return
            val guess = patch.picture.guess?.takeIf { Config.guessBiomes } ?: return
            JourneyMapImportedBiomes.addGuess(biomes, patch.regionX, patch.regionZ, guess) { px, pz ->
                synced.get((pz shr 4) * 32 + (px shr 4)) && patch.picture.has(px, pz)
            }
        } catch (e: Exception) {
            Log.warn("Worldmap live sync: could not keep biomes of region {}, {}: {}", patch.regionX, patch.regionZ, e.toString())
        }
    }

    /** The next patch of the queue, painted on the writer thread as a download is, so what it changes looks like the ground around it. */
    private fun paintNext() {
        val patch = turns.next { if (Config.worldMapLiveSync) queue.poll() else null } ?: return
        if (!patch.isCurrent) return
        val registries = Minecraft.getInstance().level?.registryAccess() ?: return patch.putBack(failed = false)
        // Painted already, by the renderer for caves ([prepareLand]).
        if (patch.layer != MapLayers.SURFACE) {
            painted.add(patch)
            return
        }
        if (patch is WorldMapLivePatch && Config.detailedLook != Config.DetailedLook.EXPLORED) {
            painted.add(patch)
            return
        }
        writer.make(
            failed = { e -> Log.warn("Worldmap live sync: could not have JourneyMap paint region {}, {}: {}", patch.regionX, patch.regionZ, e.toString()) },
            done = { painted.add(patch) },
        ) {
            when (patch) {
                is WorldMapLivePatch -> patch.painted = JourneyMapPainter.paintLive(patch, registries)
                is LandPatch -> {
                    patch.picture = JourneyMapShared.picture(patch.land)
                    patch.painted = JourneyMapPainter.paintLand(patch)
                }
            }
        }
    }

    /** Paints a patch for a cave layer, or looks at what a patch for the roof of the Nether shows, which is then painted as any surface. Off the client thread. */
    fun prepareLand(patch: LandPatch) {
        if (patch.layer == MapLayers.SURFACE) return patch.lookAtAll()
        val painter = JourneyMapPainter.of(patch.dimension) ?: throw IllegalStateException("JourneyMap can't paint it")
        patch.picture = painter.paintLayer(patch)
    }

    /**
     * Sees that the held region of [patch] is copied first, if land you were in is among the [touched] chunks. The chunks
     * to leave alone after all; null while the copy is made from [before] on the writer thread, a picture being too slow
     * to write in a frame. [patch] goes first once it is done. A copy that failed leaves the region as it was.
     */
    private fun copyHeld(patch: LivePatch, before: IntArray, copies: LiveCopies, origin: Backups.Origin, sure: Boolean, touched: BitSet): BitSet? {
        // One made before the patch got more land says nothing of that.
        copied?.takeIf { it.patch === patch && (it.failed != null || (touched.clone() as BitSet).apply { andNot(it.touched) }.isEmpty) }?.let {
            copied = null
            if (it.failed == null) return it.leave
            notCopied(patch, it.failed.toString())
            return null
        }
        afterCopy = patch
        writer.make(failed = { Copied(patch, touched, BitSet(), it) }, done = { copied = it }) {
            val file = JourneyMapFiles.regionFile(origin.folder, patch.regionX, patch.regionZ)
            val name = file.fileName.toString()
            val minute = Clock.nowMinutes()
            Copied(patch, touched, copies.before(origin, name, visitedIn(patch, origin, sure), JourneyMapFiles.landIn(before), touched, minute) { JourneyMapFiles.backUpHeld(before, it.resolve(name)) }, null)
        }
        return null
    }

    private fun notCopied(patch: LivePatch, why: String) {
        Log.warn("Worldmap live sync: left JourneyMap region {}, {} as it was, since it could not be copied first: {}", patch.regionX, patch.regionZ, why)
        patch.putBack(failed = true)
    }

    /** What the writer made of a region: told to JourneyMap, and put on record whatever becomes of that. Unnoted, it would be taken for your own land from then on. */
    private fun afterWrite(done: Written) {
        if (!done.patch.isCurrent) return writer.aside("Could not note a region written while leaving") { noteLate(done) }
        if (done.failed) return done.patch.putBack(failed = true)
        try {
            handToJourneyMap(done)
        } catch (e: Throwable) {
            Log.error("Worldmap live sync: could not hand JourneyMap region ${done.patch.regionX}, ${done.patch.regionZ}", e)
            // It may save the old picture over the file.
            done.synced.clear()
            done.external.clear()
        }
        if (done.pixels != null) Log.guarded("Could not tell JourneyMap of a region live sync wrote") {
            JourneyMapFiles.written(done.patch.dimension, done.folder, done.patch.regionX, done.patch.regionZ, exists = true, done.patch.layer)
            JourneyMapTerrain.changed(done.patch.dimension, done.patch.regionX, done.patch.regionZ)
        }
        Log.guarded("Could not note a region live sync wrote") { noteWritten(done.patch, done.synced, done.fresh) }
        Log.guarded("Could not keep a region live sync wrote in JourneyMap's chunk cache") {
            Minecraft.getInstance().level?.let { keepInCache(done.patch, done.folder, done.synced, it, LiveCopies.owner()?.let(LiveCopies::of)) }
        }
        done.patch.recordOutcome(done.synced, done.external)
    }

    /** Hands JourneyMap what changed of a region it opened meanwhile. Leaves in [done] only the chunks it took. */
    private fun handToJourneyMap(done: Written) {
        val pixels = done.pixels ?: return
        JourneyMapFiles.heldToChange(done.folder.parent, done.patch.dimension, done.patch.layer, done.patch.regionX, done.patch.regionZ)?.let { holder ->
            val now = JourneyMapFiles.pixelsOf(holder)
            val before = done.before
            if (now == null || before == null) {
                done.synced.clear()
                done.external.clear()
            } else {
                val level = Minecraft.getInstance().level
                val skip = level?.let { computeFreshOrLoaded(done.patch, it) }
                // This region opened while the disk edit was running. Only hand JourneyMap
                // the committed changes where its current chunk still matches our snapshot.
                if (mergeDiskResult(now, before, pixels, done.synced, done.external, skip) &&
                    !JourneyMapFiles.replaceHeld(holder, now)) {
                    done.synced.clear()
                    done.external.clear()
                }
            }
        }
    }

    /** Notes the chunks that stayed written ([synced]), and that those of them in [fresh] got their first biome ([LivePatch.wrote]). */
    private fun noteWritten(patch: LivePatch, synced: BitSet, fresh: BitSet) {
        if (patch is MapLand.Patch && !patch.isCave) checkBiomes(patch, synced)
        noteChunks(patch, synced, fresh)
    }

    private fun noteChunks(patch: LivePatch, synced: BitSet, fresh: BitSet) {
        fun chunks(of: BitSet) = of.stream().toArray().map { patch.regionX * 32 + (it and 31) to patch.regionZ * 32 + (it shr 5) }
        patch.wrote(chunks(synced), chunks((fresh.clone() as BitSet).apply { and(synced) }))
    }

    /** The block for each colour, as a download decides it, of the dimension last written; [writer] thread only. */
    private var guesser: Pair<Any, BlockGuesser>? = null

    /**
     * Client thread: the [synced] chunks into JourneyMap's chunk cache, as a download's go
     * ([JourneyMapColumns.downloadColumns]), so its other maps show them ([JourneyMapOtherMaps]) and a
     * saved terrain file has them; and any lamps there off its night map ([JourneyMapLights]).
     * Written on [writer]; no other patch is taken until it is done.
     */
    private fun keepInCache(patch: LivePatch, folder: Path, synced: BitSet, level: ClientLevel, live: LiveCopies?) {
        // Its cache is for the maps of the surface. For its cave layers the chunks are kept whole ([com.skystormer.skysmapexposer.serverdata.LayerLand]).
        if (synced.isEmpty || patch.layer != MapLayers.SURFACE) return
        val chunks = synced.clone() as BitSet
        // Where it goes, as it is now: you may have left the world by the time it is written.
        val place = if (JourneyMapCacheWrites.working) JourneyMapCacheFiles.placeOf(patch.dimension) else null
        val registries = level.registryAccess()
        writer.hand({ Log.warn("Worldmap live sync: could not keep region {}, {} in JourneyMap's chunk cache: {}", patch.regionX, patch.regionZ, it.toString()) }) {
            // Listed for an undo only beside a copy of the region, as an undo puts back only those.
            val copies = live?.batchOf(folder, JourneyMapFiles.regionFile(folder, patch.regionX, patch.regionZ).fileName.toString())
            // Not in the Natural look, whatever was there before: the lamps of what stood there go.
            patch.records?.let { JourneyMapLights.drop(it.folder, patch.dimension, patch.regionX, patch.regionZ, chunks, copies) }
            place ?: return@hand
            val columns = columnsOf(patch, registries, chunks) ?: return@hand
            JourneyMapCacheWrites.add(place, columns, copies) { _, _ -> true }
        }
    }

    /**
     * JourneyMap names the biomes of chunks it drew itself out of its own cache, which this mod never writes over. One it
     * drew from Bobby can have biomes guessed from BlueMap. So where there was a guess, the mark only goes once that cache is
     * seen to name the server's biomes. Client thread.
     */
    private fun checkBiomes(patch: MapLand.Patch, synced: BitSet) {
        val doubtful = withGuess(patch, synced)
        if (doubtful.isEmpty) return
        patch.oldBiomes = doubtful
        val place = JourneyMapCacheFiles.placeOf(patch.dimension) ?: return
        writer.aside("Could not compare the biomes of a region") {
            val right = JourneyMapCacheWrites.sameBiomes(place, patch.land, doubtful)
            Minecraft.getInstance().execute { if (patch.isCurrent) patch.biomesAreRight(right) }
        }
    }

    /** The [synced] chunks where a guessed biome was written before. */
    private fun withGuess(patch: MapLand.Patch, synced: BitSet): BitSet = BitSet().also { found ->
        synced.stream().forEach {
            if (patch.records.guessedBiomes.lastSeen(patch.dimension, patch.regionX * 32 + (it and 31), patch.regionZ * 32 + (it shr 5)) != 0) found.set(it)
        }
    }

    /** The blocks of the [chunks] of [patch], for JourneyMap's chunk cache. On [writer]. */
    private fun columnsOf(patch: LivePatch, registries: RegistryAccess, chunks: BitSet): SharedTerrain.Region? {
        if (patch is LandPatch) return only(patch.land, chunks)
        if (patch !is WorldMapLivePatch) return null
        val key = registries to patch.dimension
        val guesser = guesser?.takeIf { it.first == key }?.second
            ?: BlockGuesser(registries, patch.dimension, JourneyMapShared::baseColour).also { guesser = key to it }
        return JourneyMapColumns.downloadColumns(patch.picture, null, guesser, chunks)
    }

    /** [region] with nothing but [chunks] in it. */
    private fun only(region: SharedTerrain.Region, chunks: BitSet): SharedTerrain.Region =
        SharedTerrain.Region(region.regionX, region.regionZ).also { some -> for (i in some.chunks.indices) if (chunks.get(i)) some.chunks[i] = region.chunks[i] }

    /** Waits, up to [seconds], for the writes handed to [writer] so far. Off the client thread. */
    fun awaitWrites(seconds: Long) {
        if (!writer.await(seconds)) Log.warn("Worldmap live sync: still writing after {} s", seconds)
    }

    /** Reconcile a completed disk edit with a region opened or mapped in the meantime. */
    internal fun mergeDiskResult(
        current: IntArray, before: IntArray, after: IntArray, synced: BitSet, external: BitSet, skip: BitSet? = null,
    ): Boolean {
        var changed = false
        for (idx in 0 until LivePatch.CHUNKS_PER_REGION) {
            val x0 = (idx and 31) * 16
            val z0 = (idx shr 5) * 16
            var matches = skip?.get(idx) != true
            for (z in z0 until z0 + 16) for (x in x0 until x0 + 16) {
                val i = z * JourneyMapFiles.REGION + x
                if (current[i] != before[i] && current[i] != after[i]) matches = false
            }
            if (!matches) {
                synced.clear(idx)
                external.clear(idx)
                continue
            }
            for (z in z0 until z0 + 16) for (x in x0 until x0 + 16) {
                val i = z * JourneyMapFiles.REGION + x
                if (before[i] != after[i] && current[i] != after[i]) {
                    current[i] = after[i]
                    changed = true
                }
            }
        }
        return changed
    }

    private fun computeFreshOrLoaded(patch: LivePatch, level: ClientLevel): BitSet? {
        val skip = BitSet(LivePatch.CHUNKS_PER_REGION)
        for (i in 0 until LivePatch.CHUNKS_PER_REGION) {
            if (!patch.fillEmpty.get(i) && !patch.replace.get(i)) continue
            if (patch.leaveAlone(level, patch.regionX * 32 + (i and 31), patch.regionZ * 32 + (i shr 5))) skip.set(i)
        }
        return skip.takeUnless { it.isEmpty }
    }

    private fun computeOldChunks(patch: LivePatch, folder: Path): BitSet? {
        if (patch.fillEmpty.isEmpty) return null
        val age = MapAge.of(patch.dimension) { x, z -> JourneyMapFiles.regionFile(folder, x, z) } ?: return null
        if (!age.mayHoldOld(patch.regionX, patch.regionZ)) return null
        val old = BitSet(LivePatch.CHUNKS_PER_REGION)
        val baseCx = patch.regionX * 32
        val baseCz = patch.regionZ * 32
        var i = patch.fillEmpty.nextSetBit(0)
        while (i >= 0) {
            if (age.isOld(baseCx + (i and 31), baseCz + (i shr 5))) old.set(i)
            i = patch.fillEmpty.nextSetBit(i + 1)
        }
        return old.takeUnless { it.isEmpty }
    }

    internal fun mergePatch(
        pixels: IntArray,
        patch: LivePatch,
        oldChunks: BitSet?,
        skipChunks: BitSet? = null,
    ): MergeResult {
        var changed = false
        val synced = BitSet(LivePatch.CHUNKS_PER_REGION)
        val external = BitSet(LivePatch.CHUNKS_PER_REGION)
        val fresh = BitSet(LivePatch.CHUNKS_PER_REGION)
        for (idx in 0 until LivePatch.CHUNKS_PER_REGION) {
            if (skipChunks?.get(idx) == true) continue
            val isReplace = patch.replace.get(idx)
            val isFill = patch.fillEmpty.get(idx)
            if (!isReplace && !isFill) continue
            val allowReplace = isReplace || oldChunks?.get(idx) == true
            val cx = idx and 31
            val cz = idx shr 5
            if (patch.countInChunk(cx, cz) != 256) continue
            val x0 = cx * 16
            val z0 = cz * 16
            var existingOpaque = 0
            var anyWritten = false
            for (pz in z0 until z0 + 16) {
                for (px in x0 until x0 + 16) {
                    val flat = patch.flatColour(px, pz)
                    // On a cave layer JourneyMap may leave solid rock empty.
                    if (flat == 0 && patch.layer == MapLayers.SURFACE) continue
                    val i = pz * JourneyMapFiles.REGION + px
                    val colour = patch.painted?.get(i)?.takeIf(JourneyMapPainter::isPainted) ?: flat
                    val wasOpaque = pixels[i] ushr 24 != 0
                    if (wasOpaque) {
                        existingOpaque++
                        if (!allowReplace) continue
                    }
                    if (pixels[i] != colour) {
                        pixels[i] = colour
                        changed = true
                    }
                    anyWritten = true
                }
            }
            if (allowReplace) {
                if (anyWritten) synced.set(idx)
            } else {
                if (existingOpaque == 0 && anyWritten) synced.set(idx)
                else if (existingOpaque > 0) external.set(idx)
            }
            if (synced.get(idx) && (existingOpaque == 0 || oldChunks?.get(idx) == true)) fresh.set(idx)
        }
        return MergeResult(changed, synced, external, fresh)
    }

    private const val MAX_QUEUE = 8
    private const val MAX_WRITING = 1
}
