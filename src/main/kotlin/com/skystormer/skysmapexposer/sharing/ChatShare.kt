package com.skystormer.skysmapexposer.sharing

import com.mojang.brigadier.CommandDispatcher
import com.skystormer.skysmapexposer.ChatButton
import com.skystormer.skysmapexposer.Log
import com.skystormer.skysmapexposer.MapMods
import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.trimTo
import com.skystormer.skysmapexposer.daemonThreads
import com.skystormer.skysmapexposer.pins.PlayerPings
import com.skystormer.skysmapexposer.sharing.ShareInbox.Companion.ASK
import com.skystormer.skysmapexposer.sharing.ShareInbox.Companion.MAX_MESSAGES
import com.skystormer.skysmapexposer.sharing.ShareInbox.Companion.ANSWER_WAIT
import com.skystormer.skysmapexposer.sharing.ShareInbox.Companion.MARKER
import net.fabricmc.fabric.api.client.command.v2.ClientCommands
import net.fabricmc.fabric.api.client.message.v1.ClientReceiveMessageEvents
import net.fabricmc.fabric.api.client.message.v1.ClientSendMessageEvents
import net.minecraft.client.Minecraft
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.network.chat.ChatType
import net.minecraft.network.chat.Component
import net.minecraft.network.chat.contents.TranslatableContents
import java.util.concurrent.Executors
import java.util.concurrent.ThreadLocalRandom

/**
 * Sharing waypoints you pick ([WaypointShare]) with another player of this mod through private
 * messages (`/msg`), so it works on any server without anything installed there, and nobody else
 * sees it. Terrain is far too big for chat; it goes by file ([TerrainFiles]).
 *
 * The waypoints are packed as one batch ([ShareFormat]), written as characters chat lets through
 * ([ChatChars]) and sent as numbered private messages. A vanilla server adds 20 to a player's spam
 * count per message, takes 1 off per server tick and kicks above 200; so messages go out [TICKS_PER_MESSAGE] server ticks
 * apart (by the world's clock, which slows when the server lags), leaving room for the player's
 * own chat. Being muted, or a server without /msg, stops it.
 *
 * Nobody without this mod is sent any of that. A player not yet known to have it first gets one
 * readable line saying what this is; their client, if it has the mod, hides it and answers, and
 * only then does the rest follow. With no answer, waypoints go instead as Xaero's own waypoint
 * lines ([ChatCoords.xaeroLine]), which Xaero's Minimap and JourneyMap read; nothing else is sent.
 * Waypoints can also go to everyone, as those lines in chat ([shareWaypointsWithEveryone]).
 *
 * Pings ([PlayerPings]) go the same way at the same pace, one message each, and only to players you
 * trust who told you they trust you too: trusting someone sends them a note saying so, untrusting
 * one taking it back ([trustNote]), so a ping never goes to anyone who has not trusted you.
 *
 * Receiving ([ShareInbox]): only private messages count, from the player the share names. Valid
 * parts are hidden from chat; a button adds the waypoints to yours.
 */
object ChatShare {

    /** Server ticks between messages: a quarter more than the 20 a vanilla server's spam limit needs. */
    private const val TICKS_PER_MESSAGE = 25
    /** Client ticks after which a message goes anyway, if the world's clock is stopped (`/tick freeze`). */
    private const val CLOCK_STOPPED = 100

    private val MUTED = Regex("(you are|you're|you have been) (now )?muted([^a-z]|$)", RegexOption.IGNORE_CASE)
    /**
     * How soon after a private message the server's "unknown command" is taken as its answer, and
     * how long after the last message the server's lines are still watched for one ([watch]).
     */
    private const val WHISPER_ANSWER_TICKS = 40

    private val NO_MSG = Regex("unknown (or incomplete )?command", RegexOption.IGNORE_CASE)
    private const val KEEP_RECEIVED = 5
    /** Most waypoints sent as Xaero's lines, a chat line each. */
    private const val MAX_PLAIN = 25

    // ---- sending ----

