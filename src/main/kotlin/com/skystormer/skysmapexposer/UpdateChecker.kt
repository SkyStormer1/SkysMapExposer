package com.skystormer.skysmapexposer

import com.google.gson.JsonArray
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
import java.net.URISyntaxException
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Checks once per game launch and keeps the result until the player can see it in chat. Asks for
 * GitHub's newest releases, not just the latest, as each Minecraft version's jar may be in a
 * release of its own: the update is the newest release with a jar for this one.
 */
internal object UpdateChecker {

    private const val REPOSITORY = "SkyStormer1/SkysMapExposer"
    private const val RELEASES = "https://github.com/$REPOSITORY/releases"
    private val timeout = Duration.ofSeconds(5)
    private var check: CompletableFuture<Update?>? = null

    /** A newer release for this jar: its [version], and its [tag] on GitHub. */
    internal class Update(val version: String, val tag: String)

    fun start() {
        if (!Config.updateCheck) return
        val installed = FabricLoader.getInstance().getModContainer("skysmapexposer").orElse(null)
            ?.metadata?.version as? SemanticVersion ?: return
        val request = HttpRequest.newBuilder(URI.create("https://api.github.com/repos/$REPOSITORY/releases?per_page=10"))
            .header("Accept", "application/vnd.github+json")
            .header("User-Agent", "SkysMapExposer")
            .timeout(timeout)
            .build()
        val client = HttpClient.newBuilder().connectTimeout(timeout).build()
        val response = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
        check = response
            .thenApply { if (it.statusCode() == 200) newerRelease(installed, it.body()) else null }
            .orTimeout(timeout.seconds, TimeUnit.SECONDS)
            .exceptionally {
                response.cancel(true)
                null
            }
            // Asked once: its connection thread need not wait to be collected.
            .whenComplete { _, _ -> client.shutdown() }
    }

    fun notifyPlayer(player: LocalPlayer) {
        val completed = check ?: return
        if (!completed.isDone) return
        check = null
        // Switched off since the game started: nothing said.
        if (!Config.updateCheck) return
        val update = completed.getNow(null) ?: return
        val page = try {
            URI("https", "github.com", "/$REPOSITORY/releases/tag/${update.tag}", null)
        } catch (_: URISyntaxException) {
            URI.create(RELEASES)
        }
        val link = Component.translatable("skysmapexposer.chat.open_github_release").withStyle { style ->
            style.withColor(ChatFormatting.AQUA).withUnderlined(true).withClickEvent(ClickEvent.OpenUrl(page))
        }
        Ui.notice(Component.translatable("skysmapexposer.chat.update_available", update.version, link))
    }

    /** [newerRelease]'s version alone. */
    internal fun newerVersion(installed: SemanticVersion, releasesJson: String): String? = newerRelease(installed, releasesJson)?.version

    /**
     * The newest release in [releasesJson] (GitHub's list of releases, or one release) that is newer
     * than [installed], or null. Drafts and pre-releases are passed over, and so is a release that
     * lists its jars without one for this jar's Minecraft version (the `+26.3` of [installed]): a
     * version made only for another Minecraft is no update for this one.
     */
    internal fun newerRelease(installed: SemanticVersion, releasesJson: String): Update? {
        val releases = try {
            when (val parsed = JsonParser.parseString(releasesJson)) {
                is JsonArray -> parsed.mapNotNull { it as? JsonObject }
                is JsonObject -> listOf(parsed)
                else -> return null
            }
        } catch (_: JsonParseException) {
            return null
        }
        val minecraft = installed.buildKey.orElse(null)
        var newest: Pair<Version, String>? = null
        for (release in releases) {
            if (flag(release, "draft") || flag(release, "prerelease")) continue
            val tag = (release.get("tag_name") as? JsonPrimitive)?.takeIf { it.isString }?.asString ?: continue
            val version: Version = try {
                SemanticVersion.parse(tag.removePrefix("v"))
            } catch (_: VersionParsingException) {
                continue
            }
            if (version <= installed || newest != null && version <= newest.first) continue
            val jars = (release.get("assets") as? JsonArray)?.mapNotNull { asset ->
                ((asset as? JsonObject)?.get("name") as? JsonPrimitive)?.takeIf { it.isString }?.asString?.takeIf { it.endsWith(".jar") }
            }.orEmpty()
            if (minecraft != null && jars.isNotEmpty() && jars.none { it.endsWith("+$minecraft.jar") }) continue
            newest = version to tag
        }
        return newest?.let { (version, tag) -> Update(version.friendlyString, tag) }
    }

    private fun flag(release: JsonObject, name: String): Boolean =
        (release.get(name) as? JsonPrimitive)?.takeIf { it.isBoolean }?.asBoolean == true
}
