import com.synsenetwork.vanadium.gradle.BuildFeaturesAccess
import com.synsenetwork.vanadium.gradle.CheckModDependencies
import com.synsenetwork.vanadium.gradle.CompareTerrainOrder
import com.synsenetwork.vanadium.gradle.CopySavedWorld
import com.synsenetwork.vanadium.gradle.DownloadRuntimeMod
import com.synsenetwork.vanadium.gradle.InstallRuntimeMods
import com.synsenetwork.vanadium.gradle.LiveFixture
import com.synsenetwork.vanadium.gradle.LiveLaunch
import com.synsenetwork.vanadium.gradle.LiveServerTurn
import com.synsenetwork.vanadium.gradle.ModBuild
import com.synsenetwork.vanadium.gradle.PrepareLiveRun
import com.synsenetwork.vanadium.gradle.PrepareVanillaCreation
import com.synsenetwork.vanadium.gradle.PrepareVanillaRun
import com.synsenetwork.vanadium.gradle.VerifyLiveRun
import net.fabricmc.loom.LoomGradleExtension
import net.fabricmc.loom.api.LoomGradleExtensionAPI
import java.time.Duration
import java.util.UUID

val modBuild = ModBuild.of { providers.gradleProperty(it).orNull }
val sourceSets = extensions.getByType<SourceSetContainer>()
val loom = extensions.getByType<LoomGradleExtensionAPI>()
val javaToolchain = extensions.getByType<JavaPluginExtension>().toolchain

tasks.named<Test>("test") {
    useJUnitPlatform()
    jvmArgs("-XX:+UseZGC")
    dependsOn(tasks.named<Jar>("jar"))
    val release = tasks.named<Jar>("jar").flatMap { it.archiveFile }
    inputs.file(release)
    systemProperty("vanadium.releaseJar", release.get().asFile.absolutePath)
    systemProperty("vanadium.expectedVersion", project.version.toString())
    systemProperty("vanadium.expectedMinecraft", project.property("minecraft_version").toString())

    // Lets NumaPlacementTest tie real threads to CPUs, which needs Linux on x86-64.
    if (modBuild == ModBuild.V3) {
        val text = providers.gradleProperty("test.placement").getOrElse("false")
        val placement = text.toBooleanStrictOrNull()
            ?: throw IllegalArgumentException("test.placement must be true or false, not '$text'")
        if (placement) {
            jvmArgs("--enable-native-access=ALL-UNNAMED")
            systemProperty("vanadium.realPlacement", "true")
        }
    }
}

// The manifest's dependency minima are hand-written; keep them on the pins the build compiles and tests against.
val checkModDependencies = tasks.register<CheckModDependencies>("checkModDependencies") {
    group = "verification"
    description = "Checks that fabric.mod.json dependency minima match the pinned versions"
    manifest.set(layout.projectDirectory.file("${modBuild.mainDirectory()}/resources/fabric.mod.json"))
    fun pin(name: String) = providers.gradleProperty(name).map { ">=$it" }
    expected.put("fabricloader", pin("loader_version"))
    // The Fabric API version's `+26.3` is build metadata, which version ranges ignore.
    expected.put("fabric-api", providers.gradleProperty("fabric_version").map { ">=${it.substringBefore('+')}" })
    expected.put("minecraft", providers.gradleProperty("minecraft_version"))
    expected.put("java", javaToolchain.languageVersion.map { ">=${it.asInt()}" })
    if (modBuild == ModBuild.V2) {
        expected.put("c2me", pin("c2me_version"))
        expected.put("lithium", pin("lithium_version"))
    }
    marker.set(layout.buildDirectory.file("tmp/checkModDependencies/checked.txt"))
}
tasks.named("check") { dependsOn(checkModDependencies) }

val testOutput = sourceSets.named("test").map { it.output }

// The hub benchmark of v3 without what needs v3, for the server that this build compares it with. This build's mod is on
// neither of its class paths: the benchmark compiles without it, and HUB_BENCH_FABRIC starts without it.
val hubBaseline = LiveFixture.hubBaseline(modBuild)
val hubBaselineSources = sourceSets.create("hubBaseline") {
    val main = sourceSets.getByName("main")
    compileClasspath = main.compileClasspath
    // Without its own output, which the run has as a mod jar.
    runtimeClasspath = main.runtimeClasspath - main.output
    java.source(objects.sourceDirectorySet("hub", "hub benchmark and its client").apply {
        srcDir("${ModBuild.V3.testDirectory()}/java")
        include("com/synsenetwork/vanadium/hubbench/*.java")
        include(listOf("ClientSession", "ClientView", "KnownEntity", "LiveServer", "Observation", "TestClient")
            .map { "com/synsenetwork/vanadium/live/$it.java" })
        exclude("**/HubBench.java", "**/TurnObserver.java", "**/EntityVisits.java",
            "**/EntityVisitsAccess.java", "**/*Test.java")
    })
    java.source(objects.sourceDirectorySet("shared", "test helpers shared with v2").apply {
        srcDir("${ModBuild.V2.testDirectory()}/java")
        include("com/synsenetwork/vanadium/live/Checks.java", "com/synsenetwork/vanadium/live/Reflection.java")
    })
}
// So that a build notices when the benchmark comes to need v3.
tasks.named("check") { dependsOn(hubBaselineSources.classesTaskName) }