    private class Outgoing(
        /** Who it goes to, by private message. */
        val to: String,
        /** The packed waypoints, as the private messages that carry them. */
        val messages: List<String>,
        val waypoints: Int,
        /** The same as Xaero's waypoint lines ([ChatCoords.xaeroLine]), sent instead to someone without this mod. */
        val plain: List<String>?,
    ) {
        /** Messages sent so far. */
        var next = 0
        /** When [to] was asked whether they have the mod; 0 before. */
        var askedAt = 0L
    }

    private var outgoing: Outgoing? = null

    /** Pings waiting for their turn: who to, and the message. */
    private val pings = ArrayDeque<Pair<String, String>>()

    /** A trust note waiting for its turn ([trustNote]): who to, the message, and what to do once it is sent. */
    private class Note(val to: String, val body: String, val sent: () -> Unit)

    private val notes = ArrayDeque<Note>()

    /** Xaero's waypoint lines waiting for their turn: who to (null for everyone, in chat), and the line. */
    private val plain = ArrayDeque<Pair<String?, String>>()
    private var plainSent = 0

    private var ticks = 0
    private var lastSent = -CLOCK_STOPPED

    /** When the last private message went out, to tell its "unknown command" answer ([watch]). */
    private var lastWhisper = -CLOCK_STOPPED
    /** When the player last typed a command of their own for the server, whose "unknown command" is theirs, not ours ([watch]). */
    private var lastOwnCommand = -WHISPER_ANSWER_TICKS * 2
    /** Whether the last message out was a share's (not a ping's or note's), to word what [watch] says. */
    private var lastWasShare = false
    /** Set once [blocked] has spoken, so a second matching line before the next message says nothing. */
    private var watchEnded = false
    /** True while this sends a command itself, so [lastOwnCommand] only counts the player's. */
    private var sendingCommand = false
    /** The world's clock at the last message, which follows the server's ticks. */
    private var lastSentTime = Long.MIN_VALUE / 2

    val sending: Boolean get() = outgoing != null || plain.isNotEmpty()

    /** The names of everyone else on the server, to share with. */
    fun others(): List<String> {
        val me = myName()
        return Minecraft.getInstance().connection?.onlinePlayers.orEmpty().map { it.profile.name() }.filter { it != me }.sortedBy { it.lowercase() }
    }

    /** Your name, or null when not in a world. Client thread. */
    fun myName(): String? = Minecraft.getInstance().player?.gameProfile?.name()

    /** Who a share, note or terrain file is from: you ([myName]). Client thread. */
    fun me(): String = myName() ?: "?"

    /**
     * Shares [waypoints] of [dimensionId] with player [to]: packed small if they have this mod, else
     * as Xaero's waypoint lines (at most [MAX_PLAIN]), which Xaero's Minimap and JourneyMap read.
     */
    fun shareWaypoints(to: String, dimensionId: String, waypoints: List<ShareFormat.SharedWaypoint>): String {
        if (sending) return busy()
        val name = others().firstOrNull { it.equals(to, ignoreCase = true) } ?: return Ui.text("skysmapexposer.common.not_on_server", to)
        if (waypoints.isEmpty()) return Ui.text("skysmapexposer.chat.no_waypoints_picked")
        if (waypoints.size > ShareFormat.MAX_WAYPOINTS) return Ui.text("skysmapexposer.chat.that_waypoints_pick_at", waypoints.size, ShareFormat.MAX_WAYPOINTS)
        val area = ShareFormat.Area(
            Math.floorDiv(waypoints.minOf { it.x }, 16), Math.floorDiv(waypoints.minOf { it.z }, 16),
            Math.floorDiv(waypoints.maxOf { it.x }, 16), Math.floorDiv(waypoints.maxOf { it.z }, 16),
        )
        val header = ShareFormat.Header(me(), dimensionId, ThreadLocalRandom.current().nextInt(1 shl 30), 0, 1, area.takeIf {
            it.width <= ShareFormat.MAX_SIDE && it.height <= ShareFormat.MAX_SIDE
        } ?: ShareFormat.Area(area.left, area.top, area.left, area.top))
        val bytes = ShareFormat.packWaypoints(header, waypoints)
        val messages = ShareInbox.messages(name, bytes, ThreadLocalRandom.current().nextInt(1 shl (2 * ChatChars.BITS)))
        if (messages.isEmpty()) return Ui.text("skysmapexposer.chat.batch_would_take_more", MAX_MESSAGES)
        val lines = waypoints.takeIf { it.size <= MAX_PLAIN }?.map { ChatCoords.xaeroLine(dimensionId, it) }
        outgoing = Outgoing(name, messages, waypoints.size, lines)
        Log.info("Sharing {} waypoints with {}: {} bytes, {} messages", waypoints.size, name, bytes.size, messages.size)
        return Ui.text("skysmapexposer.chat.sharing_with", shown(), name)
    }

