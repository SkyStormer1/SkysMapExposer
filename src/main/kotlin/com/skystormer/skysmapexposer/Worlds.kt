package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.terrain.FarWorlds
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.ConcurrentHashMap

/**
 * Which of a server's worlds you are in, dimension by dimension, as the map mod tells them apart ([MapAdapter.worlds]). One
 * address can have several, such as a lobby and a survival world, whose dimensions have the same names. Each has notes of its
 * own ([ServerRecords.worlds]).
 *
 * The main world of a dimension is the first one you were in since this was kept, whatever the map mod calls it: all that was
 * noted before counts as its. [saved] has those ids, and the worlds whose notes were begun. Client thread, but for [waiting].
 */
class Worlds(private val map: String, private val saved: Saved, private val known: Known? = null, private var before: String? = null) {

    /** What is kept of a server's worlds, by the ids of one map mod, which are not another's. */
    interface Saved {
        /** The id of each dimension's main world. Null if that can't be read: then nothing is told apart, and no other world is taken for the main one. */
        val mains: Map<String, String>?

        /** The other worlds whose notes were begun, as (dimension, id). */
        val begun: Set<Pair<String, String>>

        /** Whose each store of the far terrain mods is ([Worlds.claim]). */
        val stores: Map<String, String> get() = emptyMap()

        fun main(dimension: String, id: String)

        fun store(name: String, world: String) {}

        /** Tries again what could not be written down before, if anything. */
        fun again() {}

        /** Whether it could be written down. */
        fun begin(dimension: String, id: String): Boolean

        /** Its notes are about to be copied from the main world's. Whether that was so before, and the game closed on it. */
        fun starting(dimension: String, id: String): Boolean = false
    }

    /**
     * What the map mod says: its id for the world of each dimension it is sure of one for, and whether that is [settled] for the
     * dimension you are in. If not, it is waited for, but no longer than [patience] ticks; without end if it is picked [byHand].
     * [mayBeOld]: just after a proxy moved you on, it may still be what was said of the server before.
     */
    class Reading(val ids: Map<String, String>, val settled: Boolean, val patience: Int, val byHand: Boolean = false, val mayBeOld: Boolean = false)

    /** What the settings have of the server's other worlds, by their names there ([forBlueMap]). */
    interface Known {
        /** Whether anything is set for [world]: then it is not the main one, even if it is the first one seen. */
        fun isSet(world: String): Boolean

        /** Whether you said that [world] is on the main world's BlueMap map of [dimension]: then it is the same one, whose spawn was moved, say. */
        fun isMains(world: String, dimension: String): Boolean
    }

    private val mains = saved.mains?.let { HashMap(it) }
    private val begun = HashSet(saved.begun)

    /** Those whose notes could not be begun: taken for the main world until you join again, as before worlds were told apart. */
    private val notBegun = HashSet<Pair<String, String>>()
    private var ids = emptyMap<String, String>()
    private var waited = 0
    private var here: String? = null

    /** What the map mod says of the dimension you are in, if it is sure. */
    val idHere: String? get() = ids[here]

    /** Whether you look at another world's map, picked but not confirmed: you are not in that one, and may not be to come. */
    private var viewing = false

    /** The dimensions whose world is not the main one, with its id. Replaced whole, never changed. */
    var others: Map<String, String> = emptyMap()
        private set

    /** Whether it is known which world you are in, or it is no longer waited for. */
    var settled = false
        private set

    /** Whether the map mod said itself which world you are in, in the level you are in now. */
    var told = false
        private set

    /** Whether you pick the world on the map yourself. Until you have, the map shows one that may not be the one you pick. */
    private var byHand = false

    /** Whether you were in more than one world here. Else nothing waits for the map mod to settle: it is the main one, as on nearly every server. */
    val several: Boolean get() = begun.isNotEmpty() || others.isNotEmpty() || notBegun.isNotEmpty()

    /** For [ServerRecords.worlds]: [others], with the map mod they are from. */
    val forRecords: Map<String, String> get() = others.filter { (dimension, id) -> dimension to id !in notBegun }.mapValues { nameOf(it.value) }

