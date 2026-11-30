package com.skystormer.skysmapexposer

import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * Every hook that may not apply (`require = 0`) must be checked at start, so a map update that moves
 * it is said in the log and in `/mapexposer` rather than going silently. A handler counts as checked
 * when a hook name in an [OptionalHook] table or an `injected(…)` check is part of its name. The
 * required config (`skysmapexposer.mixins.json`, the package `mixin` itself) stops the game instead.
 */
class OptionalHookTest {

    private val root: Path = generateSequence(Paths.get("").toAbsolutePath()) { it.parent }
        .first { Files.isDirectory(it.resolve("src/main/java")) }

    private val injector = Regex("""@(Inject|Redirect|Wrap\w*|Modify\w*)\b""")
    private val method = Regex("""^\s*(?:private|public|protected)\s+(?:static\s+)?[\w<>\[\],.?\s]+?\s+([\w$]+)\s*\(""")

    /** Handler names of optional hooks, with their file. */
    private fun optionalHandlers(): List<Pair<String, String>> {
        val mixins = root.resolve("src/main/java/com/skystormer/skysmapexposer/mixin")
        val found = ArrayList<Pair<String, String>>()
        Files.walk(mixins).use { files ->
            for (file in files.filter { it.extension == "java" }.toList()) {
                // The package `mixin` itself is the required config.
                if (file.parent == mixins) continue
                val lines = file.readText().lines()
                var pending = false
                var required = false
                for (line in lines) {
                    if (injector.containsMatchIn(line)) { pending = true; required = false }
                    if (pending && line.contains("require = 1")) required = true
                    val name = method.find(line)?.groupValues?.get(1) ?: continue
                    if (pending && !required) found.add(name to file.name)
                    pending = false
                }
            }
        }
        return found
    }

    /** Hook names the mod checks at start: string literals on lines naming an [OptionalHook] or an `injected(` check. */
    private fun checkedNames(): Set<String> {
        val literal = Regex(""""((?:[^"\\]|\\.)*)"""")
        val names = HashSet<String>()
        Files.walk(root.resolve("src/main/kotlin")).use { files ->
            for (file in files.filter { it.extension == "kt" }.toList()) {
                for (line in file.readText().lines()) {
                    if (!line.contains("OptionalHook(") && !line.contains("injected(") && !line.contains("name.contains(")) continue
                    literal.findAll(line).forEach { names.add(it.groupValues[1].replace("\\$", "$")) }
                }
            }
        }
        return names.filter { !it.contains('.') && !it.contains(' ') && it.length >= 4 }.toSet()
    }

    @Test
    fun `every optional hook is checked at start`() {
        val handlers = optionalHandlers()
        assertTrue(handlers.size > 30, "found the hooks (${handlers.size})")
        val names = checkedNames()
        val unchecked = handlers.filter { (handler, _) -> names.none { handler.contains(it) } }
        assertTrue(unchecked.isEmpty(), "hooks not checked at start, so they would fail silently: $unchecked")
    }
}
