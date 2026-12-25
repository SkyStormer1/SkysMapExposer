package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientLevel
import java.nio.file.Path

/**
 * Which of a server's worlds you are in, dimension by dimension, as the map mod tells them apart ([MapAdapter.worlds]). One
 * address can have several, such as a lobby and a survival world, whose dimensions have the same names.
 *
 * The main world of a dimension is the first one you were in since this was kept, whatever the map mod calls it: all that was
 * noted before counts as its. [mains] has its id, by dimension, and [keep] writes a new one down. Null if they can't be read:
 * then nothing is told apart, and no other world is taken for the main one. Client thread.
 */
class Worlds(mains: Map<String, String>?, private val keep: (dimension: String, id: String) -> Unit) {

    /**
     * What the map mod says: its id for the world of each dimension it knows one of, and whether that is [settled] for the
     * dimension you are in. If not, it is waited for, but no longer than [patience] ticks; without end if it is picked [byHand].
     */
    class Reading(val ids: Map<String, String>, val settled: Boolean, val patience: Int, val byHand: Boolean = false)

    private val mains = mains?.let { HashMap(it) }
    private var ids = emptyMap<String, String>()
    private var waited = 0

    /** The dimensions whose world is not the main one, with its id. Replaced whole, never changed. */
    var others: Map<String, String> = emptyMap()
        private set

    /** Whether it is known which world you are in, or it is no longer waited for. */
    var settled = false
        private set

    /** You are in another level now, whose world may not be known yet. */
    fun moved() {
        settled = false
        waited = 0
    }

    /** Each tick, with you in dimension [here]. Whether the [others] are not the same any more. */
    fun take(reading: Reading?, here: String): Boolean {
        val mains = mains ?: return false.also { settled = true }
        val before = others
        // Before it has settled it may still say the last world's.
        if (reading != null && (reading.settled || settled)) {
            ids = ids + reading.ids
            val id = ids[here]
            if (reading.settled && id != null && here !in mains) {
                mains[here] = id
                keep(here, id)
            }
            others = ids.filter { (dimension, one) -> mains[dimension].let { it != null && it != one } }
        }
        if (!settled) settled = reading?.settled == true || (reading?.byHand != true && ++waited >= (reading?.patience ?: NO_MAP_TICKS))
        return others != before
    }

    companion object {
        /** How long a map mod that has nothing to say yet is waited for. */
        private const val NO_MAP_TICKS = 200

        private const val FILE = "worlds.properties"

        /** Those of the server you are on; null outside one, in single player, and without a map mod that can tell. Client thread. */
        var current: Worlds? = null
            private set

        private var level: ClientLevel? = null

        /** You joined a server whose notes are in [folder], or were moved on to another. */
        fun joined(folder: Path?, map: String?) {
            level = null
            current = if (folder == null || map == null || Minecraft.getInstance().hasSingleplayerServer()) null else open(folder.resolve(FILE), map)
        }

        fun left() {
            level = null
            current = null
        }

        fun tick(now: ClientLevel?, adapter: MapAdapter?) {
            val worlds = current ?: return
            now ?: return
            if (now !== level) {
                level = now
                worlds.moved()
            }
            val here = MapExposerClient.dimensionOf(now)
            val before = worlds.settled
            val changed = worlds.take(adapter?.worlds(now), here)
            if (changed || worlds.settled != before) {
                Log.info("World of {}: {}{}", here, worlds.others[here]?.let { "another one, $it" } ?: "the main one", if (worlds.settled) "" else " as far as known yet")
            }
        }

        /** The main worlds in [file] by the ids of map mod [map]; another map mod has ids of its own. */
        internal fun open(file: Path, map: String): Worlds {
            val prefix = "$map "
            val mains = try {
                SafeFiles.readProperties(file).entries.associate { (key, id) -> key.toString() to id.toString() }
                    .filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
            } catch (e: Exception) {
                Log.warn("Could not read {}, so this server's worlds are not told apart: {}", file, e.toString())
                null
            }
            return Worlds(mains) { dimension, id ->
                try {
                    val all = SafeFiles.readProperties(file)
                    all.setProperty(prefix + dimension, id)
                    SafeFiles.writeProperties(file, all, "The main world of each dimension, as each map mod calls it")
                } catch (e: Exception) {
                    Log.warn("Could not write down the main world of {}: {}", dimension, e.toString())
                }
            }
        }
    }
}