// Loom finalises run directories during configuration, so each is a fresh path chosen now. Everything else a
// fixture launches with is resolved once, and only when its own run reads it.
class LiveRun(val directory: Directory, val launch: Provider<LiveLaunch>)
val liveRuns = (LiveFixture.of(modBuild) + hubBaseline).associateWith { fixture ->
    val launch = lazy { LiveLaunch.resolve(modBuild, fixture) { providers.gradleProperty(it).orNull } }
    LiveRun(layout.projectDirectory.dir(".vanadium/runs/${fixture.runName()}-${UUID.randomUUID()}"), providers.provider { launch.value })
}

val liveServerLock = gradle.gradleUserHomeDir.resolve("vanadium-live-server.lock")

loom.runs {
    liveRuns.forEach { (fixture, run) ->
        create(fixture.runName()) {
            server()
            runDirectory.set(run.directory)
            generateRunConfig.set(false)
            systemProperties.putAll(run.launch.map { it.systemProperties() })
            systemProperties.put("vanadium.live.lock", liveServerLock.path)
            jvmArguments.addAll(run.launch.map { it.settings().jvmArgs() })
            if (fixture == LiveFixture.HUB_BENCH_FABRIC) {
                sourceSet.set(hubBaselineSources.name)
            }
        }
    }
}

LiveFixture.of(modBuild).forEach { fixture ->
    tasks.register<Jar>(fixture.jarTask()) {
        group = "verification"
        description = "Packages the ${fixture.runName()} live fixture"
        dependsOn("testClasses")
        archiveFileName = "${fixture.modName()}.jar"
        destinationDirectory = layout.buildDirectory.dir("test-mods")
        val guardWorkers = modBuild == ModBuild.V3 &&
            fixture in listOf(LiveFixture.INTEGRATION, LiveFixture.TERRAIN, LiveFixture.SAVE_FAILURES, LiveFixture.ROUND_TRIP)
        from(testOutput) {
            include("com/synsenetwork/vanadium/${fixture.packageDirectory()}/**", "com/synsenetwork/vanadium/live/**")
            if (modBuild == ModBuild.V3 && fixture == LiveFixture.INTEGRATION) {
                include("com/synsenetwork/vanadium/*/*Trace*.class")
                include("com/synsenetwork/vanadium/menu/MenuParity*.class")
                include("com/synsenetwork/vanadium/playerfile/HeldAdvancementRead*.class")
                include("com/synsenetwork/vanadium/publication/AllocatedBytes.class")
                include("com/synsenetwork/vanadium/drop/TaggedBlock*.class")
            }
            if (guardWorkers) {
                include("com/synsenetwork/vanadium/boundary/Worker*.class",
                    "com/synsenetwork/vanadium/boundary/mixin/**", "com/synsenetwork/vanadium/turn/WorkerTurns.class")
            }
            // Unit tests of fixture helpers stay in the test task.
            exclude("**/*Test.class", "**/*Test$*.class")
        }
        from("${modBuild.testDirectory()}/resources") {
            include("${fixture.modName()}.*")
            if (guardWorkers) {
                include("worker-boundary.mixins.json")
            }
            if (fixture == LiveFixture.HUB_BENCH) {
                include("hub-measurement.mixins.json")
            }
            rename(".*fabric.mod.json", "fabric.mod.json")
        }
    }
}

tasks.register<Jar>(hubBaseline.jarTask()) {
    group = "verification"
    description = "Packages the ${hubBaseline.runName()} live fixture"
    archiveFileName = "${hubBaseline.modName()}.jar"
    destinationDirectory = layout.buildDirectory.dir("test-mods")
    from(hubBaselineSources.output)
    from("${ModBuild.V3.testDirectory()}/resources") {
        include("hub-baseline.fabric.mod.json")
        rename { "fabric.mod.json" }
    }
}