    /**
     * Shares [waypoints] of [dimensionId] with everyone, in chat, as Xaero's waypoint lines: anyone
     * with Xaero's Minimap or JourneyMap can add them, this mod or not.
     */
    fun shareWaypointsWithEveryone(dimensionId: String, waypoints: List<ShareFormat.SharedWaypoint>): String {
        if (sending) return busy()
        if (waypoints.isEmpty()) return Ui.text("skysmapexposer.chat.no_waypoints_picked")
        if (waypoints.size > MAX_PLAIN) return Ui.text("skysmapexposer.chat.that_waypoints_in_chat", waypoints.size, MAX_PLAIN)
        waypoints.mapTo(plain) { null to ChatCoords.xaeroLine(dimensionId, it) }
        plainSent = 0
        return Ui.plural("skysmapexposer.chat.sharing_in_chat", waypoints.size)
    }

    private fun busy() = Ui.text("skysmapexposer.chat.already_sharing_with_someone")

    /** "waypoints", in the player's language, for the lines about a share. */
    private fun shown() = Ui.text("skysmapexposer.chat.share_waypoints")

    /**
     * Tells [to] by private message that you now trust them for pings, or no longer do, then calls
     * [sent]. Not called if the note never goes: you left first, or they did. The same note to
     * the same player while one is already waiting is not queued twice.
     */
    fun trustNote(to: String, trusts: Boolean, sent: () -> Unit = {}) {
        val body = ShareInbox.trustBody(me(), trusts)
        if (notes.none { it.to == to && it.body == body }) notes.addLast(Note(to, body, sent))
    }

    /** Queues ping [body] for each of [to]; false if the last ping is still going out. */
    fun ping(to: List<String>, body: String): Boolean {
        if (pings.isNotEmpty()) return false
        to.mapTo(pings) { it to body }
        return true
    }

    /**
     * Watches the server's lines while anything is going out (a share, Xaero's lines, pings, trust
     * notes) and for [WHISPER_ANSWER_TICKS] after the last message, because the answer to the last
     * (or only) one comes after it has left its queue: muted, or no `/msg` here, and everything
     * queued is dropped, said once. An unknown command is taken for "no /msg" when the line names
     * it or comes just after a private message, as servers' wording seldom says which command was
     * unknown; but not when the player typed a command of their own just before, as it is then
     * likely the answer to their typo.
     */
    private fun watch(text: String) {
        val queued = outgoing != null || pings.isNotEmpty() || notes.isNotEmpty() || plain.isNotEmpty()
        if (!queued && (watchEnded || ticks - lastSent > WHISPER_ANSWER_TICKS)) return
        if (MARKER in text || Ui.saying) return
        val theirTypo = ticks - lastOwnCommand <= WHISPER_ANSWER_TICKS
        val sharing = sending || lastWasShare
        when {
            MUTED.containsMatchIn(text) -> blocked(
                if (sharing) Ui.text("skysmapexposer.chat.sharing_stopped_server_muted", text)
                else Ui.text("skysmapexposer.chat.pings_stopped_server_muted", text)
            )
            NO_MSG.containsMatchIn(text) && !theirTypo && ("msg" in text.lowercase() || ticks - lastWhisper <= WHISPER_ANSWER_TICKS) -> blocked(
                if (sharing) Ui.text("skysmapexposer.chat.sharing_stopped_server_has")
                else Ui.text("skysmapexposer.chat.pings_stopped_server_has")
            )
        }
    }

