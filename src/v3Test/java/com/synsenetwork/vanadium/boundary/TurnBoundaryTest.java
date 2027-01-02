package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.boundary.BoundaryRules.Kind;
import com.synsenetwork.vanadium.boundary.BoundaryScan.Breach;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.tree.AbstractInsnNode;
import org.objectweb.asm.tree.ClassNode;
import org.objectweb.asm.tree.FieldInsnNode;
import org.objectweb.asm.tree.MethodInsnNode;
import org.objectweb.asm.tree.MethodNode;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Checks in the release jar that no turn waits, locks, does IO or touches the live world, with everything that it can
 * call. {@link BoundaryScan} says what that leaves out. What vanilla still does on the server thread isn't covered, nor
 * the turns of a connection, which run on Netty's event loop and write to vanilla's {@code Connection}: of those only
 * {@link #nothingInTheJarIsSynchronized} holds.
 */
final class TurnBoundaryTest {
    private static final String ROOT = "com/synsenetwork/vanadium/";

    private final CompiledClasses classes;

    TurnBoundaryTest() throws IOException {
        this.classes = CompiledClasses.ofJar(Path.of(System.getProperty("vanadium.releaseJar")));
    }

    private MethodId turnRun() {
        return this.classes.declared(ROOT + "turn/Turn", "run").getFirst();
    }

    private List<MethodId> turns() {
        List<MethodId> turns = this.classes.implementations(this.turnRun());
        assertFalse(turns.isEmpty(), "The release has no turns to check");
        return turns;
    }

    private BoundaryScan scan(List<MethodId> roots) {
        return this.scan(roots, Set.of(this.kernel()));
    }

    private MethodId kernel() {
        return this.classes.declared(ROOT + "generation/GenerationTurns$Job", "runKernel").getFirst();
    }

    private BoundaryScan scan(List<MethodId> roots, Set<MethodId> stops) {
        BoundaryScan scan = new BoundaryScan(this.classes, new BoundaryRules(this.classes), stops);
        scan.run(roots);
        return scan;
    }

    private static boolean isInLibrary(Breach breach) {
        String owner = breach.site().owner();
        return !owner.startsWith(ROOT) && !owner.startsWith("net/minecraft/") && !owner.startsWith("com/mojang/");
    }

    /** What libraries do is left to {@link #librariesUnderTheTurnsDoNotWait}, which would hide the rest otherwise. */
    private static void assertKeepsRules(BoundaryScan scan) {
        List<Breach> breaches = new ArrayList<>(scan.breaches());
        breaches.removeIf(TurnBoundaryTest::isInLibrary);
        assertNone(breaches);
    }

    private static void assertNone(List<Breach> breaches) {
        assertTrue(breaches.isEmpty(), () -> {
            StringBuilder report = new StringBuilder("On a worker:");
            for (Breach breach : breaches) {
                report.append("\n  ").append(breach);
            }
            return report.toString();
        });
    }

    private static void assertReaches(BoundaryScan scan, String type, String method) {
        assertTrue(scan.hasReached(ROOT + type, method), "The scan lost its way to " + type + "." + method);
    }

    @Test
    void noTurnWaitsOrTouchesTheLiveWorld() {
        assertKeepsRules(this.scan(this.turns()));
    }

    /**
     * A job holds the JDK's task for its future, which runs Minecraft's kernel. Following Runnable here would also
     * enter the watchdog, the whole worker loop and the network event loop. Only the call to that task may be opaque.
     */
    @Test
    void generationOnlyHandsOffToTheVanillaTask() {
        BoundaryScan generation = this.scan(this.classes.declared(ROOT + "generation/GenerationTurns$Lane", "run"));
        assertEquals(Set.of(this.kernel()), generation.stoppedAt());
        assertReaches(generation, "generation/GenerationTurns", "handOverWaiting");
        assertKeepsRules(generation);

        List<Integer> instructions = new ArrayList<>();
        for (AbstractInsnNode instruction : this.classes.method(this.kernel()).instructions) {
            if (instruction.getOpcode() >= 0) {
                instructions.add(instruction.getOpcode());
            }
            if (instruction instanceof FieldInsnNode field) {
                assertEquals(this.kernel().owner(), field.owner);
                assertEquals("command", field.name);
            }
            if (instruction instanceof MethodInsnNode call) {
                assertEquals("java/lang/Runnable", call.owner);
                assertEquals("run", call.name);
                assertEquals("()V", call.desc);
            }
        }
        assertEquals(List.of(Opcodes.ALOAD, Opcodes.GETFIELD, Opcodes.INVOKEINTERFACE, Opcodes.RETURN), instructions);
    }

    /**
     * Fails for a wait in a library, too, and has no exception for any: a worker that sleeps in a map holds up as many
     * owners as one that sleeps in a turn.
     */
    @Test
    void librariesUnderTheTurnsDoNotWait() {
        List<Breach> breaches = new ArrayList<>(this.scan(this.turns()).breaches());
        breaches.removeIf(breach -> !isInLibrary(breach));
        assertNone(breaches);
    }

    /** Terrain jobs run behind the vanilla future. Check the private parts of ore placement separately. */
    @Test
    void oreProposalsUsePrivateRandomState() {
        List<MethodId> roots = new ArrayList<>();
        roots.addAll(this.classes.declared(ROOT + "decoration/OreRandom",
                "<init>", "decorationSeed", "setFeatureSeed", "next", "nextGaussian"));
        roots.addAll(this.classes.declared(ROOT + "decoration/OreHeight", "sample"));
        roots.addAll(this.classes.declared(ROOT + "decoration/OreVein", "<init>", "forEachIn", "blockSeed"));
        // The visitor reads the destination's unfinished sections. Only the terrain job can reach them.
        MethodId replace = this.classes.declared(ROOT + "decoration/OreDraft", "replace").getFirst();
        BoundaryScan scan = this.scan(roots, Set.of(replace));
        assertEquals(Set.of(replace), scan.stoppedAt());
        assertReaches(scan, "decoration/OreRandom", "setSeed");
        assertNone(scan.breaches());

        // The section type is also used in a live world. Still check the visitor's draws and calls for waits.
        BoundaryScan visitor = this.scan(List.of(replace));
        assertReaches(visitor, "decoration/OreDraft", "terrainAt");
        List<Breach> breaches = new ArrayList<>(visitor.breaches());
        breaches.removeIf(breach -> breach.kind() == Kind.LIVE_WORLD);
        assertNone(breaches);

        BoundaryScan vanilla = this.scan(this.classes.declared("net/minecraft/world/level/levelgen/WorldgenRandom",
                "setFeatureSeed"));
        assertTrue(vanilla.breaches().stream().anyMatch(breach -> breach.kind() == Kind.MONITOR),
                "the scan missed the monitor in Minecraft's random");
    }

    /** A scan that ends at a callback or an interface would find nothing wrong. */
    @Test
    void theScanGetsToWhatTheTurnsAreMadeOf() {
        BoundaryScan mob = this.scan(this.classes.declared(ROOT + "mob/MobTurn", "run"));
        assertReaches(mob, "runtime/RunPolicy", "require");
        assertReaches(mob, "column/PublishedColumns", "read");
        assertReaches(mob, "column/CaptureRequests", "request");
        assertReaches(mob, "terrain/MotionSolver", "solve");
        assertReaches(mob, "mob/MobContacts", "pull");
        assertReaches(mob, "mob/MobCells", "stage");
        assertReaches(mob, "mob/MobCells", "forgetEmpty");
        assertReaches(mob, "mob/PathSearch", "begin");
        assertReaches(mob, "mob/PathSearch", "resume");
        assertReaches(mob, "mob/MobPursuit", "advance");
        assertReaches(mob, "mob/MobNavigation", "redirect");
        assertReaches(mob, "mob/ProjectionSurvey", "survey");
        assertReaches(mob, "mob/Prey", "isWithin");
        assertReaches(mob, "publication/Publisher", "publish");
        assertReaches(mob, "turn/TurnHandle", "schedule");

        BoundaryScan pickups = this.scan(this.classes.declared(ROOT + "pickup/PlayerPickups", "run"));
        assertReaches(pickups, "inventory/Pickup", "stage");
        assertReaches(pickups, "inventory/SlotFill", "merge");
        assertReaches(pickups, "publication/Publisher", "publish");

        BoundaryScan merge = this.scan(this.classes.declared(ROOT + "merging/MergeTurn", "run"));
        assertReaches(merge, "merging/MergeCells", "around");
        assertReaches(merge, "merging/MergeItem", "takes");
        assertReaches(merge, "publication/Publisher", "publish");

        BoundaryScan drop = this.scan(this.classes.declared(ROOT + "drop/DropTurn", "run"));
        assertReaches(drop, "drop/DropMotion", "advance");
        assertReaches(drop, "drop/DropGround", "survey");
        assertReaches(drop, "terrain/MotionSolver", "solve");
        assertReaches(drop, "publication/Publisher", "publish");

        BoundaryScan orb = this.scan(this.classes.declared(ROOT + "orb/OrbTurn", "run"));
        assertReaches(orb, "orb/OrbMotion", "advance");
        assertReaches(orb, "orb/OrbTargets", "choose");
        assertReaches(orb, "drop/DropGround", "survey");
        assertReaches(orb, "terrain/MotionSolver", "solve");
        assertReaches(orb, "publication/Publisher", "publish");

        BoundaryScan fall = this.scan(this.classes.declared(ROOT + "falling/FallTurn", "run"));
        assertReaches(fall, "falling/FallMotion", "advance");
        assertReaches(fall, "terrain/MotionSolver", "solve");
        assertReaches(fall, "publication/Publisher", "publish");

        BoundaryScan hopper = this.scan(this.classes.declared(ROOT + "machine/HopperTurn", "run"));
        assertReaches(hopper, "inventory/HopperTransfer", "move");
        assertReaches(hopper, "publication/Publisher", "publish");

        BoundaryScan furnace = this.scan(this.classes.declared(ROOT + "furnace/FurnaceTurn", "run"));
        assertReaches(furnace, "furnace/FurnaceState", "next");
        assertReaches(furnace, "publication/Publisher", "publish");

        BoundaryScan player = this.scan(this.classes.declared(ROOT + "player/PlayerMoves", "run"));
        assertReaches(player, "player/MoveSolver", "solve");
        assertReaches(player, "terrain/MotionSolver", "solve");
        assertReaches(player, "action/ReadySession", "announce");
        assertReaches(player, "action/ReadyActions", "add");

        BoundaryScan breaks = this.scan(this.classes.declared(ROOT + "action/BreakTurn", "run"));
        assertReaches(breaks, "action/BreakTurn", "answer");
        assertReaches(breaks, "publication/Publisher", "publish");
        assertReaches(breaks, "action/ReadySession", "announce");
        assertReaches(breaks, "action/ReadyActions", "add");

        BoundaryScan due = this.scan(this.classes.declared(ROOT + "due/DueRun", "run"));
        assertReaches(due, "due/DueRun", "inOrder");

        BoundaryScan draw = this.scan(this.classes.declared(ROOT + "randomtick/DrawTurn", "run"));
        assertReaches(draw, "randomtick/TickDraw", "draw");

        BoundaryScan redstone = this.scan(this.classes.declared(ROOT + "redstone/CircuitTurn", "run"));
        assertReaches(redstone, "redstone/WireCircuit", "solve");

        BoundaryScan fluid = this.scan(this.classes.declared(ROOT + "fluid/FlowTurn", "run"));
        assertReaches(fluid, "fluid/FlowSolver", "solve");
        assertReaches(fluid, "fluid/FluidMaterials", "areClosed");
        assertReaches(fluid, "column/PublishedColumns", "read");
        assertReaches(fluid, "column/CaptureRequests", "request");

        BoundaryScan travel = this.scan(this.classes.declared(ROOT + "travel/SiteTurn", "run"));
        assertReaches(travel, "travel/SiteSearch", "find");
        assertReaches(travel, "travel/SiteTerrain", "isGround");
        assertReaches(travel, "travel/SiteTerrain", "isObstacle");

        BoundaryScan spawning = this.scan(this.classes.declared(ROOT + "spawning/CountTurn", "run"));
        assertReaches(spawning, "spawning/PlayerCaps", "countNext");
        assertReaches(spawning, "spawning/PlayerCaps", "noteRoom");
        assertReaches(spawning, "spawning/ChargeField", "of");

        BoundaryScan scouts = this.scan(this.classes.declared(ROOT + "spawning/AreaScout", "run"));
        assertReaches(scouts, "spawning/PackSearch", "search");
        assertReaches(scouts, "column/CaptureRequests", "request");

        BoundaryScan combat = this.scan(this.classes.declared(ROOT + "combat/AttackerTurn", "run"));
        assertReaches(combat, "combat/MeleeRules", "decide");
        assertReaches(combat, "publication/Publisher", "publish");

        BoundaryScan menu = this.scan(this.classes.declared(ROOT + "menu/ViewerTurn", "run"));
        assertReaches(menu, "menu/ClickRules", "apply");
        assertReaches(menu, "publication/Publisher", "publish");

        BoundaryScan trade = this.scan(this.classes.declared(ROOT + "trade/TraderTurn", "run"));
        assertReaches(trade, "trade/TradeRules", "decide");
        assertReaches(trade, "publication/Publisher", "publish");

        BoundaryScan biomes = this.scan(this.classes.declared(ROOT + "locate/BiomeSearch", "run"));
        assertReaches(biomes, "locate/BiomeScan", "advance");
        assertFalse(biomes.hasReached(ROOT + "locate/LocateRequests", "visitAll"));
        assertFalse(biomes.hasReached(ROOT + "locate/PoiScan", "advance"));

        BoundaryScan demand = this.scan(this.classes.declared(ROOT + "demand/DemandTurn", "run"));
        assertReaches(demand, "demand/DemandRequest", "plan");

        BoundaryScan streaming = this.scan(this.classes.declared(ROOT + "streaming/ChunkTurn", "run"));
        assertReaches(streaming, "streaming/RecordedSections", "encode");

        BoundaryScan blast = this.scan(this.classes.declared(ROOT + "blast/BlastTurn", "run"));
        assertReaches(blast, "blast/BlastRays", "trace");
        assertReaches(blast, "column/CaptureRequests", "request");

        BoundaryScan arrow = this.scan(this.classes.declared(ROOT + "projectile/ArrowFlight", "run"));
        assertReaches(arrow, "projectile/ArrowPaths", "trace");
        assertReaches(arrow, "column/PublishedColumns", "read");

        BoundaryScan boat = this.scan(this.classes.declared(ROOT + "vehicle/VehicleTurn", "run"));
        assertReaches(boat, "vehicle/BoatMotion", "advance");
        assertReaches(boat, "publication/Publisher", "publish");
        assertFalse(boat.hasReached(ROOT + "vehicle/PublishedVehicles", "move"));

        BoundaryScan poi = this.scan(this.classes.declared(ROOT + "poi/PoiProbe", "run"));
        assertReaches(poi, "poi/WalkSearch", "advance");
        assertReaches(poi, "poi/WalkSteps", "neighbours");

        BoundaryScan walk = this.scan(this.classes.declared(ROOT + "poi/WalkTurn", "run"));
        assertReaches(walk, "poi/WalkSearch", "advance");
        assertReaches(walk, "poi/WalkSteps", "neighbours");
        assertFalse(walk.hasReached(ROOT + "poi/VillagerWalks", "take"));

        BoundaryScan light = this.scan(this.classes.declared(ROOT + "light/LightTurns$Lane", "run"));
        assertReaches(light, "light/LightSolver", "solveBlock");
        assertReaches(light, "light/LightSolver", "solveSky");
        assertReaches(light, "light/LightSolver", "seedSky");
        assertReaches(light, "light/LightSolver", "spread");
        assertReaches(light, "light/LightMaterials", "occludes");
    }

    /** Also what no turn uses yet. */
    @Test
    void publishingNeverWaits() {
        List<MethodId> roots = new ArrayList<>();
        roots.addAll(this.classes.declared(ROOT + "publication/Plan", "require", "draft", "update", "create", "retire",
                "isCurrent", "conflict", "clear"));
        roots.addAll(this.classes.declared(ROOT + "publication/Publisher", "publish"));
        roots.addAll(this.classes.declared(ROOT + "publication/Slots", "slot", "forget", "find"));
        roots.addAll(this.classes.declared(ROOT + "publication/Slot", "observe"));

        BoundaryScan scan = this.scan(roots);
        assertReaches(scan, "publication/Claim", "tryInstall");
        assertReaches(scan, "publication/DirtyTable", "record");
        assertReaches(scan, "publication/SaveCuts$Cut", "checkDrained");
        assertKeepsRules(scan);
    }

    @Test
    void signalsAndTimersNeverWait() {
        List<MethodId> roots = new ArrayList<>();
        roots.addAll(this.classes.declared(ROOT + "turn/TurnHandle", "signal", "schedule", "scheduleSlot", "retire"));
        roots.addAll(this.classes.declared(ROOT + "turn/TurnPool", "admit", "signalAll"));
        roots.addAll(this.classes.declared(ROOT + "turn/TurnClock", "slot", "nanosUntil"));

        BoundaryScan scan = this.scan(roots);
        assertReaches(scan, "turn/WorkerParking", "wake");
        assertKeepsRules(scan);
    }

    @Test
    void motionNeedsNothingButCapturedTerrain() {
        List<MethodId> roots = new ArrayList<>();
        roots.addAll(this.classes.declared(ROOT + "terrain/MotionSolver", "solve"));
        roots.addAll(this.classes.declared(ROOT + "terrain/TerrainSection", "air", "block", "stateId",
                "isCollisionFree"));
        roots.addAll(this.classes.declared(ROOT + "mob/MobMotion", "advance"));

        BoundaryScan scan = this.scan(roots);
        assertReaches(scan, "terrain/CollisionShape", "clip");
        assertReaches(scan, "mob/GroundTable", "isSupported");
        assertKeepsRules(scan);
    }

    @Test
    void inventoryTransactionsKeepToPublishedSlots() {
        List<MethodId> roots = new ArrayList<>();
        roots.addAll(this.classes.declared(ROOT + "inventory/Pickup", "stage"));
        roots.addAll(this.classes.declared(ROOT + "inventory/HopperTransfer", "push", "pull", "collect"));

        BoundaryScan scan = this.scan(roots);
        assertReaches(scan, "inventory/PlayerInventory", "insert");
        assertReaches(scan, "inventory/HeldSlots", "with");
        assertReaches(scan, "inventory/DropTouch", "touches");
        assertKeepsRules(scan);
    }

    /** Between two turns a worker may sleep, but only where signals and timers can wake it. */
    @Test
    void aWorkerWithoutATurnSleepsNowhereButInItsPark() {
        // A failed turn ends the server, so its report may log and ask the server to stop.
        MethodId failure = this.classes.declared(ROOT + "turn/TurnPool", "reportFailure").getFirst();
        Set<MethodId> stops = Set.of(this.turnRun(), failure);
        BoundaryScan scan = this.scan(this.classes.declared(ROOT + "turn/TurnWorker", "run"), stops);
        assertEquals(stops, scan.stoppedAt(), "The worker doesn't run turns or report failures where it did");

        List<Breach> breaches = new ArrayList<>(scan.breaches());
        boolean parks = breaches.removeIf(breach -> breach.kind() == Kind.BLOCKING
                && breach.site().owner().equals(ROOT + "turn/WorkerParking")
                && breach.detail().contains("LockSupport.park"));
        assertTrue(parks, "The worker never sleeps, or the scan doesn't see it");
        assertNone(breaches);
    }

    /** The same rules, applied to real code that is the server thread's. */
    @Test
    void theHostsSideOfSharedClassesWouldNotPass() {
        for (MethodId host : List.of(
                this.classes.declared(ROOT + "column/ColumnDirectory", "pump").getFirst(),
                this.classes.declared(ROOT + "terrain/TerrainSection", "capture").getFirst(),
                this.classes.declared(ROOT + "mob/MobTurns", "tick").getFirst(),
                this.classes.declared(ROOT + "merging/LiveItems", "capture").getFirst(),
                this.classes.declared(ROOT + "spawning/SpawnCounts", "createState").getFirst(),
                this.classes.declared(ROOT + "inventory/HeldStack", "toItemStack").getFirst())) {
            boolean live = false;
            for (Breach breach : this.scan(List.of(host)).breaches()) {
                live |= breach.kind() == Kind.LIVE_WORLD;
            }
            assertTrue(live, () -> host + " uses the live world, which the scan doesn't see");
        }
    }

    /** Also where no turn gets: a lock that the host holds would be one that a worker meets sooner or later. */
    @Test
    void nothingInTheJarIsSynchronized() {
        List<String> found = new ArrayList<>();
        for (ClassNode node : this.classes.checked()) {
            for (MethodNode method : node.methods) {
                boolean locks = (method.access & Opcodes.ACC_SYNCHRONIZED) != 0;
                for (AbstractInsnNode instruction : method.instructions) {
                    locks |= instruction.getOpcode() == Opcodes.MONITORENTER;
                }
                if (locks) {
                    found.add(new MethodId(node.name, method.name, method.desc).toString());
                }
            }
        }
        assertTrue(found.isEmpty(), () -> "Synchronized: " + found);
    }
}
