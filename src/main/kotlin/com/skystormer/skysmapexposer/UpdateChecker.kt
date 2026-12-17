package com.skystormer.skysmapexposer

import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import net.fabricmc.loader.api.FabricLoader
import net.fabricmc.loader.api.SemanticVersion
import net.fabricmc.loader.api.Version
import net.fabricmc.loader.api.VersionParsingException
import net.minecraft.ChatFormatting
import net.minecraft.client.player.LocalPlayer
import net.minecraft.network.chat.ClickEvent
import net.minecraft.network.chat.Component
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/** Checks once per game launch and keeps the result until the player can see it in chat. */
internal object UpdateChecker {

    private const val REPOSITORY = "SkyStormer1/SkysMapExposer"
    private val releases = URI.create("https://github.com/$REPOSITORY/releases/latest")
    private val timeout = Duration.ofSeconds(5)
    private var check: CompletableFuture<String?>? = null

    fun start() {
        if (!Config.updateCheck) return
        val installed = FabricLoader.getInstance().getModContainer("skysmapexposer").orElse(null)
            ?.metadata?.version as? SemanticVersion ?: return
        val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/$REPOSITORY/releases/latest"))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "SkysMapExposer")
            .timeout(timeout)
            .build()
        val response = HttpClient.newBuilder().connectTimeout(timeout).build()
            .sendAsync(request, HttpResponse.BodyHandlers.ofString())
        check = response
            .thenApply { if (it.statusCode() == 200) newerVersion(installed, it.body()) else null }
            .orTimeout(timeout.seconds, TimeUnit.SECONDS)
            .exceptionally {
                response.cancel(true)
                null
            }
    }

    fun notifyPlayer(player: LocalPlayer) {
        val completed = check ?: return
        if (!completed.isDone) return
        check = null
        val version = completed.getNow(null) ?: return
        val link = Component.translatable("skysmapexposer.chat.open_github_release").withStyle { style ->
            style.withColor(ChatFormatting.AQUA).withUnderlined(true).withClickEvent(ClickEvent.OpenUrl(releases))
        }
        player.sendSystemMessage(Component.translatable("skysmapexposer.chat.update_available", version, link))
    }

    internal fun newerVersion(installed: SemanticVersion, releaseJson: String): String? {
        val release = try {
            JsonParser.parseString(releaseJson) as? JsonObject
        } catch (_: JsonParseException) {
            return null
        }
        val tag = release?.get("tag_name") as? JsonPrimitive ?: return null
        if (!tag.isString) return null
        val latest: Version = try {
            SemanticVersion.parse(tag.asString.removePrefix("v"))
        } catch (_: VersionParsingException) {
            return null
        }
        return latest.friendlyString.takeIf { latest > installed }
    }
}
