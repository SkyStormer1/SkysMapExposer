package com.skystormer.skysmapexposer

import net.minecraft.client.Minecraft
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** Each dimension's season start ("cover map before"), for either map: your map from before it counts as old. */
object Seasons {

    private val TIME: DateTimeFormatter = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

    fun format(minute: Int): String =
        TIME.format(LocalDateTime.ofInstant(Instant.ofEpochMilli(minute * 60_000L), ZoneId.systemDefault()))

    /** [millis] as [format] writes it, to the minute. */
    fun formatAt(millis: Long): String = format(Clock.minutesOf(millis))

    /** Each dimension's season start on this server, as words. */
    fun list(): String {
        val server = Session.serverHere(MapExposerClient.addressOf(Minecraft.getInstance()))
            ?: return Ui.text("skysmapexposer.season.server_not_set_up")
        if (server.coverBefore.isEmpty()) return Ui.text("skysmapexposer.season.none_set")
        return Ui.text("skysmapexposer.season.starts", server.coverBefore.entries.joinToString(", ") { (dimension, millis) ->
            "${Ui.nameOf(dimension)} ${format(Clock.minutesOf(millis))}"
        })
    }

    /**
     * Sets the season start of [dimension] (the one the map shows) to [text] — `yyyy-MM-dd HH:mm`, a
     * date alone, or `now` — or takes it away when [text] is null; refused while the map is [busy]
     * being written. Returns what to tell the player.
     */
    fun set(text: String?, dimension: String?, busy: Boolean): String {
        if (busy) return Ui.text("skysmapexposer.season.wait_for_writes")
        val address = MapExposerClient.addressOf(Minecraft.getInstance())
        val server = Config.serverFor(address) ?: return Ui.text("skysmapexposer.season.server_not_set_up_add")
        dimension ?: return Ui.text("skysmapexposer.common.not_in_world")
        val name = Ui.nameOf(dimension)
        val millis = text?.let { parse(it) ?: return Ui.text("skysmapexposer.season.time_format") }
        val world = Worlds.current?.forBlueMap?.get(dimension)
        val set = if (world == null) server else server.worlds[world] ?: return Ui.text("skysmapexposer.season.world_not_set_up")
        val cover = LinkedHashMap(set.coverBefore)
        if (millis == null) cover.remove(dimension) else cover[dimension] = millis
        Config.servers = Config.servers.map { if (it === server) it.with(world, Config.Server(set.addresses, set.url, set.maps, set.off, cover)) else it }
        Config.save()
        Session.settingsChanged(address)
        return if (millis == null) Ui.text("skysmapexposer.season.none_for_dimension", name)
        else Ui.text("skysmapexposer.season.started", name, format(Clock.minutesOf(millis)))
    }

    /** [text] as a time, `yyyy-MM-dd HH:mm`, a date alone, or `now`; null if it is none of those (or blank). */
    fun parse(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.equals("now", ignoreCase = true)) return System.currentTimeMillis()
        val time = runCatching { LocalDateTime.parse(trimmed, TIME) }.getOrNull()
            ?: runCatching { LocalDate.parse(trimmed).atStartOfDay() }.getOrNull()
            ?: return null
        return time.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