    /**
     * Nothing can be sent here (muted, no `/msg`): everything queued is dropped, and [message] said,
     * once: the watch ends with it, or a second "you are muted" (the player chatting, or a plugin that
     * says it twice) would say it again.
     */
    private fun blocked(message: String) {
        watchEnded = true
        pings.clear()
        notes.clear()
        plain.clear()
        stop(message)
    }

    /** Sends [command] as this mod's own, not counted as one the player typed ([lastOwnCommand]). */
    private fun command(connection: ClientPacketListener, command: String) {
        sendingCommand = true
        try {
            connection.sendCommand(command)
        } finally {
            sendingCommand = false
        }
    }

    fun cancel(): Boolean {
        if (plain.isNotEmpty()) {
            plain.clear()
            return true
        }
        val out = outgoing ?: return false
        outgoing = null
        Log.info("Sharing with {} cancelled after {} messages", out.to, out.next)
        return true
    }

    /** Leaving the server: nothing more can be sent, and what was half received is useless. */
    fun forget() {
        outgoing = null
        pings.clear()
        notes.clear()
        plain.clear()
        inbox.forget()
        receivedWaypoints.clear()
    }

    fun tick() {
        ticks++
        tickPings()
        tickPlain()
        outgoing?.let { tickOutgoing(it) }
        inbox.tick()
    }

    /** The share going out ends, with [message]; pings and notes waiting for others still go. */
    private fun stop(message: String) {
        outgoing = null
        Ui.tell(message)
        Log.info("Sharing: {}", message)
    }

    /** Whether it is long enough since the last message, of a share or a ping, for another. */
    private fun mayTalk(): Boolean {
        val since = ticks - lastSent
        val time = Minecraft.getInstance().level?.gameTime ?: 0L
        return since >= TICKS_PER_MESSAGE && (time - lastSentTime >= TICKS_PER_MESSAGE || since >= CLOCK_STOPPED)
    }

    /** A message just went out: the next waits its turn ([mayTalk]). */
    private fun talked() {
        lastSent = ticks
        watchEnded = false
        lastSentTime = Minecraft.getInstance().level?.gameTime ?: 0L
    }

    /** Sends [body] to [to] by private message, remembering it so its echo is hidden. */
    private fun whisper(to: String, body: String, connection: ClientPacketListener) {
        inbox.sent(body)
        command(connection, "msg $to $body")
        lastWhisper = ticks
        talked()
    }

    /** The next of Xaero's waypoint lines, in chat or by private message; once all are out, says so. */
    private fun tickPlain() {
        if (plain.isEmpty() || !mayTalk()) return
        val connection = Minecraft.getInstance().player?.connection ?: return
        val (to, line) = plain.removeFirst()
        if (to == null) connection.sendChat(line)
        else if (others().any { it == to }) command(connection, "msg $to $line").also { lastWhisper = ticks }
        else return stop(Ui.text("skysmapexposer.chat.sharing_stopped_left_server", to)).also { plain.clear() }
        talked()
        lastWasShare = true
        plainSent++
        if (plain.isEmpty()) Ui.tell(if (to != null) Ui.plural("skysmapexposer.chat.shared_with", plainSent, to) else Ui.plural("skysmapexposer.chat.shared_in_chat", plainSent))
    }

    /** The next trust note, else the next ping; each only to someone still online. */
    private fun tickPings() {
        if (notes.isEmpty() && pings.isEmpty() || !mayTalk()) return
        val connection = Minecraft.getInstance().player?.connection ?: return
        val note = notes.removeFirstOrNull()
        val (to, body) = note?.let { it.to to it.body } ?: pings.removeFirst()
        if (others().none { it == to }) return
        whisper(to, body, connection)
        lastWasShare = false
        note?.sent?.invoke()
    }

