package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Ui
import com.skystormer.skysmapexposer.serverdata.Sources
import com.skystormer.skysmapexposer.serverdata.Sources.From

/** What the settings say about where everything comes from right now, and why it is not the server where it isn't. */
internal object SourceLines {
    fun text(now: Sources.Now): String {
        if (!now.onServer) return Ui.text("skysmapexposer.serverdata.no_server")
        val lines = mutableListOf(
            Ui.text("skysmapexposer.source.terrain", from(now.terrain)),
            Ui.text("skysmapexposer.source.map", from(now.map)),
            Ui.text("skysmapexposer.source.biomes", from(now.biomes)),
            Ui.text("skysmapexposer.source.players", from(now.players)),
        )
        val why = now.whyNotServer
        val whyMap = now.whyNotMap
        if (why != null) {
            lines += Ui.text("skysmapexposer.source.why", Ui.text(why))
        } else {
            if (whyMap != null) lines += Ui.text("skysmapexposer.source.why_map", Ui.text(whyMap))
            if (now.noPlayers && now.players == From.BLUEMAP) lines += Ui.text("skysmapexposer.source.why_players")
        }
        return lines.joinToString("\n")
    }

    private fun from(source: From): String = Ui.text(source.key)
}