    /**
     * The dimensions whose world is not the one the server's BlueMap is set for, with the name of each in its settings
     * ([Config.Server.worlds]). Not the same as [others]: the first world you were in may be another one in the Nether than in the
     * Overworld. So where the map mod has one id for a world's dimensions, the Overworld says which world is the main one.
     */
    val forBlueMap: Map<String, String> get() {
        val mains = mains ?: return emptyMap()
        val first = mains[Config.OVERWORLD]
        return ids.filter { (dimension, id) ->
            id != first && (others[dimension] == id || others[Config.OVERWORLD] == id || Config.OVERWORLD to id in begun)
        }.mapValues { nameOf(it.value) }
    }

    /**
     * Whether the notes in use are those of world [id] of [dimension]. Yes where that can't be told. In another world than the main
     * one, those of a dimension you were never in there are the main world's, but not for you to change from here.
     */
    fun isNotesOf(dimension: String, id: String): Boolean {
        val mains = mains ?: return true
        val other = others[dimension]
        // If its notes could not be begun, those in use are the main world's.
        if (other != null) return other == id && dimension to other !in notBegun
        if (dimension !in ids && here in others) return false
        return mains[dimension].let { it == null || it == id }
    }

    /** You are in another level now, whose world may not be known yet. */
    fun moved() {
        settled = false
        told = false
        waited = 0
    }

    /** Each tick, with you in dimension [here]. */
    fun take(reading: Reading?, here: String) {
        this.here = here
        val mains = mains ?: return Unit.also { settled = true }
        val id = reading?.ids?.get(here)
        val sure = reading != null && reading.settled && !(reading.mayBeOld && id != null && id == before)
        viewing = !sure && settled && id != null && ids[here].let { it != null && it != id }
        // Before it has settled it may still say the last world's.
        if (reading != null && (sure || (settled && here !in ids))) {
            // Of the world before, whose other dimensions these were too.
            if (ids[here].let { it != null && it != id }) ids = emptyMap()
            ids = ids + reading.ids
            if (sure && id != null) {
                if (here !in mains && known?.isSet(nameOf(id)) != true) {
                    mains[here] = id
                    saved.main(here, id)
                }
                // Its other dimensions that you were in before, where the map mod has one id for all of a world's.
                for (dimension in mains.keys + begun.map { it.first }) if (dimension !in ids && (mains[dimension] == id || dimension to id in begun)) ids = ids + (dimension to id)
            }
            others = ids.filter { (dimension, one) -> mains[dimension].let { if (it == null) known?.isSet(nameOf(one)) == true else it != one } }
        }
        told = sure
        if (reading != null) byHand = reading.byHand
        if (!settled) settled = told || (reading?.byHand != true && ++waited >= (reading?.patience ?: NO_MAP_TICKS))
        if (settled) before = null
    }

    /** What world [id] is called in the settings and the notes. */
    private fun nameOf(id: String) = "$map $id"

    /**
     * Has the notes [records] of each other world begun that has none yet ([ServerRecords.startFromMain]), before any is used. One
     * that was there before worlds were told apart starts with a copy of the main world's: [isNew] says of a dimension that its
     * world can't have been. False if one can't be: then there are others to be made, without it ([forRecords]).
     */
    fun begin(records: ServerRecords, isNew: (dimension: String) -> Boolean): Boolean {
        var all = true
        for ((dimension, id) in others) {
            val world = dimension to id
            if (dimension !in records.worlds || world in begun) continue
            val ready = isNew(dimension) || records.startFromMain(dimension, cutShort = saved.starting(dimension, id))
            if (ready && saved.begin(dimension, id)) {
                begun += world
                records.keepStart()
            } else {
                // Else they would be taken for its own the next time, without what you see until then.
                if (ready) records.dropStart()
                notBegun += world
                all = false
            }
        }
        return all
    }

    /** The world whose land each store of a far terrain mod has, by [storeName]: its id, or [MAIN]. */
    private val stores = ConcurrentHashMap(saved.stores)

    private fun storeName(mod: String, dimension: String, store: String) = "$mod $dimension $store"

