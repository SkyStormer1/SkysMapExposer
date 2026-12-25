package com.skystormer.skysmapexposer.serverdata

import com.skystormer.skysmapexposer.Config
import com.skystormer.skysmapexposer.pins.Markers
import com.skystormer.skysmapexposer.pins.PlayerMotion
import com.skystormer.skysmapexposer.serverdata.lss.FarPlayerWire
import com.skystormer.skysmapexposer.serverdata.lss.WireBytes
import com.skystormer.skysmapexposer.serverdata.lss.WireFormatException
import io.netty.buffer.Unpooled
import net.minecraft.network.FriendlyByteBuf
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotSame
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.UUID

class FarPlayersTest {
    private val ann = UUID(1, 2)
    private val bob = UUID(-3, 4)
    private val overworld = "minecraft:overworld"

    private fun roster(epoch: Int, full: Boolean, added: List<Triple<Int, UUID, String>> = emptyList(), removed: List<Int> = emptyList()): ByteArray =
        WireBytes.Writer(64).apply {
            writeVarInt(epoch)
            writeByte(if (full) 1 else 0)
            writeVarInt(added.size)
            for ((index, uuid, name) in added) {
                writeVarInt(index)
                writeLong(uuid.mostSignificantBits)
                writeLong(uuid.leastSignificantBits)
                writeUtf(name)
            }
            writeVarInt(removed.size)
            removed.forEach { writeVarInt(it) }
        }.toByteArray()

    /** One player after another: index, x, y, z in sixteenths of a block. The first wears something and rides a boat if [extras]. */
    private fun updates(epoch: Int, dimension: String, vararg at: IntArray, extras: Boolean = false, vehicle: Int = 1): ByteArray =
        WireBytes.Writer(64).apply {
            writeVarInt(epoch)
            writeUtf(dimension)
            writeVarInt(10)
            writeVarInt(if (extras) 2 else 0)
            if (extras) {
                writeUtf("minecraft:diamond_helmet")
                writeUtf("minecraft:oak_boat")
            }
            writeVarInt(at.size)
            at.forEachIndexed { i, it ->
                writeVarInt(it[0])
                writeByte(if (extras && i == 0) 3 else 0)
                for (n in 1..3) writeInt(it[n])
                repeat(4) { writeByte(it) }
                repeat(3) { writeShort(-256) }
                if (extras && i == 0) {
                    writeVarInt(1)
                    writeVarInt(1)
                    repeat(5) { writeVarInt(0) }
                    writeVarInt(vehicle)
                    writeLong(7)
                    writeLong(8)
                    repeat(3) { writeInt(99) }
                    writeByte(1)
                    writeByte(2)
                }
            }
        }.toByteArray()

    private fun FarPlayerTracker.roster(body: ByteArray, now: Long = 0) = onRoster(FarPlayerWire.decodeRoster(body), now)
    private fun FarPlayerTracker.updates(body: ByteArray, now: Long = 0) = onUpdates(FarPlayerWire.decodeUpdates(body), now)

    private fun two() = FarPlayerTracker().apply {
        roster(roster(1, true, listOf(Triple(0, ann, "Ann"), Triple(1, bob, "Bob"))))
        updates(updates(1, overworld, intArrayOf(0, 160, 1024, -8), intArrayOf(1, 16, 16, 16)))
    }

    // --- The messages ---

    @Test
    fun `positions are read past armour and vehicles`() {
        val read = FarPlayerWire.decodeUpdates(updates(5, overworld, intArrayOf(3, 160, 1024, -8), intArrayOf(300, -16, 0, 1), extras = true))
        assertEquals(5, read.epoch)
        assertEquals(overworld, read.dimension)
        assertEquals(listOf(FarPlayerWire.UpdateEntry(3, 10.0, 64.0, -0.5), FarPlayerWire.UpdateEntry(300, -1.0, 0.0, 0.0625)), read.entries)
    }

    @Test
    fun `what we want is written as the server reads it`() {
        assertArrayEquals(byteArrayOf(1, 0, 0, 0, 0), FarPlayerWire.encodePrefs(FarPlayerWire.Prefs(true, 0, 0, false, 0)))
        assertArrayEquals(byteArrayOf(0, 0x80.toByte(), 1, 5, 1, 0), FarPlayerWire.encodePrefs(FarPlayerWire.Prefs(false, 128, 5, true, 0)))
    }

    @Test
    fun `bad messages are refused, whatever is wrong with them`() {
        val good = updates(1, overworld, intArrayOf(0, 1, 2, 3), extras = true)
        for (cut in good.indices) assertThrows(WireFormatException::class.java) { FarPlayerWire.decodeUpdates(good.copyOf(cut)) }
        assertThrows(WireFormatException::class.java) { FarPlayerWire.decodeUpdates(good + 0) }
        assertThrows(WireFormatException::class.java) { FarPlayerWire.decodeUpdates(updates(1, overworld, intArrayOf(0, 1, 2, 3), extras = true, vehicle = 2)) }
        val names = roster(1, true, listOf(Triple(0, ann, "Ann")), listOf(4))
        for (cut in names.indices) assertThrows(WireFormatException::class.java) { FarPlayerWire.decodeRoster(names.copyOf(cut)) }
        val tooMany = WireBytes.Writer(8).writeVarInt(1).writeByte(1).writeVarInt(1025).toByteArray()
        assertThrows(WireFormatException::class.java) { FarPlayerWire.decodeRoster(tooMany) }
    }

