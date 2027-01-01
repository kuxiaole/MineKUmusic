import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import net.neoforged.moddevgradle.dsl.NeoForgeExtension
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.dsl.KotlinJvmProjectExtension

import java.util.Properties

/*
 * 26.x 的构建配置。Minecraft 从 26.1 起不再混淆，不需要映射表和重映射：
 * 编译好的 jar（打进依赖、改好包名之后）就是最终的 mod。
 *
 *   ../modern/src/main/     所有高版本共用的代码（和 1.20.1～1.21.11 同一份）
 *   ../modern/src/mc<版本>/ 某个 Minecraft 版本专用的写法（McCompat.kt）
 *   src/main/              26.x 共用的服务器连接跟踪
 *   src/<加载器>/          Fabric / NeoForge 的共享入口和网络数据包
 *   versions/<名字>/       版本专用 Mixin 和 mod 信息文件
 */
plugins {
    id("net.fabricmc.fabric-loom") version "1.19.7" apply false
    id("net.neoforged.moddev") version "2.0.148" apply false
    kotlin("jvm") version "2.3.21" apply false
    id("com.gradleup.shadow") version "9.2.2" apply false
}

val modVersion: String = Properties().apply {
    rootDir.resolve("../version.properties").inputStream().use { load(it) }
}.getProperty("version")

