package com.skystormer.skysmapexposer

import com.skystormer.skysmapexposer.overlay.ClearRules
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.readText

/** The README's Commands table names every word of every `/mapexposer` command, so it cannot fall behind. */
class CommandsDocTest {

    private val root: Path = generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
        .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }

    /** Words only buttons and the mod itself use: confirmations, clickable chat positions, debugging. */
    private val notForTyping = setOf("mapexposer", "confirm", "chatpos", "temp", "debug", "regions", "link", "find", "question", "offer")

    @Test
    fun `every command word is in the README's Commands table`() {
        val literal = Regex("""ClientCommands\.literal\("([a-z]+)"\)""")
        val words = HashSet<String>()
        Files.walk(root.resolve("src/main/kotlin")).use { files ->
            for (file in files.filter { it.extension == "kt" }.toList()) literal.findAll(file.readText()).forEach { words.add(it.groupValues[1]) }
        }
        // The clear commands are made from their kinds, not written out.
        ClearRules.Kind.entries.forEach { words.add(it.word) }
        assertTrue(words.size > 30, "found the commands (${words.size})")

        val readme = root.resolve("README.md").readText()
        val table = readme.substringAfter("## Commands").substringBefore("\n## ")
        val missing = (words - notForTyping).filter { !Regex("""\b$it\b""").containsMatchIn(table) }.sorted()
        assertTrue(missing.isEmpty(), "commands missing from the README's Commands table: $missing")
    }
}
