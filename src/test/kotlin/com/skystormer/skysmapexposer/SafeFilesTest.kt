package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** Files written and copied whole, with nothing left beside them ([SafeFiles]). */
class SafeFilesTest {

    @Test
    fun `a copy replaces the old file whole and leaves no temporary file`(@TempDir dir: Path) {
        val from = dir.resolve("a.zip")
        val to = dir.resolve("copies/a.zip.before")
        Files.write(from, byteArrayOf(1, 2, 3))
        SafeFiles.copyWhole(from, to) { java.io.IOException("cut short") }
        Files.write(from, byteArrayOf(4, 5))
        SafeFiles.copyWhole(from, to) { java.io.IOException("cut short") }
        assertArrayEquals(byteArrayOf(4, 5), Files.readAllBytes(to))
        Files.list(to.parent).use { assertEquals(listOf("a.zip.before"), it.map { f -> f.fileName.toString() }.toList()) }
    }

    @Test
    fun `a failed copy leaves no temporary file`(@TempDir dir: Path) {
        val to = dir.resolve("b.zip")
        runCatching { SafeFiles.copyWhole(dir.resolve("missing.zip"), to) { java.io.IOException("cut short") } }
        Files.list(dir).use { assertEquals(0L, it.count()) }
    }
}
