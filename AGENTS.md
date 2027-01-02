# Working on Vanadium

Vanadium is a Fabric mod for Java 25, targeting **Minecraft 26.3 with official unobfuscated names**. The mod, its tests
and its build logic are written in Java.
Read `README.md`, `docs/src/content/docs/development.mdx`, and `docs/src/content/docs/architecture.mdx` before changing tick paths.
Version sources are `gradle.properties`, `build.gradle.kts`, and `gradle/wrapper/gradle-wrapper.properties`.
Verification conventions and typed tasks live in `buildSrc/`; Loom's pinned version comes from `gradle.properties`.
Do not upgrade Minecraft, mappings, Loom, Gradle, or runtime mods as incidental cleanup.

## Environment and commands

- Enter `nix-shell` or `nix develop` (use `nix develop path:.` while new Nix files are untracked).
  Both use `nix/shell.nix` and the nixpkgs pin in `flake.lock`.
  The shell supplies Java 25, nixfmt, common CLI tools, and Linux client runtime libraries.
  `nix-shell --run './gradlew runClient'` launches the interactive client.
- Always use `./gradlew`, not a system Gradle. It compiles with a Java 25 toolchain.
  The first build needs network access for Gradle, Minecraft, and Maven artifacts.
- Every task, what it checks and its `-P` properties are in [development.mdx](docs/src/content/docs/development.mdx#tasks)
  (live fixtures' properties and outputs in [profiling.mdx](docs/src/content/docs/profiling.mdx)). The ones you need most:
  - `./gradlew build`: compile, access widener, unit tests, `checkModDependencies` (a pin change in
    `gradle.properties` updates the `fabric.mod.json` minimum in the same commit), jars.
  - `./gradlew test --tests '<package>.*' --rerun-tasks`: focused tests; `--rerun-tasks` really reruns
    them when checking concurrency behaviour.
  - `./gradlew -p buildSrc check`: build-logic tests, when `buildSrc/` changes.
  - `./gradlew runIntegration` (`-Plive.jfr=true` adds a JFR capture with 100µs monitor thresholds):
    the live suite in a fresh `.vanadium/runs/` directory.
  - `./gradlew genSources`: Minecraft sources for reviewing injection targets.
  - `./gradlew -Pvanadium.v3=true build runIntegration`: the dedicated v3 build and its own isolated live fixture.
    `./gradlew -Pvanadium.v3=true runRemoval` runs that fixture, then reopens a copy with Mojang's server jar.
    `./gradlew -Pvanadium.v3=true runRoundTrip` takes a stock-created world through v3 and two vanilla restarts.
    `./gradlew -Pvanadium.v3=true runSaveFailures` checks failed saves and shutdown in a separate disposable world.
    See [The v3 build](docs/src/content/docs/development.mdx#the-v3-build) and [the v3 design](docs/src/content/docs/v3.mdx).
    The default build and the wave, Lithium and C2ME requirements below describe v2.
- Live runs (`runIntegration`, `runFeatureBench`, `runMixedBench`, `runCrowdBench`) need an
  accepted `.vanadium/eula.txt`, never touch personal `run/`, and require configuration caching off (the
  repository default; `--no-configuration-cache` if overriding it). They wait for each other, across worktrees
  (`awaitLiveServerTurn`): only one live server ever runs. Don't start one any other way while they do.
- Benchmarks (`bench*`, `runFeatureBench`, `runMixedBench`, `runCrowdBench`) are opt-in
  performance investigations, never part of routine validation. Routine correctness validation is
  `./gradlew build runIntegration`.
- `nix flake check` checks Nix development files; it does **not** build Minecraft.

MixinTargetsTest checks vanilla member bindings without initializing Minecraft; live tests
are still required to validate injection points and callback signatures.
C2ME stays a release jar in the run directory's `mods/`; its nested mods are intentionally
not flattened into Gradle's development classpath. Fabric API is Gradle-managed; night-config (TOML) is nested in the jar.
ZGC is the only supported collector: runs, fixtures and docs use it, and nothing recommends another.

## Source map

V3 has its own entry point and resources in `src/v3/` and its tests in `src/v3Test/`. The
[v3 implementation](docs/src/content/docs/v3.mdx#implementation-status) lists the parts that run.

- `publication/` in `src/v3/java/`: v3's immutable slot images, private `Plan`, one `Publisher` per writer and
  `SaveCuts`. `SlotTable` replaces immutable chains by CAS. A publisher never runs two plans at once.
  A failed claim ends the attempt without waiting.
- `turn/` in `src/v3/java/`: v3's `TurnPool` owns the servers' per-worker shards. A `TurnHandle` has at most
  one running turn. Any worker may take ready work or timers from another shard. `TurnClock` supplies game slots.
  `ReadySlots` indexes each priority's nonempty words. Announce a word after every signal that sets its bit.
  `PoolUsage` collects each worker's counts, time in turns and distribution of waits by priority.
  `WorkerLocality` orders the shards a placed worker visits and counts its turns on other nodes.
- `runtime/` in `src/v3/java/`: `VanadiumServer` owns the server's workers and publications. `RunPolicy` controls
  the clock, `CpuBudget` sizes the pool and `TurnWatchdog` reports turns that do not return.
  `NumaPlacement` chooses a CPU per worker from the allowed set. `ThreadAffinity` binds the calling worker on Linux.
- `commands/` in `src/v3/java/`: `VanadiumCommand` reads `PoolUsage` and the levels for `/vanadium status`.
  `DirectEdits` gives fills and clones turns. `EditArea` compares their reads and writes by level.
- `terrain/` and `column/` in `src/v3/java/`: `TerrainSection` and `CollisionShape` are immutable. Each worker
  has its own `MotionSolver`. Only the host captures and updates loaded chunks in a level's `ColumnDirectory`.
  `PackedBlocks` reads the local palette and its packed indices a page at a time during capture.
  `BlockMethods` checks which block methods an item or a mob can skip when moving.
  `ChunkLookup` answers non-loading reads and chunk presence on the host from the visible chunk holder.
- `demand/` in `src/v3/java/`: `PlayerDemand` owns the player counts and loading tickets of a level.
  Each `DemandSource` has one turn to plan which chunks enter or leave when players move.
- `streaming/` in `src/v3/java/`: `StreamingTurns` shares `RecordedSections` of a live chunk across viewers.
  `ChunkStreams` bounds outstanding copies and chooses the prepared chunks to send in a batch.
- `generation/` in `src/v3/java/`: `GenerationTurns` schedules structure, biome and terrain jobs on the
  background workers. Hand waiting and later jobs to Minecraft before closing the pool.
  `TerrainWrites` holds the exclusive sections of one chunk while a worker builds its surface or carves caves.
  `CarverSettingsMixin` publishes each source chunk's biome settings to the workers carving nearby chunks.
  `FirstPublished` shares immutable noises, random factories and samplers. `DensityCompiler` assigns one
  cache number per input across all the samplers of a random state.
  `DensityPools` lends the state's scratch buffers to one generator at a time per pool.
- `structure/` in `src/v3/java/`: `StrongholdChoices` and the fortress start own the counts for one attempt.
  A box gets a private copy of its block selector. `EndCityShip` keeps the ship flag of one city.
  `RingPositions` resumes the structure step once the level knows the positions of its strongholds.
  `StructureStarts` checks candidate chunks. `StartCreation` sends a worker's result to the dispatcher.
  `StructureReferences` checks their published bounds. The dispatcher installs references on the receiving chunk.
- `decoration/` in `src/v3/java/`: `OreAssembly` computes veins from a 3 × 3 area for one destination.
  The destination's `OreLayer` holds its changes for the Overworld and Nether decoration steps.
- `due/` in `src/v3/java/`: `DueTicks` connects the level's block or fluid ticks to `DueQueues`.
  `DueColumn` seals arrivals into a `DueRun`. A worker can order it before the host needs it.
- `randomtick/` in `src/v3/java/`: `DrawTurn` chooses locations in one chunk. `TickColumns` gives chunks
  turns to run their block and fluid callbacks on the host.
- `redstone/` in `src/v3/java/`: `RedstoneTurns` captures connected wires and installs their power.
  `CircuitTurn` solves a `WireCircuit` from the sources that can reach it. `NotedWires` gives chunks turns
  and `UnfinishedWires` indexes the updates to save with each chunk.
- `fluid/` in `src/v3/java/`: `FluidTurns` keeps the pending flows in each section. `FlowSolver` follows
  them through captured blocks. `LiveFluids` installs the changes and schedules the next updates.
- `blast/` in `src/v3/java/`: `PendingBlasts` admits one `BlastTurn` per ordinary TNT. `BlastTurns` checks
  the blocks that resisted the rays as well as those they reached before giving the result to Minecraft.
- `projectile/` in `src/v3/java/`: `ArrowFlight` traces the next `FlightStep`. `ArrowTurns` checks the arrow
  and the captured sections. Minecraft applies the hit to the live target.
- `poi/` in `src/v3/java/`: `PoiSearch` selects free records in loaded sections on the host. `PoiProbes` starts
  a `PoiProbe` per path search. A claim rechecks the villager, record, route and ticket on the host.
  `VillagerWalks` owns the pending walks of adult villagers. `WalkToTarget` follows a checked `WalkRoute`.
- `spawning/` in `src/v3/java/`: `SpawnCounts` updates level totals and sends changed columns to `CountTurn`.
  `SpawnCensus` holds local caps and charges for a completed count.
  `NaturalSpawns` gives each area a turn to look for ground on which monsters can spawn.
- `light/` in `src/v3/java/`: `LightMaterials` describes the registered blocks. A worker's `LightSolver`
  reads `LightSection` and `SkySources` copies and produces one `SectionLight` at a time. `LightTurns`
  groups edits on the host. The light thread installs the results between batches of Minecraft's engine.
  `SkyLightEditMixin` captures the change in a column's sky sources at the edit.
- `storage/` in `src/v3/java/`: `ChunkFiles` owns a `RegionQueue` per region file. `DiskSlots` bounds disk
  operations across levels. A file gets a turn for a batch of requests or one chunk write.
  `VanillaRegion` reads and writes through Minecraft's own `RegionFileStorage`.
  A chunk waits for its own encoder. A queue retires only after closing the file, answering its requests
  and reporting its failures.
- `playerfile/` in `src/v3/java/`: `PlayerFiles` reads a player's files during login. `PendingFiles` keeps
  the newest content and retries a failed write. `PlayerFileFormat` writes Minecraft's files.
  `PlayerFileAdvancementsMixin` takes an online player's progress from memory for a reload.
  `UserCacheFormat` writes the most recently used names from copies of the profile cache.
- `save/` in `src/v3/java/`: `WorldSaves` starts a forced save. `WorldFlush` follows the copies and file writes.
  `KeptChunks` keeps unloading chunks until encoding ends. `SaveFailures` records which part failed.
  `LevelFile` writes `level.dat` in order. `LevelFileChecks` holds and fails its writes.
  `SaveLimits` asks the server to stop when too many chunks cannot be saved.
  `ClientCalls` closes pending calls on stop. `ManagementSaves` orders requests on one management connection.
- `palette/` in `src/v3/java/`: `UsedIds` renumbers a section's used block and biome ids in the order
  the values appear and writes the packed words of the save.
  `SnapshotDetectorMixin` guards a palette while a writer or readers copying it have it.
  `PaletteWritesMixin` shares the palette and packed words until a write. To name the pair it uses
  the one class that `src/v3/resources/vanadium.accesswidener` opens.
- `savefailures/` in `src/v3Test/java/`: `ServerSaveFailureChecks` runs the copy failure and unreadable
  region checks on a disposable server whose shutdown save fails.
- `blending/` in `src/v3/java/`: `OldTerrain` shares searches for old chunks and resumes the biome and terrain
  steps that need their results.
- `world/` and `mob/` in `src/v3/java/`: `WorldSimulation` belongs to one level. `MobTurns` adopts eligible
  mobs and projects their poses. `MobTurn` computes the next body from immutable inputs on any turn worker.
  `MobCells` changes membership in the body's plan. `MobContacts` reads nearby bodies and pushes only its own.
  `MobNavigation` follows the body's route. `PathSearch` keeps its working arrays on one worker and stores
  unfinished searches in `MobIntent`.
  `HostileMobs` captures prey and checks attacks. `MobPursuit` chooses a route and when to strike.
  `Frights` shares searches for cats or wolves. `Creepers` checks the fuse. `BowPursuit` and `BowAim`
  guide a skeleton's approach, strafe and draw. `Skeletons` checks the shot before it fires.
  `MobChores` keeps a sheep's meals and a chicken's eggs. `AnimalChores` settles them against the live level.
  `ProjectionSurvey` checks ordinary ground on the worker. `MobProjection` uses the result while the mob and
  the sections it crossed still match, then asks `DryLand` or vanilla again.
  `MobMaintenance` keeps the pose, swing and ambient sounds of a mob on ordinary ground.
  `Neighbourhoods` shares the host's search for unowned neighbours across nearby animals in a tick.
  `NearbyPlayers` shares the players around a mob. `HeldFood` caches which species follow the item in one hand.
- `vehicle/` in `src/v3/java/`: `VehicleTurns` adopts a boat and claims its riders. `BoatMotion` moves
  the group from terrain and obstacle snapshots and `VehicleTurn` publishes the pose and seats together.
- `spatial/` in `src/v3/java/`: `SectionCrowd` indexes a crowded vanilla entity section on the server thread.
  `CrowdGrid` follows every change to a member's bounding box and filters small box queries in list order.
- `inventory/` in `src/v3/java/`: `ItemIdentities` captures the item and components at the host. `Pickup`
  and `HopperTransfer` stage both sides of each transfer in the same plan.
- `pickup/` in `src/v3/java/`: `PickupTurns` hands live touches to `PlayerPickups`. `PublishedPickups` installs
  their results in order after `LivePickup` rechecks both participants. The tentative copies stay out of saves.
- `merging/` in `src/v3/java/`: `MergeCells` groups drops by position, item and owner. `MergeTurn` reserves
  whole stacks. `PublishedMerges` rechecks and combines them on the host after pickups.
- `drop/` in `src/v3/java/`: `DropTurn` advances an item's pose and timers. `DropTurns` installs them
  and leaves its live stack to pickups and merges. `DropGround` checks the supporting blocks.
  `LivePoses` installs a pose and applies block effects for items and experience orbs.
- `orb/` in `src/v3/java/`: `OrbTurn` advances the motion and age of one experience orb.
  `OrbTargets` groups player positions by section. `OrbTurns` leaves merging and collection to the host.
- `falling/` in `src/v3/java/`: `FallTurn` moves sand and gravel through dry air.
  `FallTurns` checks the path and leaves landing and dropping to Minecraft.
- `menu/` in `src/v3/java/`: `ViewerTurn` stages clicks against the player's slots and the containers
  shared by the viewers. `PublishedMenus` orders the clicks. `LiveClick` installs them on the host.
  `LandingClick` and `LiveSlots` also serve the merchant's menu.
- `trade/` in `src/v3/java/`: `TraderTurn` plans purchases against a buyer's inventory and the merchant's
  stock. `PublishedTrades` keeps them in order and `LiveTrade` checks the terms before payment.
- `combat/` in `src/v3/java/`: `CombatTurns` owns a level's strikes. `AttackerTurn` stages one blow with
  both participants and `PublishedCombat` installs it after checking the live attacker and target.
- `machine/` in `src/v3/java/`: `MachineTurns` owns a level's hoppers. `HopperTurn` publishes a transfer from
  captured containers. `SharedContainer` has the slot and the turns to wake. `CompletedTransfers` keeps one
  hopper's pending transfers. `HopperMirrors` installs them in revision order if both sides are still current.
- `furnace/` in `src/v3/java/`: `FurnaceTurn` advances fuel and cooking timers to the next event.
  `FurnaceMirrors` checks and applies the changes. `FurnaceTurns` wakes furnaces whose contents change.
- `session/` and `tracking/` in `src/v3/java/`: `PacketOutput` bounds a connection's queued groups.
  `GroupQueue` holds them in reusable places in the order in which the senders claimed them.
  `EntityMotion` opens a pairing per viewer. A worker offers the pose and Netty validates the pairing at write.
  `TrackingRounds` passes trackers with changes to Minecraft for the rest of the update.
  `MotionCadence` spreads mob updates across the slots of their type's tracking interval.
  `PacketStream` orders these groups, ordinary play packets, flushes and receipts on the event loop.
  `PlayLiveness` pings one player, publishes the round trip and closes a timed-out play connection.
  `SharedPacket` holds encoded broadcasts for all viewers. `FrameBatch` frames and gathers them for one channel.
- `interest/` in `src/v3/java/`: `ChunkInterest` indexes the entities of a level by chunk. `InterestIndex`
  keeps the counts each connection sees and skips groups whose visibility cannot have changed.
  A sent batch brings only its chunks' entities into view, even when the player stands still.
- `player/` in `src/v3/java/`: `PlayerMoves` prepares a session's moves and announces them in order.
  `PlayerMovement` rechecks the answer at both of Minecraft's collision searches on the host.
  `MoveSolver` finds the supporting block and checks for fluids in the same sections.
- `travel/` in `src/v3/java/`: `PortalTravel` follows each traveller through a Nether portal. A
  `Journey` holds its destination tickets while `SiteTurn` looks for a place on captured terrain.
  `LoginArea` keeps a login in configuration while its chunks and their entities load.
  `PlayerRespawn` holds one request per connection. `RespawnWait` prepares the place and `SpawnSearch`
  keeps the chunks that Minecraft's spawn search needs until it checks them.
  `EndTravel` holds travellers on the portal. `SharedLoads` owns the destination tickets and
  `PlayerReturn` prepares a return to the player's own respawn point.
  `DragonArena` checks the chunks the dragon fight can read before it searches for or builds its portal.
  It finishes a pending death before the server saves.
  `HeldJourneys` keeps travellers at the entrance of an End portal or gateway until their destination is ready.
- `gateway/` in `src/v3/java/`: `GatewayTravel` shares one `GatewayPassage` per gateway. `ExitScan` walks
  the line of chunks on which Minecraft looks for an exit.
- `action/` in `src/v3/java/`: `PredictedActions` owns a play connection's outstanding breaks and receipts.
  `BreakTurn` checks the captured block and reach. `LiveActions` applies or corrects the result.
  `ReadyActions` wakes the host for moves, breaks and verdicts. `ArrivedPackets` follows the connection's order.
- `fill/` in `src/v3/java/`: `FillRequests` accepts direct fills. `FillRequest` visits each block
  and `LiveFill` changes it on the host.
- `clone/` in `src/v3/java/`: `CloneRequests` accepts direct copies. `LiveClone` takes a `CapturedSource`.
  `CloneRequest` visits each placement and neighbour update in `CloneOrder`.
- `locate/` in `src/v3/java/`: `LocateRequests` visits searches for points of interest and checks results
  of `BiomeSearch` turns. `StructureScan` visits potential starts in the order of `StructureWalk`.
  `DirectCommand` recognises player and console commands for searches, fills and clones.
- `live/` and `integration/` in `src/v3Test/java/`: `TestClient` logs in over TCP. `TickedChecks` runs the live
  checks as their conditions become true. `HeldMobTurn` gates a private move for the independence checks.
  `StrollTrace` sets a destination on one idle cow and records its route for `NavigationChecks`.
- `terrain/` in `src/v3Test/java/`: `runTerrain` checks noise, features, light and saving across chunk borders
  in an ordinary Overworld. Use `-Pvanadium.v3=true` and the same live prerequisites as `runIntegration`.
  `GenerationOrderChecks` records each step for `-Pterrain.order=forward` or `reversed`. `compareTerrainOrder`
  compares the two captures in `buildSrc`.
- `hubbench/` in `src/v3Test/java/`: `runHubBench` measures v3 in a survival hub. `MobStalls` holds a private
  draft and counts the turns that publish while it is held. `HubPlayers` drives TCP clients and records replies.
  `Survival` runs the village, monsters, quarry and autosave. `ExplorerProgress` records one client's route.
  `EntityVisits` counts host ticks of each entity type and samples how long each path takes.
  `HubBaseline` runs the same clients and hub on v2 (`runHubBenchV2`) and Fabric API (`runHubBenchFabric` with
  `-Pvanadium.v3=true`). Neither baseline takes a hold. Keep `hubBaseline` independent of both release jars.
- `removal/` in `src/v3Test/java/`: `VanillaServerChecks` controls an unmodified server over its console.
  `SavedWorld` reads the files between runs. `PlayerConnection` logs a player in for `SavedSceneChecks`.
- `roundtrip/` in `src/v3Test/java/`: `VanillaWorldCreation` builds the scene, `RoundTripChecks` plays it
  under v3 and `VanillaWorldReturn` takes it through two boots without the mod.
- `boundary/` in `src/v3Test/java/`: `TurnBoundaryTest` follows calls in the release jar to check worker access
  to the live world, monitors and blocking operations. Keep its positive controls when changing the roots.
  `WorkerBoundary` guards live Minecraft calls in the integration and terrain fixtures. Its mixins stay out
  of the release and the benchmarks.

The v2 paths below are relative to `com/synsenetwork/vanadium/` under `src/main/java/`.
[architecture.mdx](docs/src/content/docs/architecture.mdx) explains how the parts work; the rules below are the invariants.

- **Duck interfaces:** what a mixin adds to a vanilla class for our own code. Their methods are prefixed `vanadium$`,
  and each `*Access.java` lies in the package of the logic that calls it.
- **Mixin bootstrap:** `mixin/VanadiumMixinPlugin.java` and `compat/CancelledMixins.java` run before the
  game's classes may load, so they load none of them.
- **Collection adapters:** an adapter for a field typed by a fastutil interface extends fastutil's
  `Abstract*` base. A field typed by a concrete fastutil class needs a subclass of that class
  (`ConcurrentLongSet` for vanilla's `LongLinkedOpenHashSet` fields, `SynchronizedLongReferenceOpenHashMap` for
  Lithium's per-world callback map, `CopyOnWriteLongObjectOpenHashMap` for the light storages' section
  maps): override what is called on the field and take the unused superclass storage away, so that any other method
  fails instead of finding it empty, or, where the superclass storage is kept, guard every access to it. Where a mixin
  can replace every method that touches a field, give the class a structure that fits instead of an adapter
  (`SectionColumns`).
- At the root: `VanadiumMod` (entry point: loads the settings, registers the command and the lifecycle events),
  `VanadiumServer` (owns everything that lives as long as one server; `instance()` is the mixins' way in), `Vanadium`
  (the JVM's settings and log) and `ZgcCheck`.
- `tick/`: wave machinery only: adaptive region planning (`RegionGrid`), claim and dataflow waves, stage
  scheduler, caller-participating spin-then-park worker pool (`WorkerPool`, `WorkBatch`), whether the calling thread is
  in a wave (`CurrentWave`); the time budget's arithmetic (`TaskPace`, `TaskTurns`), the queue of work between ticks
  (`SpareTimeQueue`), and work that ends at a missing chunk instead of waiting (`TickAttempt`).
- `stage/`: `TickFrame` replaces vanilla's loop over the levels: each step once, for all of them, within the frame's
  time. What each stage queues: `EntityStage`/`EntityTickTasks` (entity wave) and `ScheduledTickStage`, one per
  frame; `ChunkStage` (spawning and chunk ticks) and `BlockEntityStage`, one per level, created at their vanilla
  owner's `<init>` RETURN. Stage mixins are thin hooks that forward to them. `LevelCrash` is the crash report of what
  fails in a level.
- `entity/`: lock-free entity section index; `CrowdGrid` cell grids prefilter box queries in crowded
  sections (every write to an entity's box or section must keep them in step: see its invariant); adding, moving
  and removing an entity hold its section's lock (`EntitySectionIndex.LOCKS`);
  `PlayerPositions`, the players a frame's steps ask about; which blocks an entity touches and whom it sees
  (`InsideBlockFastPath`, `LineOfSightFastPath`, `ConspicuousItems`).
- `chunk/`: chunk cache (`LoadedChunkCache`), server-thread load routing, travel and respawning (`ArrivalSearches`),
  players' distances to chunks (`NearestPlayerDistances`), chunk packet preparation.
- `locate/`: searches for structures, biomes and points of interest in the background (`AsyncLocate`), and what comes
  of them (`LocateAnswer`, `ExplorerMap`, `EyesOfEnder`).
- `network/`: what players send, handled as it arrives (`PlayerInput`) or held while their surroundings load
  (`HeldInput`), and what they are sent, batched and encoded once (`Outbox`, `FrameEncoder`).
- `collections/`: fastutil-compatible adapters over JDK/JCTools collections (`BackingMap`), including the concrete
  subtypes above.
- `concurrent/`: entity ownership for the flat entity wave (`EntityOwnership`, `OwnershipScope`, `OwnerLocks`,
  `PushInbox` / `AfterWaveQueue` inboxes, `DistanceSort`), POI claims (`PoiClaims`), striped locks and per-thread
  random sources.
- `tracking/`: who sees which entity and what they hear of it (`TrackingStage`; `EntityTracker`: a wave with a task per
  slice of entities, then one with a task per player; a task writes nothing but its slice or its player's view, and
  what vanilla's and mods' code keeps of it, such as watcher sets and tracking events, follows on the server
  thread), and the locator bar (`LocatorBar`).
- `navigation/`: block changes for walking mobs (`BlockChanges`), and what the blocks on its way are to a mob
  (`PathfindingFastPath`, `PathTypeTable`).
- `io/`: player files, the user cache and maps, read and written in the background.
- `spawning/`: spawn counting (`ParallelSpawnCount`) and the mob caps per player (`PlayerMobCaps`).
- `diagnostics/`: tick profiles, JFR events, wave watchdog, crash-report section, summaries, and result files.
- `mixin/`: each mixin sits in its target class's package relative to `net.minecraft`
  (`ServerLevel` → `mixin/server/level/ServerLevelMixin`); a nested class's mixin uses the outer class's
  package, and a multi-target mixin uses its targets' deepest common package, or the `mixin/` root when they
  share none (`SyncAllMixin`, `RandValueMixin`). Class names stay as they are.
  - Stage hooks: `server/MinecraftServerMixin` (the frame, and the time between ticks), `server/level/`
    (`ServerLevelMixin`, `ServerChunkCacheMixin`, `SimulationChunkTrackerMixin`), `world/level/LevelMixin`,
    `world/level/entity/EntityTickListMixin`, `world/ticks/LevelTicksMixin`.
  - Synchronization: `SyncAllMixin` (its targets get synchronized methods from the plugin) and
    `RandValueMixin` at the root; the rest (`EntityOwnership` scopes, locks, concurrent collection
    replacements) sits with its vanilla target.
- `mixin/VanadiumMixinPlugin.java`: the Mixin config plugin: ASM synchronization of `SyncAllMixin` targets, the
  `randValue` rewrite (`RandValueMixin`) and the check of the optional hook into Lithium's `takeAt`; it
  matches mixins by name.
- `compat/CancelledMixins.java`: the mixins of C2ME and Lithium that MixinSquared cancels for Vanadium;
  `compat/C2MESpawnFilter.java`: C2ME's filter around the entities that count for spawning.
- `compat/InheritedMethod.java`: whether a class, such as a mod's, leaves the vanilla method as it is that a fast path
  answers for.
- `compat/LithiumMovementTracking.java` (the lock around that part of Lithium), `mixin/compat/lithium/` (mixins of
  Lithium classes): Lithium support (required, compiled against the pinned jar); `lithium:options` in `fabric.mod.json`
  disables the Lithium options whose job Vanadium does itself. Compatibility mixins of vanilla classes follow the
  vanilla package: `PoiTakeAtMixin` (Lithium's `takeAt`) and `PoiUnloadMixin` (C2ME's POI-unload veto) in
  `mixin/world/entity/ai/village/poi/`, `EntitySectionMovementTrackingMixin` in `mixin/world/level/entity/`.
- `config/`, `commands/`: TOML config (`ConfigFile`: night-config read/write with per-option comments), live options, validated
  `-Dvanadium.*` properties (`DeveloperProperties`), and Brigadier command registration. Every option,
  property and command is documented once in [configuration.mdx](docs/src/content/docs/configuration.mdx).
- `src/main/resources/vanadium.mixins.json`: required mixin registration.
- `src/main/resources/vanadium.accesswidener`: access required by mixins.
- `docs/`: the documentation site (Astro, TypeScript only, Tailwind; pages are MDX in `docs/src/content/docs/`).
  `cd docs && npm run format && npm run check && npm run build` after changing it (Prettier, 120 columns); see the documentation-site section of
  [development.mdx](docs/src/content/docs/development.mdx#documentation-site).
- `src/test/java/`: JUnit 5 unit tests and benchmarks (`*Bench`) in the packages of what they test, and the live test
  mods: `integration/` (`ServerIntegrationChecks` runs a class of checks per feature), `featurebench/`, `mixedbench/`,
  `crowdbench/`, and what they share in `live/`: the in-process `TestPlayer`, the TCP client
  `BotClient`, `LiveServer`, and `Checks`, `Threads` and `Reflection`, which unit tests use too.

## Concurrency rules

- Nobody waits for what somebody else needs. The server thread must not wait for a chunk, a file or another
  thread's long work: whoever needs it waits alone (`ArrivalSearches`, `HeldInput`), and the work runs between ticks
  (`SpareTimeQueue`) or on a background pool. `getChunk` without loading never waits for a chunk that is still loading.
  Check `vanadium.ChunkWait` events in a recording after touching anything that reads blocks far away.
- A frame ticks all levels, one step after the other, through one shared scheduler. Enqueue/reset operations
  belong to the server thread; workers read/run regions only within a wave.
- A stage ends when its part of the frame is over (`TickFrame.Part`). What it leaves must be able to wait: it takes
  turns (`TaskTurns`), has a deadline (`EntityTickTasks`) or stays in vanilla's queue, and the next frame begins with
  it. Players, projectiles and what carries them always tick.
- Create a fresh scheduler/pool per server lifecycle and close the pool after the final wave.
- Entities, players included, tick in one flat wave with no regions: any two entity ticks may overlap, however close and
  in whichever level. A tick owns its vehicle tree; pushes go to the target's inbox; every other write to another tree,
  to blocks or to listeners must run inside an `OwnershipScope`, opened in a `try` with resources (`enter`/`enterShared`
  with the `ForeignWrite` it makes). When adding or auditing entity code, look for writes to an entity that is
  not `this` and for pairwise check-then-act (both sides run the same logic in one tick): give the whole operation a
  pair scope (`enterPair`) and recheck its condition inside. The same goes for a block: an entity that gets or spends
  something for changing a block rechecks the block inside `enterShared` around that change. Each such operation has a
  race in the live suite (`Races`; `BlockRaceChecks`, `EntityRaceChecks`, `MobRaceChecks`), and a new one gets one that
  fails without its scope.
- A scope releases the tick's own lock, so others get at the ticking entity: never open one between a check and what follows
  from it, but one around the whole operation. What a tick creates is its own until it is in the level and needs none. A tick
  that runs another entity's inside it brackets that with `beginPassenger`/`endPassenger`. Avoid reaching a scope while holding
  another lock or monitor that a scope's body can take: such a deadlock is only broken by the 100 ms
  timeout. Check the `cycles`/`timeouts` counts (`-Dvanadium.interactionLogWaves=N`) after touching
  interactions.
- In region-scheduled stages (scheduled ticks, spawning, chunk ticks, block entities), work in chunks within `isolation` chunks of
  each other (Chebyshev distance) never runs concurrently; all tasks in a region run serially in enqueue order. Cheap regions are ordered by
  colour; heavy regions claim dynamically. Keep colouring proper and conflict lists symmetric. Maintain a full
  completion barrier between stages. Order between conflicting regions may vary between ticks.
- Keep tick-path hot spots lock-free: every moving mob, chunk lookup or random draw on every
  worker multiplies any shared monitor. Check JFR monitor events (threshold 100µs) on the
  target machine after touching entity, chunk, navigation or saved-data paths.
- The calling server thread participates in `WorkerPool.runWave`, and one-task waves run
  inline. Tick-path locks must work on both caller and worker threads; never gate those
  locks solely on `isWorkerThread()`.
- Wave input lists stay stable until `runWave` returns. Late helpers use a saved task count
  and must not read lists that the caller has already cleared/reused. Interruption waits
  for all tasks before restoring the caller's interrupt flag; it does not cancel a wave.
- Workers must never block on work only the server thread can perform (chunk loading/generation,
  main-thread tasks): it participates in the wave, so the wait never ends. What may ask for a chunk that is not
  loaded runs as a `TickAttempt`: it ends there and starts over later, so it must bear being run twice up to any
  read of a block. In a wave, asking for a missing chunk outside an attempt is an error. What only the server thread may
  do (commands, teams, what changes a level's players, mods' callbacks) is queued with
  `CurrentWave.runAfterParallelWave`, from any thread of the wave; it runs once all tasks are done.
- Do not wait at a worker barrier while holding a monitor needed by those workers.
  Scheduled ticks are collected under vanilla scheduling and dispatched after its monitor releases.
- Keep lock ordering deterministic.
- Full chunks are published by `LevelChunk.setLoaded` before their load completes; recheck that
  map right before a miss (a load callback can ask for the chunk being loaded), and never publish
  unloaded or null chunks.
- Use floor division/modulo for negative chunk coordinates. Chunks, blocks,
  and packed positions are distinct; verify conversions at zero and negative boundaries.
- Isolation does not protect every cross-region interaction. Preserve world synchronization
  and collection semantics, including fastutil views.
- SavedDataStorage has asynchronous writes in 26.3: never synchronize saveAndJoin/close
  across their completion wait. Keep cache/snapshot locks separate from disk IO.
- Preserve disabled-stage fallback paths and the serial exceptions for projectiles. What changes a level's players
  or another level (portals, respawns) runs outside the entity wave, on the server thread.
- C2ME is required; other mods that rewrite ticking (VMP, Async, Moonrise, ServerCore, MCMT, DimThread)
  are declared incompatible. Recheck compatibility against the pinned C2ME jar when touching
  cancellation or Minecraft method injections.
- Lithium is required. When a change touches a method or shared structure Lithium also rewrites,
  either disable that Lithium option in `lithium:options` or make both compose and keep Lithium's
  shared state thread-safe. Lithium state reached by more than one region (per-world maps, listener
  registries, lazily filled caches) needs the same care as vanilla's. Injections into methods Lithium
  merges use priority > 1000 and `require = 0` (users can disable Lithium options).
- No chunk-system work (status changes, POI and entity loading, mods' load/unload callbacks) runs during a wave,
  and code may rely on that: don't load a chunk from a wave, not on the server thread either.
- Replace a vanilla method with `@WrapMethod` and call `original` wherever vanilla's body is still valid: the
  fallback cases, and for an exact rewrite of vanilla logic (pathfinding, line of sight, `isInWall`, inside-block
  checks) also `Vanadium.config().fastPaths == false`, which the parity checks use as their reference
  (`withVanillaPaths`). Keep a hot handler small, with a long body in its own `@Unique` method, so the JIT inlines
  it and never allocates the `Operation`. `@Overwrite` only where vanilla's body can never run on a worker (a
  replaced data structure, a check-then-act that became atomic).
- Do not rely on `@Shadow` field initializers to replace vanilla collections: once a mixin adds other
  initialized fields, Mixin may drop them. Install replacements explicitly at `<init>` RETURN, and carry over
  whatever the constructor configured on vanilla's collection (the chunk and POI tracker maps' default levels).
  The same goes for a `@Unique` field: one initializer that calls a method on another line than its field's makes Mixin drop
  every initializer of that class. Set such a field in an injection.
- What a player is sent goes through their `Outbox`, from any thread and in order. Don't write to a connection's
  channel past it.

## Documentation

The pages in `docs/src/content/docs/` are part of a change: keep them current whenever behaviour, structure, an option
or a known gap changes.

- `overview.mdx`: what Vanadium does differently from vanilla, with demos and short pieces of code.
- `architecture.mdx`: how the parts work, who owns what, the lock hierarchies, the boundaries to C2ME and Lithium.
- `configuration.mdx`: every option, property and command, each once.
- `development.mdx`: the tasks, what each checks, and what no test covers.
- `performance.mdx`: what was measured. `profiling.mdx`: how to measure it.
- `v3.mdx`: the proposed replacement for the server simulation, its trade-offs and acceptance tests.

How to write them:

- **Put text where its topic already is**: What is said about a stage goes next to its neighbours, in the order of the
  frame, never to the top or the end of a page because it is the newest. An addition also belongs in the lists that
  exist: the source map above, the package table of `architecture.mdx`, the tasks of `development.mdx`, the options of
  `configuration.mdx`.
- **Write an entry like the ones around it**: In the source map and the tables that is a name, what it is and what it
  owns, with one entry for the classes of one feature (`PlayerInput`, `HeldInput`), not a paragraph per class.
- **Say what is, in the present tense**: No "now", "new" or "was changed"; the history is in `git log`. Plain sentences
  in the words the code uses.
- **Only numbers that were measured**, with the machine, the workload, the commit and the date. For anything else write
  that it hasn't been measured or hasn't run.

## How to work

- **Read the neighbours first**: Before adding a class, a mixin, a check or a fixture, read the nearest existing one and
  build the new one the same way: the same words (`frame`, `stage`, `wave`, `region`, `turn`, `owner`, `claim`), the
  same lifecycle (`begin`, `run`, `end`, `close`), the same kind of Javadoc, and the machinery it already uses
  (`TaskTurns`, `SpareTimeQueue`, `TickAttempt`, `EntityOwnership`, `Outbox`). The code is valued for being consistent,
  more than for any single rule below.
- **Add to what is there, in its shape**: The diff of a change shows the change. Put the new steps into the existing
  method and keep its loops, names and comments, rather than rebuilding the method around them. When a class gets a new
  duty, add a sentence to its Javadoc: don't replace the one that says why with one that says what.
- **One thing at a time, one commit each**: Commit cohesive units that build and pass their tests, with a subject that
  says what the commit does and a body of plain sentences on what the code does and why. Moves and renames get a commit
  of their own. Do not commit unless explicitly asked (or pre-approved for a long, unattended job), and never push
  unless explicitly asked. So when a feature is finished and verified, say so and ask whether to commit it before
  starting the next: several features in one uncommitted tree share files and have to be pulled apart by hand
  afterwards.
- **Find the cause before working around it**: When something fails next to your change, reproduce it without the change
  before blaming the change.
- **No silent fallbacks**: What can't run says why where the admin reads it, in the log or in `/vanadium status`, as an
  option with a wrong value, another collector than ZGC and an interaction lock that timed out do. Never swap in another
  mode or value quietly. Those texts are for admins: they name an option or a flag, never a class of this repository.
- **Design for the largest server, not for the development machine**: The target is two Xeon E5-2699 v3 (36 cores, 72
  threads, two NUMA nodes) with many players and mobs close together. Count every lock, wait, shared counter and
  allocation per mob, per player and per pair of them again at that size, and write in `performance.mdx` what hasn't
  been measured there.
- **Check that a new dependency can reach players**: Before building on another library or mod, find its licence and how
  it would ship: nested in the jar, as night-config and JCTools are, or as a mod that every server has to install. Ask
  the user before adding one of those.
- **Leave nothing behind**: Remove the first attempt when a second replaces it, and with it its files, fields,
  parameters, imports, options and system properties. Take temporary measuring code out again. Nothing is kept "for
  later".
- **A cleaner design is reason enough**: "No faster" does not decline a change that makes the code or the structure
  simpler. Decline for a real cost: slower, riskier, changed behaviour, untestable, or worse code.
- **The machine does other work too**: Never touch a process you didn't start. Check `free -m` before a live run: the
  live suite needs about 4.5 GB, the crowd benchmark about 3 GB on top of its heap.
- **Review your own diff before you call it done**: Read every changed file as a reviewer would, rule by rule against
  this file, and fix what you find. Most of what a review of agent work turns up is a rule written here.
- **Measure the final code, not the prototype**: Say whether an optimization saves time, memory or both, from a run of
  the code that will be committed. Count what is left before proposing the next step, with temporary code that is
  removed again.
- **Report what was run**: Which tasks and benchmarks, with which settings, what they showed, and what was not run.

## Change and validation discipline

- Follow the surrounding style (four spaces, existing package layout). Avoid broad formatting.
- Hot paths: a primitive that goes through a generic type or a `java.util` collection is boxed every time; use the
  primitive interfaces of the JDK and fastutil. Avoid capturing lambdas in per-item paths (enqueue, lookups). Check
  suspicious hot classes with `javap -c` for `valueOf`/`invokedynamic`, and compare JFR allocation samples against a
  baseline.
- Use deterministic gates/latches and bounded waits in new concurrency regression tests;
  do not use throughput thresholds as correctness assertions.
- Run focused tests during implementation, then `./gradlew build`. For mixin/world/tracking
  changes, also run the smoke test and document manual scenarios still untested.
- Unit tests do not boot Fabric or apply Minecraft mixins. A passing build is not proof
  of world safety, multiplayer correctness, or improved performance.
- Record benchmark hardware, worker count, isolation, flags, mod versions, and workload.
- Keep generated jars, worlds, logs, caches, profiler recordings, and IDE files untracked.
  Existing `run/` contains personal development state: do not overwrite or delete it.
  Automated runs use fresh `.vanadium/runs/` directories and retain evidence on failure.
- Check `git diff --check` and report actual validation results and any blockers.

### Live checks

- **A feature gets a class of its own** (`ArrivalChecks`, `CarryOverChecks`), rather than more steps in another
  feature's.
- **A comment says what a step is there to prove**, and a method is named for that.
- **Never wait for a number of ticks**: chunks generate in the background, and ticks run faster than that while the
  suite sprints. Wait for the condition, and for a time only where time itself is what is tested.
- **One source for each switch**: a Gradle property that the build hands on as `-Dvanadium.*`, not a second variable for
  the same fact.

## Clean Java code rules

Behaviour and performance are settled; code must also read well, from top to bottom and without ceremony. The first rule
comes before all others, and on tick paths the last one does.

- **No unnecessary abstractions (the first rule)**: Don't wrap a call or an obvious operation in its own method, and
  don't add interfaces, classes or holders with one user or for hypothetical needs. Keep one concern's logic in one
  place, even if a method grows. Extract only for real complexity, reuse or a distinct responsibility; a seam that lets
  logic be unit-tested without Minecraft counts, and its Javadoc says so.
- **Prefer early returns and guard clauses over nesting**: Return or `continue` early for empty, inactive and invalid
  cases, so that the main path stays at low indentation. Use `switch` for several cases of one value. Don't compress a
  decision into one expression: no nested ternaries, `Optional` chains or streams where plain statements read better.
- **Separate logical clumps with blank lines**: Inside methods, group related statements into short, cohesive blocks
  separated by a single blank line. Avoid both unbroken walls of code and blank lines between every line.
- **Avoid micro-methods**: Splitting along real phases is fine, but do not fragment code into helpers of one or two
  lines with a single use that force jumping around to read linear flow. Keep trivial steps inline.
- **Split long methods at their phases**: A body that assembles a wave, runs it and learns from it is three methods
  named for that, called in order from a short one (`EntityTickTasks.dispatch`). A helper that needs eight
  parameters to carry the locals of the loop it was cut from is no phase: leave the loop and move out the step with few
  inputs.
- **Lifecycle methods return nothing**: `begin`, `run`, `end` and `close` do the work of their step. A value that the
  caller needs has a getter of its own (`TaskTurns.waiting()`).
- **A budget counts what its name says**: Its Javadoc names the unit, what is exempt and why (players tick after the
  entities' part of the frame is over, too).
- **One job per class, in the package of its topic**: `Outbox` orders and batches what a player is sent, and
  `FrameEncoder` encodes it. A feature gets a package of its own (`tracking/`, `spawning/`) instead of growing a
  neighbour's. Packages nest at most one level.
- **Extend what exists instead of adding a twin**: A new kind of foreign write is a value of `ForeignWrite`,
  and new work between ticks goes through `SpareTimeQueue`. No copy of a class or method with a suffix.
- **A named method, factory or enum instead of a boolean parameter**: `enter`, `enterShared` and `enterPair`, not one
  method with two flags. Likewise two methods for two steps, not one with a mode.
- **Keep what concerns another mod in one named place**: `compat/` and `mixin/compat/`, with one check each, not
  questions about C2ME or Lithium inside what has nothing to do with them.
- **Keep the public surface small**: Don't open up a class's inner steps for one caller. If a caller has to finish
  something for a class, that belongs inside the class. What is only there for tests says so.
- **Use clear, concrete names**: Conventional and descriptive, not long, with the unit where ambiguity hurts
  (`windowNanos`, `blockX`, `chunkX`). Replace magic numbers with named `private static final` constants. No variable
  that is only returned on the next line, and no abbreviations beyond the ones the code already has.
- **One name for a feature, everywhere**: The option, the package, the classes, the stage, the checks and the docs use
  the same words (`fastPaths`, "Fast paths", `PathfindingFastPath`). The same goes for what a feature does: work is
  "carried over" in the code, the profile and the docs, not "deferred" in half of them.
- **Don't alias library or vanilla constants**: Use `ChunkStatus.FULL` and `Block.UPDATE_ALL` directly instead of
  re-declaring them under a shorter name.
- **Name methods for what they do**: `locatePlayers`, `resumeWaiting`, `noteWaiting`, not `process` or `handleData`.
- **A limit or default lives once**: in the class that applies it (an option's in `VanadiumConfig`), and the command,
  the warning and the docs take it from there or name it.
- **Types say what can be missing**: `@Nullable` (JSpecify's, in front of the type) only where absence is a real
  outcome. Throw on violated rules, with a message that says which: `IllegalArgumentException` for what the caller
  passed, `IllegalStateException` for when they called. Trust data that is already validated.
- **Errors**: Let unexpected errors propagate; catch only where you recover, log or report. Never catch just to rethrow
  or turn a failure into a silent `null` or `false`. Use `try` with resources or `finally` for cleanup.
- **Comments explain *why*, not *what***: invariants, constraints, unusual decisions, and measurements with their build
  and date. Keep Javadoc brief. No narration, nothing that restates the signature or the next line, no description of a
  removed design.
- **Every class says what it is**: A class Javadoc of a few lines on what it is for and what it owns. A field, parameter
  or return value whose meaning isn't in its name and type gets a line: the unit, the coordinates (block, chunk,
  section, packed), what `null` or 0 means, who holds the lock.
- **Say which thread**: The server thread's, a wave's, or "Any thread". What a worker touches is its own, a snapshot or
  thread-safe (`LongAdder`), never a collection that another thread changes meanwhile.
- **Numbers for people are rounded and carry a unit**: `41.7 ms`, not `41.701879`, formatted with `Locale.ROOT`. That
  goes for logs, commands and reports.
- **Format as the files are**: 4 spaces, no tabs, at most 120 columns, in annotations too (split a long target with
  `+`). `this.` in front of a class's own fields and instance methods, braces around every branch and loop body. Import
  a class instead of writing its qualified name inline: `java.*` in a block of its own after the others, static imports
  last. In a class: constants, nested types, fields, constructors, methods.
- **Avoid global `static` state**:
  - Reserve `static` for constants (`private static final`), clear factory methods
    (`LevelCrash.of(...)`), pure functions without an object to belong to (`LineOfSightFastPath`), and the one entry
    point that mixins need: `VanadiumServer.instance()`, and `Vanadium.config()` for the settings, which belong to the
    JVM.
  - Mutable state belongs to an object with an owner and a lifecycle: a server, a level, an entity, a thread. An
    integrated server opens several worlds in one JVM, and what is static leaks from one into the next. A `ThreadLocal`
    in a constant belongs to its thread.
  - Never mix static and instance APIs on the same class: if a class is instantiated, expose its behaviour as instance
    methods on that object rather than static helpers or static facades.
- **Default to immutability and modern Java 25**:
  - Mark classes and fields `final` unless subclassing or mutation is required. Mutable state is only in the component
    that owns it.
  - Use `record` for small value carriers, and `sealed` types with a pattern `switch` for genuinely distinct states.
  - State that comes and goes together is one object, there or `null` (`TickProfiler.Capture`), not several `@Nullable`
    fields that `clear()` resets one by one.
  - Never use `var`: write every local's type out, also where the line repeats it and in for-each loops. What a method
    returns or a field holds isn't on the line, and diffs are read without an IDE.
- **Keep lifecycles explicit**: What owns threads, files or queues for as long as a server runs is `AutoCloseable` or
  has a `stop`, says who calls it, and guards against a second call.
- **Mixins stay thin**: One lies in the package of the class it changes, its methods are `vanadium$` and a verb, and its
  Javadoc says why vanilla's behaviour has to change there. It asks one of our objects and hands vanilla's values on;
  conditions and state live in our classes. With Vanadium disabled, without a server or outside a wave, vanilla does
  what it always did. Register it in `vanadium.mixins.json`.
- **Hot-path override**: On tick paths the concurrency and hot-path rules above win: no capturing lambdas, boxing,
  streams or per-item allocation, which includes function types that box (use the JDK's primitive ones). Keep primitive
  and indexed loops, and JIT-motivated splits that a comment explains (`WorkBatch`'s single `runTask` call site, its
  `runPhase` and `drain…` methods). State may stay static where an object costs measurable time, with a comment that
  says what was measured. A readability change that alters tick-path bytecode needs a `javap -c` check and an A/B
  benchmark ([profiling.mdx](docs/src/content/docs/profiling.mdx)); comments, renames and moving unchanged code do not.
