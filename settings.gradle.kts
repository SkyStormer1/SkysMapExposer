pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        maven("https://maven.kikugie.dev/releases") { name = "KikuGie Releases" }
        maven("https://maven.kikugie.dev/snapshots") { name = "KikuGie Snapshots" }
        mavenCentral()
        gradlePluginPortal()
    }

    plugins {
        id("net.fabricmc.fabric-loom") version providers.gradleProperty("loom_version")
        id("net.fabricmc.fabric-loom-remap") version providers.gradleProperty("loom_version")
        id("dev.kikugie.loom-back-compat") version providers.gradleProperty("loom_back_compat_version")
        id("org.jlleitschuh.gradle.ktlint") version providers.gradleProperty("ktlint_version")
        id("org.jetbrains.kotlin.jvm") version providers.gradleProperty("kotlin_version")
    }
}

plugins {
    id("dev.kikugie.stonecutter") version "0.9.6"
    // Its version is set once, in pluginManagement above.
    id("dev.kikugie.loom-back-compat")
}

extra["loomx.loom_version"] = providers.gradleProperty("loom_version").get()
extra["loomx.loom_remap_plugin"] = "net.fabricmc.fabric-loom-remap"
extra["loomx.loom_unobf_plugin"] = "net.fabricmc.fabric-loom"

loomx {
    // Minecraft 26.x ships unobfuscated, and this mod targets nothing older.
    unobfuscated { true }
}

// One source tree, a jar for each Minecraft version. The source as committed is for 26.3; the lines
// that differ for another version are marked with //? comments.
stonecutter {
    create(rootProject) {
        versions("26.2", "26.3", "26.4")
        vcsVersion = "26.3"
    }
}

rootProject.name = "SkysMapExposer"