    private fun tickOutgoing(out: Outgoing) {
        val connection = Minecraft.getInstance().player?.connection ?: return
        val mayTalk = mayTalk()
        if (others().none { it == out.to }) return stop(Ui.text("skysmapexposer.chat.sharing_stopped_left_server", out.to))

        // First: does the other end have this mod? Asked once, before anything is read.
        if (!inbox.hasMod(out.to)) {
            val now = System.currentTimeMillis()
            if (out.askedAt == 0L && mayTalk) {
                // The one line someone without the mod may see, so it says what it is.
                val body = "$MARKER$ASK${me()}: would like to share map waypoints with you using the mod " +
                    "Sky's Map Exposer. You can ignore this."
                whisper(out.to, body, connection)
                lastWasShare = true
                out.askedAt = now
                Ui.say(Ui.text("skysmapexposer.chat.checking_that_has_skys", out.to))
            } else if (out.askedAt != 0L && now - out.askedAt > ANSWER_WAIT) {
                val lines = out.plain
                if (lines == null) return stop(Ui.text("skysmapexposer.chat.did_not_answer_so", out.to))
                // Without this mod, as Xaero's own waypoint lines, which their map reads.
                outgoing = null
                lines.mapTo(plain) { out.to to it }
                plainSent = 0
                Ui.tell(Ui.text("skysmapexposer.chat.has_no_skys_map", out.to))
            }
            return
        }

        if (!mayTalk) return
        val messages = out.messages
        whisper(out.to, messages[out.next++], connection)
        lastWasShare = true
        if (out.next < messages.size) return Ui.progress(Ui.text("skysmapexposer.chat.sharing_with_message", shown(), out.to, out.next, messages.size))
        stop(Ui.plural("skysmapexposer.chat.shared_with", out.waypoints, out.to) + Ui.plural("skysmapexposer.chat.in_messages", out.next))
    }

    // ---- receiving ----

    private class ReceivedWaypoints(val from: String, val dimensionId: String, val waypoints: List<ShareFormat.SharedWaypoint>)

    private val receivedWaypoints = LinkedHashMap<Int, ReceivedWaypoints>()

    private val unpacking = Executors.newSingleThreadExecutor(daemonThreads("SkysMapExposer chat share"))

    private val inbox = ShareInbox(
        me = ::myName,
        online = { name -> others().firstOrNull { it.equals(name, ignoreCase = true) } },
        command = { text -> Minecraft.getInstance().player?.connection?.let { command(it, text) } },
        arrived = ::waypointsArrived,
        failed = { e ->
            Log.error("Could not read a batch shared in chat", e)
            Ui.tell(Component.translatable("skysmapexposer.chat.part_unreadable"))
        },
        decode = unpacking,
        onClient = { Minecraft.getInstance().execute(it) },
        pinged = PlayerPings::received,
        trustNote = PlayerPings::trustNote,
    )

    fun register() {
        // A command the player typed themselves: an "unknown command" soon after is theirs ([watch]).
        // Fabric fires this for client commands too, such as `/mapexposer share`, which never reach the server.
        ClientSendMessageEvents.COMMAND.register { command -> if (!sendingCommand && !isClientCommand(command)) lastOwnCommand = ticks }
        // Vanilla private messages arrive as player chat, whose sender the game knows.
        ClientReceiveMessageEvents.ALLOW_CHAT.register { _, signed, sender, params, _ ->
            val kind = if (params.chatType().`is`(ChatType.MSG_COMMAND_INCOMING)) ShareInbox.Kind.PRIVATE else ShareInbox.Kind.OTHER
            !guarded { inbox.chat(kind, sender?.name(), signed?.signedContent()) }
        }
        // A chat plugin's /msg, or a server without signed chat, arrives as a system message.
        ClientReceiveMessageEvents.ALLOW_GAME.register { message, overlay ->
            if (overlay) return@register true
            val text = message.string
            if (!guarded { inbox.system(whisperText(message) ?: text) }) {
                watch(text)
                true
            } else false
        }
    }