// What v2's live servers run beside it; v3 runs alone.
val runtimeMods = mutableListOf<TaskProvider<DownloadRuntimeMod>>()
if (modBuild == ModBuild.V2) {
    fun registerRuntimeMod(name: String, fileName: String) = tasks.register<DownloadRuntimeMod>("download${name.replaceFirstChar(Char::uppercase)}") {
        group = "fabric"
        description = "Downloads and verifies the pinned $name release jar"
        downloadUrl.set(providers.gradleProperty("${name}_url"))
        sha512.set(providers.gradleProperty("${name}_sha512"))
        destination.set(layout.projectDirectory.file(".vanadium/mods/$fileName"))
    }

    // Release jars only: C2ME's nested mods must not enter Loom's development classpath.
    val minecraftVersion = property("minecraft_version")
    val downloadC2me = registerRuntimeMod("c2me", "c2me-fabric-mc$minecraftVersion-${property("c2me_version")}.jar")
    val downloadLithium = registerRuntimeMod("lithium", "lithium-fabric-${property("lithium_version")}+mc$minecraftVersion.jar")
    runtimeMods += listOf(downloadC2me, downloadLithium)

    // Lithium is required: Vanadium compiles against the verified release jar and tests run with it.
    val lithiumJar = files(downloadLithium.flatMap { it.destination }).builtBy(downloadLithium)
    dependencies {
        "compileOnly"(lithiumJar)
        "testCompileOnly"(lithiumJar)
    }
    tasks.named<Test>("test") {
        classpath += lithiumJar
    }

    val downloadRuntimeMods = tasks.register("downloadRuntimeMods") {
        group = "fabric"
        description = "Downloads and verifies pinned C2ME and Lithium without adding them to the dev classpath"
        dependsOn(downloadC2me, downloadLithium)
    }

    val installRuntimeMods = tasks.register<InstallRuntimeMods>("installRuntimeMods") {
        group = "fabric"
        description = "Installs verified C2ME and Lithium in the interactive run directory"
        dependsOn(downloadRuntimeMods)
        this.runtimeMods.from(downloadC2me.flatMap { it.destination }, downloadLithium.flatMap { it.destination })
        modsDirectory.set(loom.runs.named("client").flatMap { it.runDirectory }.map { it.dir("mods") })
    }
    listOf("runClient", "runServer").forEach { name ->
        tasks.named(name) { dependsOn(installRuntimeMods) }
    }
}

val liveServerTurn = gradle.sharedServices.registerIfAbsent("liveServerTurn", LiveServerTurn::class) {
    parameters.lockFile.set(liveServerLock)
    // Nor do the live runs of one build overlap.
    maxParallelUsages = 1
}
// A task of its own, and the last before the server starts: a run's timeout must not count the wait, and nobody waits for a compiler.
val awaitLiveServerTurn = tasks.register("awaitLiveServerTurn") {
    mustRunAfter(runtimeMods, liveRuns.keys.map { it.jarTask() })
    usesService(liveServerTurn)
    doLast { liveServerTurn.get().await() }
}

// Where the unmodified server has created the world that a run of v3 opens.
fun createdRun(run: LiveRun) = file("${run.directory.asFile.path}-created")

val acceptedEula = layout.projectDirectory.file(".vanadium/eula.txt").asFile
val configurationCache = objects.newInstance(BuildFeaturesAccess::class.java).features.configurationCache.requested.getOrElse(false)
liveRuns.forEach { (fixture, run) ->
    tasks.named<JavaExec>(fixture.runTask()) {
        group = fixture.group()
        fixture.description()?.let { description = it }
        dependsOn(runtimeMods, fixture.jarTask(), awaitLiveServerTurn)
        usesService(liveServerTurn)
        timeout.set(run.launch.map { Duration.ofMinutes(it.settings().timeoutMinutes()) })
        args("nogui")
        if (fixture == LiveFixture.ROUND_TRIP) {
            dependsOn("runRoundTripCreation")
            // Each doFirst goes before those that are there: this one runs once PrepareLiveRun has made the directory.
            doFirst(CopySavedWorld(createdRun(run), run.directory.asFile))
        }
        doFirst(PrepareLiveRun(run.directory.asFile, configurationCache, acceptedEula,
            runtimeMods.map { it.get().destination.get().asFile }, layout.buildDirectory.file("test-mods/${fixture.modName()}.jar").get().asFile,
            run.launch.map { it.settings().serverSettings() }))
        doLast(VerifyLiveRun(run.launch))
    }
}

