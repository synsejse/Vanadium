import com.synsenetwork.vanadium.gradle.ModBuild

plugins {
    id("net.fabricmc.fabric-loom")
}

// v2 unless -Pvanadium.v3=true asks for v3.
val modBuild = ModBuild.of { providers.gradleProperty(it).orNull }

version = property(modBuild.versionProperty()) as String
group = property("maven_group") as String

base {
    archivesName = property("archives_base_name") as String
}

if (modBuild == ModBuild.V3) {
    layout.buildDirectory = layout.projectDirectory.dir("build/v3")

    // Besides its own directories, v3 takes from v2's only the packages that know nothing of v2.
    fun shared(directory: String, vararg files: String) = objects.sourceDirectorySet("shared", "files shared with v2").apply {
        srcDir(directory)
        include(*files)
    }
    val sharedPackages = arrayOf("com/synsenetwork/vanadium/publication/**", "com/synsenetwork/vanadium/turn/**")
    sourceSets {
        main {
            java.setSrcDirs(listOf("${modBuild.mainDirectory()}/java"))
            java.source(shared("src/main/java", *sharedPackages))
            resources.setSrcDirs(listOf("${modBuild.mainDirectory()}/resources"))
            resources.source(shared("src/main/resources", "META-INF/licenses/JCTools-LICENSE.txt"))
        }
        test {
            java.setSrcDirs(listOf("${modBuild.testDirectory()}/java"))
            java.source(
                shared(
                    "src/test/java", *sharedPackages,
                    "com/synsenetwork/vanadium/live/Checks.java",
                    "com/synsenetwork/vanadium/live/Threads.java"
                )
            )
            resources.setSrcDirs(listOf("${modBuild.testDirectory()}/resources"))
        }
    }
}

repositories {
    maven("https://jitpack.io")
    mavenCentral()
}

dependencies {
    minecraft("com.mojang:minecraft:${property("minecraft_version")}")
    implementation("net.fabricmc:fabric-loader:${property("loader_version")}")
    implementation("net.fabricmc.fabric-api:fabric-api:${property("fabric_version")}")

    include(implementation("org.jctools:jctools-core:${property("jctools_version")}")!!)

    if (modBuild == ModBuild.V2) {
        // TOML for config/vanadium.toml; core and format are plain jars, nested in the release jar.
        include(implementation("com.electronwill.night-config:core:${property("night_config_version")}")!!)
        include(implementation("com.electronwill.night-config:toml:${property("night_config_version")}")!!)

        // MixinSquared's API, for CancelledMixins; C2ME brings it along at run time, so compileOnly.
        compileOnly("com.github.bawnorton.mixinsquared:mixinsquared-fabric:0.3.3")

        // C2ME nests older night-config and JCTools mods. The release jar's nested mods win over them by version; the
        // plain jars above have no version the loader can see, so Gradle runs load the same nested mods.
        localRuntime(files(tasks.named("processIncludeJars").map { it.outputs.files.asFileTree }))
    }

    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    toolchain.languageVersion = JavaLanguageVersion.of(25)
    // Minecraft 26.3 is unobfuscated: jar and sourcesJar are the distributable artifacts.
    withSourcesJar()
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
    if (modBuild == ModBuild.V2) {
        accessWidenerPath = file("src/main/resources/vanadium.accesswidener")
    }
    // v2's directory has worlds of v2 and the mods that v3 refuses to run with.
    val defaultRunDirectory = if (modBuild == ModBuild.V2) "run" else ".vanadium/run-v3"
    runs {
        listOf("client", "server").forEach { name ->
            named(name) {
                runDirectory.set(file(providers.gradleProperty("vanadiumRunDir").getOrElse(defaultRunDirectory)))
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