    @Test
    fun `the game takes any bytes without an error`() {
        val junk = byteArrayOf(-1, -1, -1, -1, -1, -1)
        val buf = FriendlyByteBuf(Unpooled.wrappedBuffer(junk))
        assertArrayEquals(junk, Protocol.FarUpdates.CODEC.decode(buf).body)
        assertEquals(0, buf.readableBytes())
        FarPlayers.look(overworld, wanted = true, now = 0)
        try {
            FarPlayers.roster(roster(1, true, listOf(Triple(0, ann, "Ann"))))
            FarPlayers.updates(updates(1, overworld, intArrayOf(0, 160, 1024, -8)))
            assertTrue(FarPlayers.fromServer, "messages are read")
            FarPlayers.updates(junk)
            FarPlayers.roster(junk)
            assertTrue(FarPlayers.fromServer)
        } finally {
            FarPlayers.left()
        }
    }

    // --- Who is where ---

    @Test
    fun `players are where the server says, and only a new position is a new player`() {
        val tracker = two()
        val first = tracker.players(0)
        assertEquals(listOf("Ann", "Bob"), first.map { it.label })
        assertEquals(listOf(10.0, 64.0, -0.5), first[0].let { listOf(it.x, it.y, it.z) })
        assertTrue(first.all { it.fromServer })
        assertSame(first, tracker.players(60_000), "standing still, the server says nothing, and they are still there")
        tracker.updates(updates(1, overworld, intArrayOf(1, 32, 16, 16)), 60_000)
        val second = tracker.players(60_000)
        assertNotSame(first, second)
        assertSame(first[0], second[0])
        assertEquals(2.0, second[1].x)
    }

    @Test
    fun `someone no longer sent goes away after a moment, and not twice`() {
        val tracker = two()
        tracker.roster(roster(1, false, removed = listOf(0)), 1000)
        assertEquals(2, tracker.players(1000 + FarPlayerTracker.KEEP_MS - 1).size)
        val left = tracker.players(1000 + FarPlayerTracker.KEEP_MS)
        assertEquals(listOf("Bob"), left.map { it.label })
        assertSame(left, tracker.players(90_000))
    }

    @Test
    fun `someone sent again in time never goes away`() {
        val tracker = two()
        // A new full list is followed by everyone's position.
        tracker.roster(roster(2, true, listOf(Triple(0, bob, "Bob"), Triple(1, ann, "Ann"))), 1000)
        assertEquals(2, tracker.players(1000).size)
        tracker.updates(updates(2, overworld, intArrayOf(1, 0, 0, 0)), 1100)
        assertEquals(listOf("Ann"), tracker.players(10_000).map { it.label })
        assertEquals(0.0, tracker.players(10_000)[0].x)
    }

    @Test
    fun `messages that belong to another list are ignored`() {
        val tracker = two()
        val before = tracker.players(0)
        tracker.updates(updates(2, overworld, intArrayOf(0, 0, 0, 0)))
        tracker.updates(updates(1, overworld, intArrayOf(9, 0, 0, 0)))
        tracker.roster(roster(7, false, removed = listOf(0, 1)))
        assertSame(before, tracker.players(90_000))
    }

    @Test
    fun `an index given to someone else is not mixed up`() {
        val tracker = two()
        val cat = UUID(5, 5)
        tracker.roster(roster(1, false, listOf(Triple(0, cat, "Cat"))), 0)
        tracker.updates(updates(1, overworld, intArrayOf(0, 48, 0, 0)), 0)
        assertEquals(mapOf("Bob" to 1.0, "Cat" to 3.0), tracker.players(5000).associate { it.label to it.x })
    }

    @Test
    fun `another dimension starts with nobody from the last one`() {
        val tracker = two()
        tracker.updates(updates(1, "minecraft:the_nether", intArrayOf(1, 0, 0, 0)))
        assertEquals("minecraft:the_nether", tracker.dimension)
        assertEquals(listOf("Bob"), tracker.players(0).map { it.label })
        tracker.clear()
        assertTrue(tracker.players(0).isEmpty())
    }

    @Test
    fun `positions out of the world are not shown`() {
        val tracker = two()
        tracker.updates(updates(1, overworld, intArrayOf(0, Int.MAX_VALUE, 0, 0)))
        assertEquals(10.0, tracker.players(0)[0].x)
    }

    @Test
    fun `the other mod's list is taken over as it is`() {
        val tracker = FarPlayerTracker()
        fun at(uuid: UUID, x: Double, stamp: Long) = FarPlayerTracker.Other(uuid, "x", x, 0.0, 0.0, stamp)
        tracker.copyFrom(overworld, listOf(at(ann, 1.0, 1), at(bob, 1.0, 1)), 0)
        val first = tracker.players(0)
        tracker.copyFrom(overworld, listOf(at(ann, 1.0, 1), at(bob, 2.0, 2)), 10)
        val second = tracker.players(10)
        assertSame(first[0], second[0])
        assertEquals(2.0, second[1].x)
        tracker.copyFrom(null, emptyList(), 20)
        assertTrue(tracker.players(5000).isEmpty())
    }