    /**
     * [mod] keeps the land of the world you are in, of [dimension], in [store]. It is that world's from now on, unless it is
     * another's already: a mod that can't tell a server's worlds apart has one for all. The main world gets its own in any case.
     */
    fun claim(mod: String, dimension: String, store: String) {
        if (!told || mains == null) return
        val world = others[dimension] ?: MAIN
        val name = storeName(mod, dimension, store)
        val whose = stores[name]
        if (whose == world || (whose == MAIN && isMains(world, dimension))) return
        val others = world != MAIN && !mayFill(mod, dimension, store)
        val sharer = if (others) world else whose
        if (sharer != null && stores.put("$name$SHARED$sharer", "yes") == null) saved.store("$name$SHARED$sharer", "yes")
        if (others) return
        stores[name] = world
        saved.store(name, world)
    }

    /** Whether [store] of [mod] has the land of the main world of [dimension]. */
    fun isMainsStore(mod: String, dimension: String, store: String): Boolean = stores[storeName(mod, dimension, store)] == MAIN

    /** Whether you said that world [id] is the main one, under another name. */
    private fun isMains(id: String, dimension: String): Boolean = known?.isMains(nameOf(id), dimension) == true

    /** Whether you were in more than one world with its land in [store] of [mod]. */
    fun isShared(mod: String, dimension: String, store: String): Boolean {
        val start = storeName(mod, dimension, store) + SHARED
        return stores.keys.any { it.startsWith(start) && !isMains(it.removePrefix(start), dimension) }
    }

    /**
     * Whether this mod may put land of the world you are in into [store] of [mod], null if that can't be told: not where another
     * world's land is. [apart]: the mods can tell most worlds apart in this game, so one nobody has yet is not the main world's.
     */
    fun mayFill(mod: String, dimension: String, store: String?, apart: Boolean = FarWorlds.APART): Boolean {
        val world = others[dimension] ?: return true
        if (isMains(world, dimension)) return store == null || stores[storeName(mod, dimension, store)].let { it == null || it == MAIN || it == world }
        store ?: return false
        val whose = stores[storeName(mod, dimension, store)] ?: return apart || stores.any { (name, one) -> one == MAIN && name.startsWith("$mod $dimension ") }
        return whose == world
    }

    /** Chunks the game got from the server while the map mod had not said whose world they are in ([told]), by dimension, with the minute. */
    private val unsure = HashMap<String, Long2IntOpenHashMap>()

    /** Those that are in no notes yet, as they came while nothing was to be noted ([isWaiting]). */
    private val unnoted = HashMap<String, Long2IntOpenHashMap>()

    /** Whether the notes in use are another world's than the one you are in, and are to be changed as soon as they can be. */
    private var wrongNotes = false

    /** The game got or let go of the server's chunk ([x], [z]) of [dimension]. Whether it may be noted now; if not, it is kept here ([takeUnnoted]). */
    fun saw(dimension: String, x: Int, z: Int, minute: Int): Boolean {
        fun into(chunks: HashMap<String, Long2IntOpenHashMap>) = chunks.getOrPut(dimension) { Long2IntOpenHashMap() }.put(chunkKey(x, z), minute)
        if (!told && (unsure[dimension]?.size ?: 0) < MOST_UNSURE) into(unsure)
        if (isWaiting) into(unnoted)
        return !isWaiting
    }

    /** Hands over the chunks that are in no notes yet, to be noted in the ones in use. */
    fun takeUnnoted(what: (dimension: String, x: Int, z: Int, minute: Int) -> Unit) = take(unnoted, what)

    /** The same, with those that were noted, but maybe in the wrong world: for the notes of another one. */
    fun takeUnsure(what: (dimension: String, x: Int, z: Int, minute: Int) -> Unit) {
        for ((dimension, chunks) in unnoted) unsure.getOrPut(dimension) { Long2IntOpenHashMap() }.putAll(chunks)
        unnoted.clear()
        take(unsure, what)
    }