subprojects {
    val loader = property("loader") as String                       // fabric / neoforge
    val mcVersion = property("minecraft_version") as String
    val mcRange = property("minecraft_range") as String
    val compat = property("compat") as String
    val javaVersion = (property("java_version") as String).toInt()
    val testOffscreenGl = loader == "fabric" && compat in setOf("26.3", "26.4") &&
        providers.gradleProperty("testOffscreenGl").isPresent

    when (loader) {
        "fabric" -> apply(plugin = "net.fabricmc.fabric-loom")
        "neoforge" -> apply(plugin = "net.neoforged.moddev")
        else -> error("Unknown loader: $loader")
    }
    apply(plugin = "org.jetbrains.kotlin.jvm")
    apply(plugin = "com.gradleup.shadow")

    group = "me.sorihiko.dango"
    version = modVersion
    extensions.configure<BasePluginExtension> { archivesName.set("MineKUmusic") }

    repositories {
        mavenCentral()
    }

    val shared = rootProject.file("../modern/src")
    extensions.configure<KotlinJvmProjectExtension> {
        val main = sourceSets.getByName("main").kotlin
        main.srcDir(rootProject.file("src/main/kotlin"))
        main.srcDir(shared.resolve("main/kotlin"))
        main.srcDir(shared.resolve("mc$compat/kotlin"))
        // 26.2 和 26.3 使用相同的渲染流程，图形 API 的包名由各自的 McCompat 适配。
        if (compat == "26.2" || compat == "26.3") main.srcDir(rootProject.file("src/mc26.2-26.3/kotlin"))
        if (compat == "26.3" || compat == "26.4") main.srcDir(rootProject.file("src/sdl/kotlin"))
        sourceSets.getByName("test").kotlin.srcDir(shared.resolve("test/kotlin"))
        compilerOptions { jvmTarget.set(JvmTarget.fromTarget(javaVersion.toString())) }
    }
    extensions.configure<SourceSetContainer> {
        getByName("main").java.srcDir(rootProject.file("src/$loader/java"))
        getByName("main").resources.srcDir(shared.resolve("main/resources"))
        // Fabric 补丁版本复用对应版本的 Mixin 和元数据模板，仍按当前目标展开版本号。
        if (loader == "fabric" && compat != mcVersion) {
            val base = rootProject.file("versions/$compat-fabric/src/main")
            getByName("main").java.srcDir(base.resolve("java"))
            getByName("main").resources.srcDir(base.resolve("resources"))
        }
        getByName("test").java.srcDir(rootProject.file("src/test/java"))
        if (testOffscreenGl) getByName("test").java.srcDir(rootProject.file("src/testGl/java"))
        getByName("test").compileClasspath += getByName("main").compileClasspath
    }
    extensions.configure<JavaPluginExtension> {
        sourceCompatibility = JavaVersion.toVersion(javaVersion)
        targetCompatibility = JavaVersion.toVersion(javaVersion)
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(javaVersion)
        options.encoding = "UTF-8"
    }

    val shade = configurations.create("shade") {
        isCanBeResolved = true
        isCanBeConsumed = false
    }
    configurations.getByName("implementation").extendsFrom(shade)

    if (loader == "neoforge") {
        extensions.configure<NeoForgeExtension> {
            version = property("neoforge_version") as String
        }
    }

    dependencies {
        if (loader == "fabric") {
            "minecraft"("com.mojang:minecraft:$mcVersion")
            "implementation"("net.fabricmc:fabric-loader:${property("fabric_loader_version")}")
            "implementation"("net.fabricmc.fabric-api:fabric-api:${property("fabric_api_version")}")
        }
        "shade"("me.sorihiko.dango:core:$modVersion")
        "shade"("me.sorihiko.dango:ui:$modVersion")
        "shade"(kotlin("stdlib"))
        "shade"("javazoom:jlayer:1.0.1")
        "shade"("org.jcraft:jorbis:0.0.17")
        "shade"("com.google.zxing:core:3.3.3")
        "testImplementation"("junit:junit:4.13.2")
    }

    // 在实际的中文、空格工作目录和系统临时目录中验证 HotSpot 兼容规则加载。
    tasks.withType<Test>().configureEach {
        // 检查 JDK、数据包和渲染字节码时使用编译类路径，无需启动游戏或加载原生库。
        val testSources = project.extensions.getByType<SourceSetContainer>().getByName("test")
        classpath = testSources.output + testSources.compileClasspath
        // 显式启用真实显卡回归时，额外加载 SDL / LWJGL 的本地库。
        if (testOffscreenGl) classpath += testSources.runtimeClasspath
        val jitWorkingDir = layout.buildDirectory.dir("jit-tests/中文 空格").get().asFile
        val jitTempDir = jitWorkingDir.resolve("临时目录 with spaces")
        workingDir(jitWorkingDir)
        systemProperty("java.io.tmpdir", jitTempDir.absolutePath)
        systemProperty("file.encoding", "COMPAT")
        systemProperty("minekumusic.test.loader", loader)
        systemProperty("minekumusic.test.minecraft", mcVersion)
        doFirst { check(jitTempDir.mkdirs() || jitTempDir.isDirectory) }
    }

    tasks.named<ProcessResources>("processResources") {
        val props = mapOf(
            "version" to modVersion,
            "minecraft_range" to mcRange,
            "java_version" to javaVersion.toString(),
            "target" to "$mcVersion-$loader",
        )
        inputs.properties(props)
        filesMatching(listOf("fabric.mod.json", "META-INF/neoforge.mods.toml", "dangomusic-build.properties")) {
            expand(props)
        }
    }

    // 普通 jar 只是中间产物，改个名字免得和最终的混在一起
    tasks.named<Jar>("jar") { archiveClassifier.set("dev") }

    // 最终的 mod：把依赖打进去、改包名（避免和其它 mod 冲突）。不再需要重映射
    val shadowJar = tasks.named<ShadowJar>("shadowJar") {
        configurations.set(listOf(shade))
        archiveVersion.set("$modVersion+$mcVersion")
        archiveClassifier.set(loader)
        from(rootDir.resolve("../LICENSE"))
        from(rootDir.resolve("../CREDITS.md"))
        relocate("kotlin", "me.sorihiko.dango.shadow.kotlin")
        relocate("org.intellij.lang.annotations", "me.sorihiko.dango.shadow.annotations.intellij")
        relocate("org.jetbrains.annotations", "me.sorihiko.dango.shadow.annotations.jetbrains")
        relocate("javazoom", "me.sorihiko.dango.shadow.javazoom")
        relocate("com.jcraft", "me.sorihiko.dango.shadow.jcraft")
        relocate("com.google.zxing", "me.sorihiko.dango.shadow.zxing")
        exclude("module-info.class", "META-INF/versions/**", "META-INF/*.kotlin_module")
        addMultiReleaseAttribute.set(false)
    }
    tasks.named("build") { dependsOn(shadowJar) }
}
