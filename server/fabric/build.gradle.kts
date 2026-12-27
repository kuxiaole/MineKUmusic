import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar

plugins {
    id("net.fabricmc.fabric-loom")
}

val minecraftVersion = "26.4.1"
val fabricLoaderVersion = "0.20.1"
val fabricApiVersion = "0.170.1+26.4.1"
val adventureVersion = "5.2.0"
val luckPermsApiVersion = "5.5"

// Everything the server mod needs at runtime besides Minecraft, Fabric Loader and Fabric API.
// These are bundled into the final jar and relocated by the root build script.
val shade = configurations.create("shade") {
    isCanBeResolved = true
    isCanBeConsumed = false
}

dependencies {
    add("minecraft", "com.mojang:minecraft:$minecraftVersion")
    add("implementation", "net.fabricmc:fabric-loader:$fabricLoaderVersion")
    add("implementation", "net.fabricmc.fabric-api:fabric-api:$fabricApiVersion")
    // Optional at runtime: only loaded when the LuckPerms mod is installed.
    add("compileOnly", "net.luckperms:api:$luckPermsApiVersion")

    // Adventure is provided by Paper/Velocity on other platforms; the Fabric mod bundles it.
    add("implementation", "net.kyori:adventure-api:$adventureVersion")
    add("implementation", "net.kyori:adventure-text-serializer-plain:$adventureVersion")
    add("implementation", "net.kyori:adventure-text-minimessage:$adventureVersion")

    add("shade", project(":core"))
    add("shade", "com.google.code.gson:gson:2.13.2")
    add("shade", "net.kyori:adventure-api:$adventureVersion")
    add("shade", "net.kyori:adventure-text-serializer-plain:$adventureVersion")
    add("shade", "net.kyori:adventure-text-minimessage:$adventureVersion")
}

tasks.named<ShadowJar>("shadowJar") {
    configurations.set(listOf(shade))
    // Keep a single Java 25 classpath; bundled libraries are already relocated.
    exclude("META-INF/versions/**")
}

tasks.processResources {
    val props = mapOf(
        "version" to project.version.toString(),
        "minecraft_version" to minecraftVersion,
        "fabric_api_version" to fabricApiVersion,
    )
    inputs.properties(props)
    filesMatching("fabric.mod.json") { expand(props) }
}
