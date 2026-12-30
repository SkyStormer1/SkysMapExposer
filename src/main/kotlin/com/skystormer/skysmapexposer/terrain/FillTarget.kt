package com.skystormer.skysmapexposer.terrain

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.Session
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.multiplayer.ClientLevel
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.PalettedContainerFactory

/**
 * Somewhere rebuilt chunks go: Bobby, Voxy or Distant Horizons. Each is touched only when that mod
 * is installed (its classes are compiled against, never shipped), and each only gets chunks it
 * has nothing better for.
 */
internal interface FillTarget {
    val name: String

    /**
     * Whether this chunk should be built for this mod: never over real data. Throws when the mod
     * cannot say what it has (the fill then drops it, with the reason); not knowing is never "nothing".
     * Called off the client thread.
     */
    fun wants(pos: ChunkPos): Boolean

    /** Of [positions], the ones [wants] says yes to; a mod may ask about them all at once. Called off the client thread. */
    fun wanted(positions: List<ChunkPos>): Set<ChunkPos> = positions.filterTo(HashSet()) { wants(it) }

    /**
     * The work on a chunk that needs nothing of the mod's (turning it into the mod's own form), done
     * on a rebuilding thread, several at once, before [accept]. Must not touch the mod itself.
     */
    fun prepare(chunk: BuiltChunk): Any? = null

    /** Asks the mod what [accept] has to know first and may take a while to find out. Called right before it, but not while the game may wait. */
    fun askFirst(chunk: BuiltChunk, prepared: Any?) {}

    /**
     * Hands one chunk over, with what [prepare] made of it. Called off the client thread, one chunk at a time. The game may
     * wait for it ([giveUnlessSeen]), so what is slow goes in [askFirst].
     */
    fun accept(chunk: BuiltChunk, prepared: Any?)

    /**
     * It was handed [prepared] for [pos], which live sync's records will have as [record]. False where there is no telling later
     * whether the mod took it in: then it is not put on record. Quick, as [accept].
     */
    fun noted(pos: ChunkPos, prepared: Any?, record: Int): Boolean = true

    /** Whether the mod is still working through what it was given, so the fill should wait. */
    fun busy(): Boolean = false

    /** After each small area; [last] once more when the fill is over, so what it wrote last shows too. */
    fun afterBatch(last: Boolean = false) {}

    /** The same mod for live sync in [dimension], for what it has on record there. */
    fun sync(session: Session, dimension: String): SyncTarget? = null

    /** Once the fill is over, however it ended, dropped or not: let go of what it held for the fill. */
    fun finished() {}

    companion object {
        /**
         * Has [give] hand a chunk over, unless [leaveAlone] says you have been there. [visits] is locked for both: the real
         * chunk is noted there as it comes, so it always reaches the mod after ours, never before. The client thread notes
         * that and may wait here, so what is slow goes in [askFirst].
         */
        internal inline fun giveUnlessSeen(visits: Any, askFirst: () -> Unit, leaveAlone: () -> Boolean, give: () -> Unit): Boolean {
            askFirst()
            return synchronized(visits) {
                if (leaveAlone()) false else true.also { give() }
            }
        }

        /** Whether [mod] is here to be filled or kept in sync. Never Voxy on 26.4: it has no 26.4 build yet, and nothing may touch another version's. */
        fun isInstalled(mod: String): Boolean {
            //? if >=26.4 {
            /*if (mod == "voxy") return false
            *///?}
            return FabricLoader.getInstance().isModLoaded(mod)
        }

        /** The installed mods ticked in the settings. */
        fun chosen(): List<String> = installed().filter { it in Config.farTerrain }

        /** The installed mods' names, for the settings screen. */
        fun installed(): List<String> = buildList {
            if (isInstalled("bobby")) add("Bobby")
            if (isInstalled("voxy")) add("Voxy")
            if (isInstalled("distanthorizons")) add("Distant Horizons")
        }

        /** Has [create] open a mod; one of a version this does not fit is no more than one that can't be opened. */
        internal inline fun <T> opening(create: () -> Result<T>): Result<T> = try {
            create()
        } catch (e: Exception) {
            Result.failure(e)
        } catch (e: LinkageError) {
            Result.failure(e)
        }

        /** Opens [mod], by its name in the settings, in [level]; or why that can't be done now. Call within [opening], on the client thread. */
        fun create(mod: String, level: ClientLevel, factory: PalettedContainerFactory): Result<FillTarget> = when (mod) {
            "Bobby" -> BobbyTarget.create(level, factory)
            "Voxy" -> VoxyTarget.create(level)
            else -> DhTarget.create(level)
        }

        /** The answer for a mod that can't be opened, with [why] for the player. */
        internal fun <T> cannot(why: String): Result<T> = Result.failure(IllegalStateException(why))

        /**
         * The targets ready in [level] right now, with a note for each installed one that is not.
         * Call on the client thread. Each mod is asked itself whether it already has a chunk.
         */
        fun ready(level: ClientLevel, factory: PalettedContainerFactory): Pair<List<FillTarget>, List<String>> {
            val targets = ArrayList<FillTarget>()
            val notes = ArrayList<String>()
            for (mod in chosen()) opening { create(mod, level, factory) }.fold({ targets += it }, { notes += "$mod: ${it.message}" })
            return targets to notes
        }
    }
}