if (modBuild == ModBuild.V3) {
    // Starts no server: runTerrain has to have run before, once with each -Pterrain.order.
    tasks.register<CompareTerrainOrder>("compareTerrainOrder") {
        group = "verification"
        description = "Compares two terrain runs with opposite orders, given by -Pterrain.forward and -Pterrain.reversed"
        forwardRun.set(layout.projectDirectory.dir(providers.gradleProperty("terrain.forward")))
        reversedRun.set(layout.projectDirectory.dir(providers.gradleProperty("terrain.reversed")))
        report.set(layout.buildDirectory.file("reports/terrain-order.txt"))
    }

    // Loom has the server as Mojang publishes it, beside the merged jar that it compiles against.
    val minecraft = providers.provider { LoomGradleExtension.get(project).minecraftProvider }
    val serverJar = minecraft.map { it.minecraftServerJar }
    val serverSha1 = minecraft.map { it.versionInfo.download("server").sha1() }

    // Checks that start the unmodified server themselves, with the JVM and the time of the fixture that they belong to.
    fun registerVanillaRun(name: String, summary: String, checks: String, fixtureRun: LiveRun, directory: File, prepare: Action<Task>) =
        tasks.register<JavaExec>(name) {
            group = "verification"
            description = summary
            dependsOn("testClasses", awaitLiveServerTurn)
            usesService(liveServerTurn)
            timeout.set(fixtureRun.launch.map { Duration.ofMinutes(it.settings().timeoutMinutes()) })
            classpath = files(testOutput)
            mainClass = "com.synsenetwork.vanadium.$checks"
            workingDir = directory
            // The checker scans an entire save before starting Minecraft. Only one chunk needs to fit at a time.
            maxHeapSize = "512m"
            jvmArgs("-XX:+UseZGC")
            systemProperty("vanadium.live.lock", liveServerLock.path)
            // Where the server unpacks its libraries, which every run can share.
            val libraries = temporaryDir
            argumentProviders.add(CommandLineArgumentProvider {
                fixtureRun.launch.get().settings().jvmArgs() +
                    listOf("-DbundlerRepoDir=$libraries", "-jar", serverJar.get().path, "nogui")
            })
            doFirst(prepare)
        }

    // The directory in which the unmodified server opens what a run has saved.
    fun vanillaRun(run: LiveRun) = file("${run.directory.asFile.path}-vanilla")
    fun prepareVanillaRun(run: LiveRun) = PrepareVanillaRun(run.directory.asFile, vanillaRun(run), serverJar, serverSha1)

    val savedRun = liveRuns.getValue(LiveFixture.INTEGRATION)
    registerVanillaRun("runRemoval",
        "Reopens the world that runIntegration saved on the unmodified Minecraft server, without Fabric and Vanadium",
        "removal.VanillaServerChecks", savedRun, vanillaRun(savedRun), prepareVanillaRun(savedRun)).configure {
        dependsOn(LiveFixture.INTEGRATION.runTask())
    }

    val roundTrip = liveRuns.getValue(LiveFixture.ROUND_TRIP)
    registerVanillaRun("runRoundTripCreation",
        "Creates a world on the unmodified Minecraft server; part of runRoundTrip",
        "roundtrip.VanillaWorldCreation", roundTrip, createdRun(roundTrip), PrepareVanillaCreation(createdRun(roundTrip),
            configurationCache, acceptedEula, roundTrip.launch.map { it.settings().serverSettings() }, serverJar, serverSha1)).configure {
        // The jar of the next part, so that a mistake in it shows before any server starts.
        dependsOn(LiveFixture.ROUND_TRIP.jarTask())
    }
    registerVanillaRun("runRoundTrip",
        "Takes a world of the unmodified Minecraft server to v3 and back",
        "roundtrip.VanillaWorldReturn", roundTrip, vanillaRun(roundTrip), prepareVanillaRun(roundTrip)).configure {
        dependsOn(LiveFixture.ROUND_TRIP.runTask())
    }
}

if (modBuild == ModBuild.V2) {
    fun registerBench(name: String, summary: String, mainClass: String) = tasks.register<JavaExec>(name) {
        group = "benchmark"
        description = summary
        dependsOn("testClasses")
        classpath = sourceSets.getByName("test").runtimeClasspath
        this.mainClass = "com.synsenetwork.vanadium.$mainClass"
        jvmArgs("-XX:+UseZGC")
    }

    registerBench("benchScheduler", "Runs the scheduler micro-benchmark", "tick.SchedulerBench")
    registerBench("benchWorkerPool", "Compares small, large, balanced and uneven worker waves", "tick.WorkerPoolBench")
    registerBench("benchCrowdQueries", "Compares push-sized queries in crowded entity sections: full scan against cells, with moving entities", "entity.CrowdQueryBench")
}