    private inline fun guarded(take: () -> Boolean): Boolean = try {
        take()
    } catch (e: Throwable) {
        Log.error("Could not read something shared in chat", e)
        false
    }

    /** Vanilla's incoming whisper sent as a system message, in English whatever the game's language. */
    private fun whisperText(message: Component): String? {
        val contents = message.contents as? TranslatableContents ?: return null
        if (contents.key != "commands.message.display.incoming") return null
        val args = contents.args
        if (args.size != 2) return null
        fun text(arg: Any?) = (arg as? Component)?.string ?: arg?.toString() ?: ""
        return "${text(args[0])} whispers to you: ${text(args[1])}"
    }

    private fun keepReceived(id: Int, from: String, dimensionId: String, waypoints: List<ShareFormat.SharedWaypoint>) {
        receivedWaypoints.remove(id)
        receivedWaypoints[id] = ReceivedWaypoints(from, dimensionId, waypoints)
        receivedWaypoints.trimTo(KEEP_RECEIVED, emptyList())
    }

    /** Keeps [waypoints] for [addWaypoints], as a share is kept. Returns the id its button asks for. */
    fun offerWaypoints(from: String, dimensionId: String, waypoints: List<ShareFormat.SharedWaypoint>): Int {
        val id = ThreadLocalRandom.current().nextInt(1 shl 30)
        keepReceived(id, from, dimensionId, waypoints)
        return id
    }

    private fun waypointsArrived(received: ShareInbox.Received) {
        val waypoints = received.waypoints
        keepReceived(received.shareId, received.from, received.dimensionId, waypoints)
        Log.info(
            "Received {} waypoints of the {} from {} ({}), share {}", waypoints.size, received.dimensionId, received.from,
            if (received.verified) "verified" else "unverified", received.shareId,
        )
        val name = Ui.dimensionName(received.dimensionId) ?: received.dimensionId
        val list = waypoints.take(15).joinToString("\n") { "${it.name}  ${it.x}, ${if (it.yIncluded) "${it.y}, " else ""}${it.z}" } +
            if (waypoints.size > 15) Ui.text("skysmapexposer.chat.more", waypoints.size - 15) else ""
        val unverified = if (received.verified) "" else Ui.text("skysmapexposer.chat.unverified")
        val line = Component.literal(Ui.plural("skysmapexposer.chat.is_sharing", waypoints.size, received.from, unverified, name))
            .append(ChatButton.of(Ui.text("skysmapexposer.chat.add_waypoints"), "/mapexposer shared ${received.shareId} waypoints", list))
        // One waypoint gets Temp waypoint too; Go to shows the first, the rest listed on the Add button's tip.
        waypoints.singleOrNull()?.let { line.append(" ").append(ChatCoords.temporaryButton(it.name, it.x, if (it.yIncluded) it.y else null, it.z, received.dimensionId)) }
        waypoints.firstOrNull()?.let { line.append(" ").append(ChatCoords.goToButton(it.name, it.x, it.y, it.z, received.dimensionId)) }
        Ui.tell(line)
    }

    /** Adds shared waypoints [id] to yours. Returns what to tell the player. */
    fun addWaypoints(id: Int): String {
        val shared = receivedWaypoints[id] ?: return Ui.text("skysmapexposer.chat.those_shared_waypoints_are")
        return MapMods.adapter?.addWaypoints(shared.dimensionId, shared.from, shared.waypoints)?.said ?: Ui.text("skysmapexposer.chat.adding_waypoints_needs_map")
    }
}

/**
 * Whether [command] (as typed, without its slash) is one of this client's own commands, this mod's
 * or another's ([dispatcher], Fabric's client commands): those never reach the server, so they get
 * no "unknown command" from it. `mapexposer` counts even before the client commands are built.
 */
internal fun isClientCommand(command: String, dispatcher: CommandDispatcher<*>? = ClientCommands.getActiveDispatcher()): Boolean {
    val first = command.trim().substringBefore(' ')
    return first.equals("mapexposer", ignoreCase = true) || dispatcher?.root?.getChild(first) != null
}
