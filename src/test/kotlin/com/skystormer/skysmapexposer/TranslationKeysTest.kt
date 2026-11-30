package com.skystormer.skysmapexposer

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.readText

/**
 * Every player-facing line is looked up in `en_us.json` ([Ui.text], [Ui.plural], `Component.translatable`),
 * so it can be translated: no English written straight into a chat line, tooltip or reply, no key the
 * code asks for that the file lacks, and no key in the file that nothing asks for.
 */
class TranslationKeysTest {

    private val root: Path = generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }

    private val sources: Map<String, String> by lazy {
        Files.walk(root.resolve("src/main/kotlin")).use { files ->
            files.filter { it.extension == "kt" }.toList().associate { root.relativize(it).toString().replace('\\', '/') to it.readText() }
        }
    }

    private val english: Map<String, String> by lazy {
        val file = root.resolve("src/main/resources/assets/skysmapexposer/lang/en_us.json")
        JsonParser.parseString(file.readText()).asJsonObject.entrySet().associate { it.key to it.value.asString }
    }

    /** Keys: `skysmapexposer.<area>.<name>` and the key binding's; `skysmapexposer.json` and the like are file names. */
    private val keyLiteral = Regex(""""(key\.skysmapexposer\.[a-z_]+|skysmapexposer\.[a-z]+\.[a-z0-9_.]+)"""")

    private val used: Set<String> by lazy { sources.values.flatMap { text -> keyLiteral.findAll(text).map { it.groupValues[1] } }.toSet() }

    @Test
    fun `no English written straight into a chat line, tooltip or reply`() {
        val calls = listOf(
            Regex("""(?:Component\.literal|Ui\.say|SafeTooltip\.of)\(\s*"((?:[^"\\]|\\.)*)""""),
            Regex("""Ui\.reply\([^,()]+,\s*"((?:[^"\\]|\\.)*)""""),
        )
        val found = sources.flatMap { (file, text) ->
            calls.flatMap { call -> call.findAll(text).map { file to it.groupValues[1] } }
        }
        assertTrue(found.isNotEmpty(), "found the calls")
        val english = found.filter { (_, literal) -> words(literal) }.map { (file, literal) -> "$file: \"$literal\"" }
        assertTrue(english.isEmpty(), "player-facing text not in en_us.json: $english")
    }

    /**
     * True if [literal] has words in it once templates (`$x`, `${...}`), colour codes (`§7`) and escapes are
     * taken out. What is allowed is what is left: format codes, punctuation, coordinates and numbers.
     */
    private fun words(literal: String): Boolean =
        literal.replace(Regex("""\$\{[^}]*}"""), "").replace(Regex("""\$[A-Za-z_]\w*"""), "")
            .replace(Regex("§."), "").replace(Regex("""\\."""), "")
            .contains(Regex("[A-Za-z]{2,}"))

    @Test
    fun `every key the code asks for is in en_us json`() {
        assertTrue(used.size > 500, "found the keys (${used.size})")
        val missing = used.filter { it !in english && ("$it.one" !in english || "$it.other" !in english) }.sorted()
        assertTrue(missing.isEmpty(), "keys missing from en_us.json: $missing")
    }

    @Test
    fun `every key in en_us json is asked for`() {
        // The key binding's category is named by the game from the category's id, not written out.
        val unused = english.keys.filter { key ->
            !key.startsWith("key.category.") && key !in used && !(Regex("""\.(one|other)$""").containsMatchIn(key) && key.substringBeforeLast('.') in used)
        }.sorted()
        assertTrue(unused.isEmpty(), "keys in en_us.json that no code uses: $unused")
    }

    @Test
    fun `a plural has both forms, and every line reads as a format`() {
        val bases = english.keys.filter { it.endsWith(".one") || it.endsWith(".other") }.map { it.substringBeforeLast('.') }.toSet()
        val half = bases.filter { "$it.one" !in english || "$it.other" !in english }
        assertTrue(half.isEmpty(), "plurals missing a form: $half")
        val broken = english.filter { (_, text) ->
            try {
                String.format(text, *Array<Any?>(8) { 1 })
                false
            } catch (_: java.util.IllegalFormatException) {
                true
            }
        }.keys
        assertTrue(broken.isEmpty(), "lines that do not read as a format (a lone %?): $broken")
    }
}
