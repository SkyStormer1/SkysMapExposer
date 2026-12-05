package com.skystormer.skysmapexposer.gui

import com.skystormer.skysmapexposer.Config
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Paths
import kotlin.io.path.readText

/**
 * The settings screen names the settings it edits (`"pings"` rather than `Config::pings`, which
 * compiles to a class of its own each time), so a name it gets wrong would only show when the screen
 * opens. This checks every name it uses is a setting, of the type its entry edits.
 */
class SettingsScreenNamesTest {

    private val code: String by lazy {
        val root = generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }
        root.resolve("src/main/kotlin/com/skystormer/skysmapexposer/gui/SettingsScreen.kt").readText()
    }

    /** What each kind of entry edits: a switch a Boolean, a slider or a choice a whole number, a size a Float. */
    private val types = mapOf(
        "toggle" to Boolean::class.javaObjectType, "slider" to Int::class.javaObjectType,
        "choice" to Int::class.javaObjectType, "percent" to Float::class.javaObjectType,
    )

    @Test
    fun `every setting the screen names is one, of the type its entry edits`() {
        val edits = Config.edits()
        val entries = Regex("""\b(toggle|slider|percent|choice|selector)\(\s*"[^"]*",\s*"[^"]*",\s*"(\w+)"""")
            .findAll(code).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val direct = Regex("""edits(?:\.(?:get|default)<\w+>\(|\[)\s*"(\w+)"""").findAll(code).map { "edits" to it.groupValues[1] }.toList()
        assertTrue(entries.size >= 30, "found the screen's entries (${entries.size})")
        for ((kind, name) in entries + direct) {
            val default = runCatching { edits.default<Any>(name) }.getOrElse { throw AssertionError("$kind(\"$name\"): there is no such setting") }
            val type = types[kind] ?: continue
            assertTrue(type.isInstance(default), "$kind(\"$name\") edits a ${type.simpleName}, but the setting holds a ${default::class.simpleName}")
        }
    }
}
