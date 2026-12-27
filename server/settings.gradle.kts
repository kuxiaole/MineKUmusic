pluginManagement {
    repositories {
        maven("https://maven.fabricmc.net/") { name = "Fabric" }
        gradlePluginPortal()
        mavenCentral()
    }
}
rootProject.name = "MineKUmusic-server"
includeBuild("../common")
include("core", "folia", "velocity", "fabric")
