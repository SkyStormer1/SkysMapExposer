package com.skystormer.skysmapexposer

import com.google.gson.JsonParser
import org.junit.jupiter.api.Assertions.assertEquals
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
        val found = sources.flatMap { (file, text) -> shownLiterals(text).map { file to it } }
        assertTrue(found.isNotEmpty(), "found the calls")
        val english = found.filter { (_, literal) -> words(literal) }.map { (file, literal) -> "$file: \"$literal\"" }
        assertTrue(english.isEmpty(), "player-facing text not in en_us.json: $english")
    }

    @Test
    fun `the check finds English in each place it looks`() {
        val sample = """
            Component.literal("Plain words")
            Ui.say(name + " joined the game")
            Ui.reply(it, if (ok) "All done" else Ui.text("skysmapexposer.chat.x"))
            SafeTooltip.of(Ui.text("skysmapexposer.x.y", "stray words"))
            Component.literal("§7${'$'}x, ${'$'}{y.z}")
            Ui.reply(it, Ui.text("skysmapexposer.chat.z", "/mapexposer undo"))
            job.message = "Starting up"
            names.joinToString(" and ")
        """
        assertEquals(
            listOf("Plain words", " joined the game", "All done", "stray words", "Starting up", " and "),
            shownLiterals(sample).filter(::words),
        )
    }

    /** Calls whose every argument the player sees, whether it is a whole line or a piece added to one. */
    private val shownCalls = Regex("""(?:Component\.literal|Ui\.say|SafeTooltip\.of|Ui\.reply)\(""")

    private val bareName = Regex("[a-z][A-Za-z_]*")

    /** Fields a progress or refusal line is kept in until shown, and a list's separator, which the player reads too. */
    private val shownValues = Regex("""\b(?:message|note|error|status)\s*=\s*"((?:[^"\\]|\\.)*)"|joinToString\(\s*"((?:[^"\\]|\\.)*)"""")

    /**
     * Every literal in [code] the player would read: anywhere inside a [shownCalls] call, but keys,
     * commands and bare names (a command argument's, such as `"id"`), and [shownValues].
     */
    private fun shownLiterals(code: String): List<String> {
        val out = ArrayList<String>()
        for (call in shownCalls.findAll(code)) {
            val open = call.range.last
            out += literals(code.substring(open + 1, closing(code, open)))
                .filterNot { keyLiteral.matches("\"$it\"") || it.startsWith("/") || bareName.matches(it) }
        }
        shownValues.findAll(code).forEach { match -> out += match.groupValues.drop(1).filter { it.isNotEmpty() } }
        return out
    }

    /** The string literals in [code], templates each left as a space. */
    private fun literals(code: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < code.length) {
            if (code[i] != '"') {
                i++
                continue
            }
            val (text, end) = literalAt(code, i)
            out += text
            i = end
        }
        return out
    }

    /** The literal whose opening quote is at [start], templates left as a space and escapes left out, and the index after it. */
    private fun literalAt(code: String, start: Int): Pair<String, Int> {
        val quote = if (code.startsWith("\"\"\"", start)) "\"\"\"" else "\""
        val text = StringBuilder()
        var i = start + quote.length
        while (i < code.length && !code.startsWith(quote, i)) {
            when {
                quote.length == 1 && code[i] == '\\' -> i += 2
                code.startsWith("\${", i) -> {
                    i = afterBraces(code, i + 2)
                    text.append(' ')
                }
                code[i] == '$' && i + 1 < code.length && (code[i + 1].isLetter() || code[i + 1] == '_') -> {
                    i++
                    while (i < code.length && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                    text.append(' ')
                }
                else -> text.append(code[i++])
            }
        }
        return text.toString() to i + quote.length
    }

    /** The index after the `}` that closes a template opened just before [from], strings inside skipped. */
    private fun afterBraces(code: String, from: Int): Int {
        var depth = 1
        var i = from
        while (i < code.length && depth > 0) {
            when (code[i]) {
                '{' -> depth++
                '}' -> depth--
                '"' -> {
                    i = literalAt(code, i).second
                    continue
                }
            }
            i++
        }
        return i
    }

    /** The index of the `)` closing the `(` at [open], strings skipped. */
    private fun closing(code: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < code.length) {
            when (code[i]) {
                '(' -> depth++
                ')' -> if (--depth == 0) return i
                '"' -> {
                    i = literalAt(code, i).second
                    continue
                }
            }
            i++
        }
        return code.length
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

    /**
     * A key is what a translator sees beside the English, and renaming one later loses every
     * translation of it, so each says what its line is: not `_2` beside a near twin, and no colour
     * code's digit run into its name (`7nothing_kept`).
     */
    @Test
    fun `key names say what the line is`() {
        val clumsy = english.keys.map { it.removeSuffix(".one").removeSuffix(".other") }.distinct()
            .filter { Regex("""_\d+$""").containsMatchIn(it) || Regex("""\.\d[a-z]""").containsMatchIn(it) }
        assertTrue(clumsy.isEmpty(), "key names that do not say what the line is: $clumsy")
    }

    /**
     * A translation may word a line however it likes, so nothing decides what to do by comparing
     * with, or looking for a word in, a looked-up line: it keeps the fact it needs (a count, a flag).
     */
    @Test
    fun `nothing decides by reading a looked-up line back`() {
        val reads = Regex("""(?:==|!=)\s*Ui\.(?:text|plural)\(|\.(?:startsWith|endsWith|contains|equals)\(\s*Ui\.(?:text|plural)\(""")
        val found = sources.flatMap { (file, text) ->
            reads.findAll(text).map { "$file:${text.substring(0, it.range.first).count { c -> c == '\n' } + 1}" }
        }
        assertTrue(found.isEmpty(), "a looked-up line compared or searched: $found")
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
