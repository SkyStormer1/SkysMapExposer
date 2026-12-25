package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.XaeroGapStore
import com.skystormer.skysmapexposer.overlay.VisitLog
import net.minecraft.core.registries.Registries
import net.minecraft.resources.Identifier
import net.minecraft.resources.ResourceKey
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.Blocks
import net.minecraft.world.level.block.state.BlockState

/*
 * Small things several parts of the mod do the same way, kept in one place.
 */

/**
 * [x] and [z] in one Long, [x] in the high half, for keys of maps and sets. Only for keys kept in
 * memory: keys that are saved are [chunkKey]s.
 */
fun packXZ(x: Int, z: Int): Long = (x.toLong() shl 32) or (z.toLong() and 0xFFFFFFFFL)

/** The x of [packXZ]. */
fun xOf(packed: Long): Int = (packed shr 32).toInt()

/** The z of [packXZ]. */
fun zOf(packed: Long): Int = packed.toInt()

/** What went wrong, in as few words as there are. */
val Throwable.said: String get() = message ?: javaClass.simpleName

/**
 * A chunk as this mod saves it in its records ([VisitLog], [XaeroGapStore]): [chunkX] in the low half and
 * [chunkZ] in the high, the other way round from [packXZ]. Saved files depend on it, so it stays.
 */
fun chunkKey(chunkX: Int, chunkZ: Int): Long = (chunkX.toLong() and 0xFFFFFFFFL) or (chunkZ.toLong() shl 32)

/** Gives each key the value [now] says it has, and tells whether any was another before. */
fun <K> MutableMap<K, Int>.refresh(now: (K) -> Int): Boolean {
    var changed = false
    for (entry in entries) {
        val value = now(entry.key)
        if (value == entry.value) continue
        entry.setValue(value)
        changed = true
    }
    return changed
}

/** The checksum of [parts], one after another, kept in saved files to tell a damaged one. */
fun crc(vararg parts: ByteArray): Int = java.util.zip.CRC32().apply { parts.forEach(::update) }.value.toInt()

/** Daemon threads called [name] for a pool, at low priority unless told otherwise. */
fun daemonThreads(name: String, priority: Int = Thread.MIN_PRIORITY): java.util.concurrent.ThreadFactory =
    java.util.concurrent.ThreadFactory { task -> Thread(task, name).apply { isDaemon = true; this.priority = priority } }

/** Runs [work] on a daemon thread called [name], at low priority unless told otherwise. */
fun background(name: String, priority: Int = Thread.MIN_PRIORITY, work: () -> Unit): Thread =
    Thread(work, name).apply {
        isDaemon = true
        this.priority = priority
        start()
    }

/**
 * Lets go of entries, first put first, until at most [max] are left, but never of one whose key is
 * in any of [keep], which may leave more than [max]. Not thread safe.
 */
fun <K, V> MutableMap<K, V>.trimTo(max: Int, keep: Collection<Set<K>>) {
    if (size <= max) return
    val entries = entries.iterator()
    while (size > max && entries.hasNext()) {
        val key = entries.next().key
        if (keep.none { key in it }) entries.remove()
    }
}

/** A map that keeps only the [keep] entries used most lately, letting go of the rest. Not thread safe. */
fun <K, V> lruMap(keep: Int): LinkedHashMap<K, V> = object : LinkedHashMap<K, V>(16, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, V>) = size > keep
}

/** A set that keeps only the [keep] entries added most lately ([lruMap]), letting go of the rest. Not thread safe. */
fun <T> lruSet(keep: Int): MutableSet<T> = java.util.Collections.newSetFromMap(lruMap(keep))

/** [colour] (0xAARRGGBB) times [tint] (0xRRGGBB), channel by channel as the maps tint, keeping [colour]'s alpha. */
fun multiplyColour(colour: Int, tint: Int): Int {
    fun channel(shift: Int) = ((colour shr shift) and 0xFF) * ((tint shr shift) and 0xFF) / 255
    return (colour and -0x1000000) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

/** [colour] with each channel times [factor], keeping its alpha. */
fun shadeColour(colour: Int, factor: Float): Int {
    fun channel(shift: Int) = (((colour ushr shift) and 255) * factor).toInt().coerceIn(0, 255)
    return (colour and -0x1000000) or (channel(16) shl 16) or (channel(8) shl 8) or channel(0)
}

/** [top] over opaque [base] at an alpha of [alpha], from 0 to 255; the result is opaque. */
fun overColour(base: Int, top: Int, alpha: Int): Int {
    fun mix(shift: Int) = (((base ushr shift) and 255) * (255 - alpha) + ((top ushr shift) and 255) * alpha + 127) / 255
    return -0x1000000 or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
}

/** The game's key for dimension [id] ("minecraft:the_nether"). */
fun levelKey(id: String): ResourceKey<Level> = ResourceKey.create(Registries.DIMENSION, Identifier.parse(id))

/** Water itself; a waterlogged block counts as the block it is, as the maps see it. */
fun isWaterBlock(state: BlockState): Boolean = state.block == Blocks.WATER
