package com.skystormer.skysmapexposer

import net.fabricmc.loader.api.SemanticVersion
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class UpdateCheckerTest {

    @Test
    fun `GitHub tags use semantic version order`() {
        val installed = SemanticVersion.parse("1.10.3+26.3")
        assertEquals("1.10.10", UpdateChecker.newerVersion(installed, """{"tag_name":"v1.10.10"}"""))
        assertEquals("1.11.0", UpdateChecker.newerVersion(installed, """{"tag_name":"1.11.0"}"""))
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":"v1.9.9"}"""))
    }

    @Test
    fun `Minecraft build suffixes do not make a release newer`() {
        val installed = SemanticVersion.parse("1.10.3+26.2")
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":"v1.10.3"}"""))
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":"v1.10.3+26.3"}"""))
    }

    @Test
    fun `unusable release responses are ignored`() {
        val installed = SemanticVersion.parse("1.10.3")
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":"nightly"}"""))
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":null}"""))
        assertNull(UpdateChecker.newerVersion(installed, """{"tag_name":42}"""))
        assertNull(UpdateChecker.newerVersion(installed, "{broken"))
    }
}