    private fun take(from: HashMap<String, Long2IntOpenHashMap>, what: (String, Int, Int, Int) -> Unit) {
        val taken = HashMap(from)
        from.clear()
        for ((dimension, chunks) in taken) for (chunk in chunks.long2IntEntrySet()) what(dimension, chunk.longKey.toInt(), (chunk.longKey shr 32).toInt(), chunk.intValue)
    }

    /** The notes in use are for the world you are in. Whether there are chunks to be noted in them now ([takeUnnoted]). */
    fun rightNotes(): Boolean {
        if (told) unsure.clear()
        return unnoted.isNotEmpty()
    }

    /** Whether nothing is to be noted or written yet: this server has several worlds, or you pick them, and it is not known which one you are in, or you look at another one's map, or the notes in use are another's. */
    val isWaiting: Boolean get() = ((several || byHand) && !settled) || viewing || wrongNotes

    companion object {
        /** How long a map mod that has nothing to say yet is waited for. */
        private const val NO_MAP_TICKS = 200

        /** How often what could not be written down is tried again. */
        private const val AGAIN_TICKS = 600

        /** More than you come by in hours. */
        private const val MOST_UNSURE = 1 shl 18

        private const val FILE = "worlds.properties"

        /** After the name of one of the [stores]: more than one world has land in it. */
        private const val SHARED = " shared "

        /** The main world among the owners of [stores]. No map mod has an empty id. */
        private const val MAIN = ""

        /** Those of the server you are on; null outside one, in single player, and without a map mod that can tell. Client thread. */
        var current: Worlds? = null
            private set

        /** [isWaiting] of the [current] one, for any thread. */
        @Volatile var waiting = false
            private set

        private var level: ClientLevel? = null
        private var ticks = 0

        /** The name of the world you are in, if the server's BlueMap is not set for it ([forBlueMap]). Client thread. */
        fun here(): String? = current?.forBlueMap?.get(Minecraft.getInstance().level?.let(MapExposerClient::dimensionOf))

        /** You joined a server whose notes are in [folder], or were moved on to another. */
        fun joined(folder: Path?, map: String?) {
            this.folder = folder
            goOn(if (folder == null || map == null || Minecraft.getInstance().hasSingleplayerServer()) null else open(folder.resolve(FILE), map, Settings, current?.idHere))
        }

        fun left() {
            current?.saved?.again()
            goOn(null)
        }

        /** Where the notes of the server you are on are, by which it is told whether they moved. */
        private var folder: Path? = null

        /** The notes of the server you are on are in [now] from here on, as its addresses in the settings changed. */
        fun moveTo(now: Path?, map: String?) {
            if (current != null && now != null && now != folder) joined(now, map)
        }

        /** [Known] by the settings of the server you are on. */
        private object Settings : Known {
            private fun server() = Config.serverFor(MapExposerClient.addressOf(Minecraft.getInstance()))

            override fun isSet(world: String): Boolean = server()?.worlds?.containsKey(world) == true

            override fun isMains(world: String, dimension: String): Boolean {
                val server = server() ?: return false
                val set = server.worlds[world] ?: return false
                return set.url == server.url && server.maps[dimension].let { !it.isNullOrBlank() && it == set.maps[dimension] }
            }
        }

        /** [worlds] are those of the server you are on, still, in the same [level], or from now on. */
        fun goOn(worlds: Worlds?, level: ClientLevel? = null) {
            this.level = level
            worlds?.wrongNotes = false
            current = worlds
            waiting = worlds?.isWaiting == true
        }

        /** Before anything else each tick. Whether the notes in use, for [used], are another world's than the one you are in. */
        fun tick(now: ClientLevel?, adapter: MapAdapter?, used: Map<String, String>?): Boolean {
            val worlds = current ?: return false
            now ?: return false
            if (now !== level) {
                level = now
                worlds.moved()
            }
            if (++ticks % AGAIN_TICKS == 0) worlds.saved.again()
            val here = MapExposerClient.dimensionOf(now)
            val before = worlds.settled to worlds.others[here]
            worlds.take(adapter?.worlds(now), here)
            worlds.wrongNotes = worlds.settled && used != null && used != worlds.forRecords
            waiting = worlds.isWaiting
            if (worlds.settled to worlds.others[here] != before) {
                Log.info("World of {}: {}{}", here, worlds.others[here]?.let { "another one, $it" } ?: "the main one", if (worlds.settled) "" else " as far as known yet")
            }
            return worlds.wrongNotes
        }

        /**
         * Whether the map of [dimension] with its region files in [folder] is of the world whose notes are in use. Only then may a
         * copy be put back into it: by another world's notes, land you explored there would count as nobody's. Client thread.
         */
        fun isHere(dimension: String, folder: Path): Boolean = current?.several != true || MapMods.adapter?.isOfThisWorld(dimension, folder) != false

        /** The id of the world that Xaero's map in [folder] is of, the surface's or that of a cave layer: the name of its folder. */
        internal fun xaeroIdOf(folder: Path): String = (if (folder.parent?.fileName?.toString() == "caves") folder.parent.parent else folder).fileName.toString()

        /** What is kept in [file] of the worlds by the ids of map mod [map]. */
        internal fun open(file: Path, map: String, known: Known? = null, before: String? = null): Worlds {
            val all = try {
                SafeFiles.readProperties(file)
            } catch (e: Exception) {
                Log.warn("Could not read {}, so this server's worlds are not told apart: {}", file, e.toString())
                // Else all of them go by the main world's notes and BlueMap without a word.
                if (known != null) Ui.notice(Ui.text("skysmapexposer.common.worlds_unreadable", file.toString()))
                null
            }
            return Worlds(map, object : Saved {
                private val main = "main $map "
                private val other = "other $map "
                private val store = "store $map "
                private val starting = "starting $map "

                override val mains = all?.stringPropertyNames()?.filter { it.startsWith(main) }?.associate { it.removePrefix(main) to all.getProperty(it) }
                override val begun = all?.stringPropertyNames().orEmpty().filter { it.startsWith(other) }.mapTo(HashSet()) {
                    it.removePrefix(other).let { name -> name.substringBefore(' ') to name.substringAfter(' ') }
                }

                override val stores = all?.stringPropertyNames().orEmpty().filter { it.startsWith(store) }.associate { it.removePrefix(store) to all!!.getProperty(it) }

                /** Not written down yet, as the file could not be written. */
                private val left = LinkedHashMap<String, String>()

                override fun store(name: String, world: String) = keep(store + name, world)

                override fun main(dimension: String, id: String) = keep(main + dimension, id)

                private fun keep(name: String, value: String) {
                    left[name] = value
                    again()
                }

                override fun again() {
                    if (left.isNotEmpty() && put { left.forEach { (name, value) -> it.setProperty(name, value) } }) left.clear()
                }

                override fun begin(dimension: String, id: String): Boolean = put {
                    it.setProperty("$other$dimension $id", "begun")
                    it.remove("$starting$dimension $id")
                }

                override fun starting(dimension: String, id: String): Boolean {
                    var before = false
                    put { before = it.setProperty("$starting$dimension $id", "yes") != null }
                    return before
                }

                private fun put(change: (Properties) -> Unit): Boolean = try {
                    val now = SafeFiles.readProperties(file)
                    change(now)
                    SafeFiles.writeProperties(file, now, "The main world of each dimension, as each map mod calls it, and the others with notes of their own")
                    true
                } catch (e: Exception) {
                    Log.warn("Could not write down the worlds of this server: {}", e.toString())
                    false
                }
            }, known, before)
        }

        /**
         * Whether the world of a dimension needs no copy of the main world's notes, as its map ([folder]) is still empty. A far
         * terrain mod may have land of it from before. What there are no notes of counts as yours there, so it is safe without.
         */
        internal fun isNew(folder: Path?): Boolean = folder != null && !hasRegions(folder)

        /** Whether there is a region file in [folder] or the folders of its layers. */
        private fun hasRegions(folder: Path): Boolean = try {
            Files.isDirectory(folder) && Files.walk(folder, LAYERS_DEEP).use { files -> files.anyMatch { it.toString().let { name -> name.endsWith(".zip") || name.endsWith(".png") } } }
        } catch (e: Exception) {
            true
        }

        private const val LAYERS_DEEP = 4
    }
}
