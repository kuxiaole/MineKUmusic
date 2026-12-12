repositories { maven("https://jitpack.io") }
// Build releases against the oldest supported API; override for newer-version compatibility checks.
val serverApiCoordinate = providers.gradleProperty("serverApiCoordinate").orElse("dev.folia:folia-api").get()
val serverApiVersion = providers.gradleProperty("serverApiVersion")
    .orElse(providers.gradleProperty("foliaApiVersion"))
    .orElse("26.1.2.build.8-stable")
    .get()
dependencies {
    compileOnly("$serverApiCoordinate:$serverApiVersion")
    compileOnly("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
    testImplementation("$serverApiCoordinate:$serverApiVersion")
    testImplementation("com.github.MilkBowl:VaultAPI:1.7") { isTransitive = false }
}
tasks.processResources {
    inputs.property("version", project.version)
    filesMatching("plugin.yml") { expand("version" to project.version) }
}