    @Test
    fun `the server is the source of players only once it says something about them here`() {
        val nether = "minecraft:the_nether"
        val wait = FarPlayers.ANSWERS_WITHIN_MS
        // The messages themselves are timed by the clock, so this goes by it too.
        val start = System.nanoTime() / 1_000_000L
        try {
            FarPlayers.look(overworld, wanted = true, start)
            assertFalse(FarPlayers.fromServer, "asked is not answered")
            assertFalse(FarPlayers.silent(start + wait - 1), "it may still answer")
            assertTrue(FarPlayers.silent(start + wait))
            FarPlayers.roster(byteArrayOf(-1, -1))
            assertFalse(FarPlayers.fromServer, "a message that can't be read is no answer")

            FarPlayers.roster(roster(1, true))
            assertTrue(FarPlayers.fromServer, "nobody else is there, and the server says so")
            assertFalse(FarPlayers.silent(start + 10 * wait))

            FarPlayers.look(nether, wanted = true, start + 20 * wait)
            assertFalse(FarPlayers.fromServer, "that was about the overworld")
            assertFalse(FarPlayers.silent(start + 20 * wait))
            assertTrue(FarPlayers.silent(start + 21 * wait))
            FarPlayers.updates(updates(1, overworld))
            assertFalse(FarPlayers.fromServer, "still on its way from before")
            FarPlayers.updates(updates(1, nether))
            assertTrue(FarPlayers.fromServer)

            FarPlayers.look(nether, wanted = false, start + 22 * wait)
            assertFalse(FarPlayers.fromServer || FarPlayers.silent(start + 30 * wait), "switched off")
        } finally {
            FarPlayers.left()
        }
    }

    // --- Together with BlueMap ---

    @Test
    fun `everyone is there once, the server's word first`() {
        val fromServer = two().players(0)
        val cat = Markers.Player(UUID(5, 5), "Cat", 7.0, 0.0, 0.0, map = "world")
        val blueMaps = listOf(Markers.Player(ann, "Ann", 500.0, 0.0, 0.0, map = "world"), cat)
        val here = FarPlayers.merge(fromServer, blueMaps, sameDimension = true)
        assertEquals(mapOf("Ann" to 10.0, "Bob" to 1.0, "Cat" to 7.0), here.associate { it.label to it.x })
        assertEquals(3, here.size)
        assertEquals(listOf(cat), FarPlayers.merge(fromServer, blueMaps, sameDimension = false), "BlueMap still has Ann in the dimension she left")
    }

    @Test
    fun `the server hears nothing with server data off, and never that you share unless you said so`() {
        assertNull(FarPlayers.prefs(wanted = false, serverData = false, share = false, toldBefore = false))
        assertEquals(FarPlayerWire.Prefs(true, 0, 0, false, 0), FarPlayers.prefs(wanted = true, serverData = true, share = false, toldBefore = false))
        assertEquals(FarPlayerWire.Prefs(false, 0, 0, false, 0), FarPlayers.prefs(wanted = false, serverData = false, share = false, toldBefore = true))
    }

    // --- How heads move ---

    @Test
    fun `without smoothing a head is exactly where the last position says`() {
        val entry = PlayerMotion.Entry()
        fun shown(x: Double, now: Long, loaded: DoubleArray? = null) =
            PlayerMotion.moved(entry, Markers.Player(ann, "Ann", x, 64.0, 0.0, map = "world"), loaded, now, Config.HeadMotion.NONE)[0]
        assertEquals(0.0, shown(0.0, 1))
        assertEquals(50.0, shown(50.0, 2))
        assertEquals(48.0, shown(48.0, 3), "also backwards")
        assertEquals(49.25, shown(48.0, 4, doubleArrayOf(49.25, 64.0, 0.0)), "the game itself has them")
        assertNull(entry.track)
    }

    @Test
    fun `going over from the server to BlueMap does not pull a head back`() {
        val entry = PlayerMotion.Entry()
        val second = 1_000_000_000L
        val start = 100 * second
        fun shown(player: Markers.Player, now: Long) = PlayerMotion.moved(entry, player, null, now, Config.HeadMotion.EXACT)[0]
        var last = 0.0
        for (i in 0..20) last = shown(Markers.Player(ann, "Ann", i * 2.5, 64.0, 0.0, fromServer = true), start + i * second / 2)
        // BlueMap's first position is from a second ago.
        for (i in 0..8) {
            val now = start + (20 + i) * second / 2
            val next = shown(Markers.Player(ann, "Ann", 45.0 + i * 2.5, 64.0, 0.0, map = "world"), now)
            assertTrue(next >= last - 0.01, "$next after $last")
            last = next
        }
        assertTrue(last > 50.0, "and goes on from there: $last")
    }
}
