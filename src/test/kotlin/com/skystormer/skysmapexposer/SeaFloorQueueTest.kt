package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.SeaFloor
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.ConcurrentHashMap

class SeaFloorQueueTest {
    /** Counts how often it is gone through or searched. */
    private class Counted(builds: Collection<Int>) : HashSet<Int>(builds) {
        var times = 0

        override fun iterator(): MutableIterator<Int> {
            times++
            return super.iterator()
        }

        override fun remove(element: Int): Boolean {
            times++
            return super.remove(element)
        }
    }

    @Test
    fun `builds let go of wait for nothing any more, the others still do`() {
        val queued = ConcurrentHashMap<String, MutableSet<Int>>()
        queued["both"] = ConcurrentHashMap.newKeySet<Int>().apply { addAll(listOf(1, 2)) }
        queued["gone"] = ConcurrentHashMap.newKeySet<Int>().apply { addAll(listOf(1, 3)) }
        queued["kept"] = ConcurrentHashMap.newKeySet<Int>().apply { add(2) }
        SeaFloor.letGoOf(queued, setOf(1, 3))
        assertEquals(mapOf("both" to setOf(2), "kept" to setOf(2)), queued.mapValues { it.value.toSet() })
    }

    @Test
    fun `the list is gone through once, however many are let go of`() {
        val sets = List(500) { Counted(listOf(it, 1_000)) }
        val queued = ConcurrentHashMap<Int, MutableSet<Int>>()
        sets.forEachIndexed { i, set -> queued[i] = set }
        SeaFloor.letGoOf(queued, (0 until 500).toSet())
        assertEquals(500, queued.size)
        assertTrue(sets.all { it.times == 1 && it.size == 1 })
    }
}
