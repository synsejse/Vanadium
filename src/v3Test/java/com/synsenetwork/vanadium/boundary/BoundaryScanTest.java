package com.synsenetwork.vanadium.boundary;

import com.synsenetwork.vanadium.boundary.BoundaryRules.Kind;
import com.synsenetwork.vanadium.boundary.BoundaryScan.Breach;
import com.synsenetwork.vanadium.turn.Turn;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Whether a {@link BoundaryScan} finds what it is there to find, in turns that were written to break the rules. */
final class BoundaryScanTest {
    /** Scans the turns in these classes, which are the only checked ones. */
    private static List<Breach> scan(Class<?>... types) {
        CompiledClasses classes = CompiledClasses.of(types);
        List<MethodId> turns = classes.implementations(
                classes.declared(Type.getInternalName(Turn.class), "run").getFirst());
        assertFalse(turns.isEmpty(), "The fixture has no turn");

        BoundaryScan scan = new BoundaryScan(classes, new BoundaryRules(classes), Set.of());
        scan.run(turns);
        return scan.breaches();
    }

    /**
     * Checks that one breach is of this kind, and says which method does what.
     *
     * @param site   the method that breaks the rule
     * @param detail a part of what the breach says of it
     */
    private static void assertFinds(List<Breach> breaches, Kind kind, Class<?> owner, String site, String detail) {
        boolean found = false;
        for (Breach breach : breaches) {
            found |= breach.kind() == kind && breach.site().owner().equals(Type.getInternalName(owner))
                    && breach.site().name().startsWith(site) && breach.toString().contains(detail);
        }
        assertTrue(found, () -> kind + " in " + owner.getSimpleName() + "." + site + " was not found, only "
                + breaches);
    }

    @Test
    void findsASleepBehindTwoCallsAndSaysHowItGotThere() {
        List<Breach> breaches = scan(BoundaryFixtures.SleepsInAHelper.class);
        assertFinds(breaches, Kind.BLOCKING, BoundaryFixtures.Pause.class, "pause", "LockSupport.parkNanos");

        String turn = BoundaryFixtures.SleepsInAHelper.class.getName();
        assertEquals(1, breaches.size(), breaches.toString());
        assertEquals(turn + ".run > " + turn + ".prepare > " + BoundaryFixtures.Pause.class.getName() + ".pause",
                breaches.getFirst().path());
        assertTrue(breaches.getFirst().line() > 0, "The breach has no line");
    }

    @Test
    void findsEveryKindOfLock() {
        assertFinds(scan(BoundaryFixtures.LocksAMethod.class), Kind.MONITOR,
                BoundaryFixtures.LocksAMethod.class, "count", "is synchronized");
        assertFinds(scan(BoundaryFixtures.LocksABlock.class), Kind.MONITOR,
                BoundaryFixtures.LocksABlock.class, "run", "synchronized block");
        assertFinds(scan(BoundaryFixtures.TakesALock.class), Kind.BLOCKING,
                BoundaryFixtures.TakesALock.class, "run", "ReentrantLock.lock");
        assertFinds(scan(BoundaryFixtures.CallsASynchronizedLibrary.class), Kind.MONITOR,
                BoundaryFixtures.CallsASynchronizedLibrary.class, "run", "java.util.Vector.add");
    }

    @Test
    void findsFilesAndStaticState() {
        assertFinds(scan(BoundaryFixtures.ReadsAFile.class), Kind.BLOCKING,
                BoundaryFixtures.ReadsAFile.class, "run", "Files.exists");
        assertFinds(scan(BoundaryFixtures.WritesAStaticField.class), Kind.STATIC_STATE,
                BoundaryFixtures.WritesAStaticField.class, "run", "turns");
    }

    @Test
    void followsLambdasThatTheTurnMakesOrWasGiven() {
        assertFinds(scan(BoundaryFixtures.WaitsInALambda.class), Kind.BLOCKING,
                BoundaryFixtures.WaitsInALambda.class, "lambda$run$", "CompletableFuture.join");
        assertFinds(scan(BoundaryFixtures.CallsBackIntoAWait.class), Kind.BLOCKING,
                BoundaryFixtures.CallsBackIntoAWait.class, "lambda$of$", "CountDownLatch.await");
    }

    /** Otherwise one callback of the host's would spoil all turns that have any. */
    @Test
    void tellsCallbacksApartByWhatTheyTake() {
        List<Breach> breaches = scan(BoundaryFixtures.CallsAnotherPredicate.class);
        assertTrue(breaches.isEmpty(), breaches.toString());
    }

    @Test
    void findsTurnsThatAreInheritedOrLambdas() {
        assertFinds(scan(BoundaryFixtures.InheritsItsTurn.class, BoundaryFixtures.SleepingTurn.class), Kind.BLOCKING,
                BoundaryFixtures.SleepingTurn.class, "run", "parkNanos");
        assertFinds(scan(BoundaryFixtures.MakesATurn.class), Kind.BLOCKING,
                BoundaryFixtures.MakesATurn.class, "lambda$create$", "parkNanos");
    }

    @Test
    void findsTheLiveWorldHoweverTheTurnGetsToIt() {
        assertFinds(scan(BoundaryFixtures.ReadsTheLevel.class), Kind.LIVE_WORLD,
                BoundaryFixtures.ReadsTheLevel.class, "run", "ServerLevel.getBlockState");
        assertFinds(scan(BoundaryFixtures.ReadsTheLevelThroughAnInterface.class, BoundaryFixtures.LiveTerrain.class),
                Kind.LIVE_WORLD, BoundaryFixtures.LiveTerrain.class, "isAir", "ServerLevel.getBlockState");
        assertFinds(scan(BoundaryFixtures.AsksTheLevelByMethodReference.class), Kind.LIVE_WORLD,
                BoundaryFixtures.AsksTheLevelByMethodReference.class, "run", "getGameTime");

        List<Breach> moves = scan(BoundaryFixtures.MovesAnEntity.class);
        assertFinds(moves, Kind.LIVE_WORLD, BoundaryFixtures.MovesAnEntity.class, "run", "casts to");
        assertFinds(moves, Kind.LIVE_WORLD, BoundaryFixtures.MovesAnEntity.class, "run", "Entity.setPos");
    }

    @Test
    void leavesAloneWhatOnlyTheHostCalls() {
        List<Breach> breaches = scan(BoundaryFixtures.KeepsToItself.class);
        assertTrue(breaches.isEmpty(), breaches.toString());
    }
}
