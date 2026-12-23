val velocityApi = "com.velocitypowered:velocity-api:4.3.0"
dependencies {
    implementation("org.bstats:bstats-velocity:3.2.1")
    compileOnly(velocityApi)
    annotationProcessor(velocityApi)
    testImplementation(velocityApi)
}

// The Velocity annotation processor needs a compile-time constant.
val generatedVersion = layout.buildDirectory.dir("generated/sources/pluginVersion/java")
val release = project.version.toString()
val generatePluginVersion = tasks.register("generatePluginVersion") {
    inputs.property("release", release)
    outputs.dir(generatedVersion)
    doLast {
        val source = generatedVersion.get().file("me/sorihiko/dango/server/velocity/PluginVersion.java").asFile
        source.parentFile.mkdirs()
        source.writeText("""
            package me.sorihiko.dango.server.velocity;
            final class PluginVersion { static final String VALUE = "$release"; }
        """.trimIndent())
    }
}
extensions.configure<SourceSetContainer> {
    named("main") { java.srcDir(generatePluginVersion) }
}
tasks.withType<Test>().configureEach {
    systemProperty("minekumusic.version", release)
}
