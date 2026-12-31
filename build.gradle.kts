import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("net.fabricmc.fabric-loom")
    kotlin("jvm") version "2.4.21"
}

version = property("mod_version") as String
group = property("maven_group") as String

base {
    archivesName = property("archives_base_name") as String
}

repositories {
    maven("https://jitpack.io")
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_version")}")
    implementation("net.fabricmc:fabric-language-kotlin:${property("fabric_kotlin_version")}")

    // TOML for config/vanadium.toml; core and format are plain jars, nested in the release jar.
    include(implementation("com.electronwill.night-config:core:${property("night_config_version")}")!!)
    include(implementation("com.electronwill.night-config:toml:${property("night_config_version")}")!!)

    // MixinSquared API for the C2ME-compat MixinCanceller; provided at runtime by C2ME, so compileOnly.
    compileOnly("com.github.bawnorton.mixinsquared:mixinsquared-fabric:0.3.3")

    include(implementation("org.jctools:jctools-core:${property("jctools_version")}")!!)

    // C2ME nests older night-config and JCTools mods. The release jar's nested mods win over them by version; the
    // plain jars above have no version the loader can see, so Gradle runs load the same nested mods.
    localRuntime(files(tasks.named("processIncludeJars").map { it.outputs.files.asFileTree }))

    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
    // Minecraft 26.3 is unobfuscated: jar and sourcesJar are the distributable artifacts.
    withSourcesJar()
}

kotlin {
    jvmToolchain(25)
    compilerOptions {
        jvmTarget = JvmTarget.JVM_25
        allWarningsAsErrors = true
    }
}

tasks.withType<JavaCompile>().configureEach {
    options.release = 25
    // serial: fastutil's collections could be serialized; nothing here ever is.
    // classfile: Guava's classes carry annotations of Error Prone, which isn't on the class path.
    options.compilerArgs.addAll(listOf("-Xlint:all,-serial,-classfile", "-Werror"))
}

tasks.processResources {
    val modVersion = project.version.toString()
    inputs.property("version", modVersion)
    filesMatching("fabric.mod.json") {
        expand("version" to modVersion)
    }
}

loom {
    accessWidenerPath = file("src/main/resources/vanadium.accesswidener")
    runs {
        listOf("client", "server").forEach { name ->
            named(name) {
                runDirectory.set(file(providers.gradleProperty("vanadiumRunDir").getOrElse("run")))
                jvmArguments.add("-XX:+UseZGC")
            }
        }
    }
}

apply(plugin = "vanadium.verification")

tasks.jar {
    val archiveBaseName = base.archivesName.get()
    from("LICENSE") { rename { "${it}_$archiveBaseName" } }
}
