package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.name
import kotlin.io.path.readText

class JourneyMapLeaveTest {

    /** JourneyMap's `removeAll` with no kind named deletes the waypoints this mod saved for you too, from its file as well. */
    @Test
    fun `nothing asks JourneyMap to remove all that is this mod's, its waypoints with it`() {
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("README.md")) && Files.isDirectory(it.resolve("src/main/kotlin")) }
        val asks = Files.walk(root.resolve("src/main/kotlin")).use { files ->
            files.filter { it.name.endsWith(".kt") }.toList().flatMap { file ->
                Regex("""removeAll\((?:JourneyMapAdapter\.)?MOD_ID(.*?)\)|removeAllWaypoints""").findAll(file.readText()).map { file.name to it.groupValues[1] }
            }
        }
        assertEquals(listOf("JourneyMapPins.kt" to ", kind"), asks)
    }
}
