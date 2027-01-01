package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.travel.Journey.Stage;
import com.synsenetwork.vanadium.turn.TurnPool;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the travellers. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class JourneysTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final int WORKERS = 2;
    private static final int CAPACITY = 1024;
    private static final int FLOOR_Y = 63;
    private static final BlockPos EXIT = new BlockPos(-128, FLOOR_Y + 1, -129);
    private static final BlockPos FAR_EXIT = EXIT.west(1000);

    private static final class Load implements ChunkLoad {
        private final BlockPos center;
        private final Future.State state;
        private boolean closed;

        private Load(BlockPos center, Future.State state) {
            this.center = center;
            this.state = state;
        }

        @Override
        public Future.State state() {
            return this.state;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    /** Flat ground everywhere. */
    private static final class Arrivals implements ArrivalHost {
        private final List<Load> loads = new ArrayList<>();
        private final Set<BlockPos> portals = new HashSet<>();

        /** What the points of interest say, without a block. */
        private final Set<BlockPos> ghosts = new HashSet<>();
        private final Set<BlockPos> stuck = new HashSet<>();
        private final Set<BlockPos> broken = new HashSet<>();
        private boolean unchanged = true;
        private boolean inReach = true;
        private int captures;

        @Override
        public ChunkLoad loadReach(BlockPos exit) {
            return this.load(exit);
        }

        @Override
        public ChunkLoad loadSurroundings(BlockPos center) {
            return this.load(center);
        }

        private Load load(BlockPos center) {
            Future.State state = this.stuck.contains(center) ? Future.State.RUNNING : Future.State.SUCCESS;
            Load load = new Load(center, this.broken.contains(center) ? Future.State.FAILED : state);
            this.loads.add(load);
            return load;
        }

        @Override
        public @Nullable BlockPos closestPortal(BlockPos exit, Set<BlockPos> refused) {
            for (Set<BlockPos> known : List.of(this.ghosts, this.portals)) {
                for (BlockPos portal : known) {
                    if (!refused.contains(portal)) {
                        return portal;
                    }
                }
            }
            return null;
        }

        @Override
        public boolean isPortal(BlockPos pos) {
            return this.portals.contains(pos);
        }

        @Override
        public boolean isInReach(BlockPos exit) {
            return this.inReach;
        }

        @Override
        public SiteCapture capture(BlockPos exit) {
            this.captures++;
            return () -> flat(exit);
        }

        @Override
        public boolean isUnchanged(PortalSite site, SiteTerrain terrain) {
            return this.unchanged;
        }

        private long open() {
            return this.loads.stream().filter(load -> !load.closed).count();
        }
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final TurnPool pool = new TurnPool(WORKERS, CAPACITY, 1, (_, thrown) -> this.failure.set(thrown));
    private final Arrivals arrivals = new Arrivals();
    private final Set<String> gone = new HashSet<>();
    private final Set<String> frozen = new HashSet<>();
    private final CountDownLatch held = new CountDownLatch(1);
    private final CountDownLatch release = new CountDownLatch(1);
    private TravelGate gate = TravelGate.OPEN;
    private final Journeys<String> journeys = new Journeys<>(this.arrivals, this.pool, () -> this.gate,
            traveller -> !this.gone.contains(traveller), this.frozen::contains);

    @AfterEach
    void close() {
        this.release.countDown();
        this.journeys.close();
        this.pool.close();
        assertNull(this.failure.get());
        assertEquals(0, this.arrivals.open(), "chunks stay loaded");
    }

    private static SiteTerrain flat(BlockPos exit) {
        SiteTerrain.Builder terrain =
                new SiteTerrain.Builder(exit, 0, 127, new SiteBounds(-10_000, -10_000, 10_000, 10_000));
        int radius = SiteTerrain.RADIUS;
        for (BlockPos pos : BlockPos.betweenClosed(exit.offset(-radius, 0, -radius), exit.offset(radius, 0, radius))) {
            terrain.setBlock(pos.getX(), FLOOR_Y, pos.getZ(), Blocks.STONE.defaultBlockState());
            terrain.setTop(pos.getX(), pos.getZ(), FLOOR_Y + 1);
        }
        return terrain.build();
    }

    private static UUID id(String traveller) {
        return UUID.nameUUIDFromBytes(traveller.getBytes(StandardCharsets.UTF_8));
    }

    private static Departure departure(BlockPos exit) {
        return new Departure(BlockPos.ZERO, Direction.Axis.X, exit, true);
    }

    private Journey begin(String traveller, BlockPos exit) {
        return this.journeys.begin(traveller, id(traveller), departure(exit));
    }

    private Journey resume(String traveller, Departure departure) {
        return this.journeys.resume(traveller, id(traveller), departure);
    }

    /** One in which these are still in the portal. */
    private void tick(String... present) {
        for (String traveller : present) {
            this.journeys.ask(traveller);
        }
        this.journeys.endTick();
    }

    private void awaitReady(Journey journey, String... present) {
        Threads.await(() -> {
            this.tick(present);
            return journey.stage == Stage.READY;
        }, "a journey was not prepared");
    }

    private void hold(String traveller) {
        this.gate = id -> {
            if (id.equals(id(traveller))) {
                this.held.countDown();
                Threads.await(this.release);
            }
        };
    }

    @Test
    void aHeldSearchDelaysNobodyAndThenTakesTheOthersPortal() {
        this.hold("slow");
        Journey slow = this.begin("slow", EXIT);
        this.tick("slow");
        Threads.await(this.held);

        Journey quick = this.begin("quick", EXIT);
        this.awaitReady(quick, "slow", "quick");
        assertEquals(Stage.SEARCHING, slow.stage);
        assertTrue(this.journeys.confirm(quick));
        assertFalse(this.journeys.confirm(slow));
        this.arrivals.portals.add(EXIT);
        this.journeys.portalBuilt();
        this.journeys.depart("quick");

        // Its own search is still held, and doesn't matter any more.
        this.tick("slow");
        assertEquals(Stage.READY, slow.stage);
        assertEquals(EXIT, slow.portal);
        assertTrue(this.journeys.confirm(slow));
        this.journeys.depart("slow");
        assertEquals(new TravelProgress(0, 2, 1, 0, 0), this.journeys.progress());
    }

    @Test
    void chunksThatDoNotComeHoldUpNobodyElse() {
        this.arrivals.stuck.add(EXIT);
        Journey stuck = this.begin("stuck", EXIT);
        Journey other = this.begin("other", FAR_EXIT);
        this.awaitReady(other, "stuck", "other");
        assertEquals(Stage.LOOKING, stuck.stage);
        assertTrue(this.journeys.confirm(other));
    }

    @Test
    void whoStaysOutOfThePortalLetsGoOfEverything() {
        this.hold("leaver");
        this.begin("leaver", EXIT);
        this.tick("leaver");
        Threads.await(this.held);
        for (int i = 0; i < Journeys.PATIENCE_TICKS; i++) {
            this.tick();
        }
        assertEquals(1, this.journeys.progress().waiting());

        this.tick();
        assertEquals(new TravelProgress(0, 0, 0, 1, 0), this.journeys.progress());
        assertEquals(0, this.arrivals.open());

        // The result of the old search comes after that of a new journey has begun.
        this.gate = TravelGate.OPEN;
        Journey next = this.begin("leaver", FAR_EXIT);
        this.awaitReady(next, "leaver");
        this.release.countDown();
        assertEquals(FAR_EXIT, next.search.turn().site().corner());
    }

    @Test
    void whoDiesOrDisconnectsIsForgottenAtOnce() {
        this.arrivals.stuck.add(EXIT);
        this.begin("gone", EXIT);
        this.tick("gone");
        assertEquals(1, this.arrivals.open());
        this.gone.add("gone");
        this.tick("gone");
        assertEquals(new TravelProgress(0, 0, 0, 1, 0), this.journeys.progress());
        assertEquals(0, this.arrivals.open());
    }

    @Test
    void aFrozenTravellerKeepsItsJourney() {
        Journey journey = this.begin("frozen", EXIT);
        this.frozen.add("frozen");
        for (int i = 0; i < 3 * Journeys.PATIENCE_TICKS; i++) {
            this.tick();
        }
        assertSame(journey, this.journeys.ask("frozen"));
        this.awaitReady(journey);
    }

    @Test
    void aPortalThatIsNoneIsNotTakenAgain() {
        this.arrivals.ghosts.add(FAR_EXIT);
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        assertEquals(FAR_EXIT, journey.portal);
        assertFalse(this.journeys.confirm(journey));

        this.awaitReady(journey, "traveller");
        assertNull(journey.portal);
        assertTrue(this.journeys.confirm(journey));
    }

    @Test
    void aPortalBuiltBySomebodyElseIsTakenInsteadOfTheSite() {
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        this.arrivals.portals.add(FAR_EXIT);
        assertFalse(this.journeys.confirm(journey));
        this.awaitReady(journey, "traveller");
        assertEquals(FAR_EXIT, journey.portal);
        assertNull(journey.search);
    }

    @Test
    void changedTerrainIsCopiedAgain() {
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        this.arrivals.unchanged = false;
        assertFalse(this.journeys.confirm(journey));
        assertEquals(Stage.CAPTURING, journey.stage);

        this.arrivals.unchanged = true;
        this.awaitReady(journey, "traveller");
        assertEquals(2, this.arrivals.captures);
        assertTrue(this.journeys.confirm(journey));
    }

    @Test
    void aPortalThatIsBuiltWhereNoneWasIsTaken() {
        this.arrivals.ghosts.add(FAR_EXIT);
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        assertFalse(this.journeys.confirm(journey));
        this.awaitReady(journey, "traveller");
        assertNull(journey.portal);

        this.arrivals.portals.add(FAR_EXIT);
        assertFalse(this.journeys.confirm(journey));
        this.awaitReady(journey, "traveller");
        assertEquals(FAR_EXIT, journey.portal);
        assertTrue(this.journeys.confirm(journey));
    }

    @Test
    void aPortalBuiltFarAwayDoesNotInterruptASearch() {
        this.hold("slow");
        Journey slow = this.begin("slow", EXIT);
        this.tick("slow");
        Threads.await(this.held);
        SiteTurn search = slow.search.turn();

        this.journeys.portalBuilt();
        this.tick("slow");
        assertSame(search, slow.search.turn());
        assertEquals(1, this.arrivals.captures);
        this.release.countDown();
        this.awaitReady(slow, "slow");
        assertSame(search, slow.search.turn());
    }

    @Test
    void aStepWithinThePortalKeepsTheJourneyAndAnotherDepartureDoesNot() {
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        assertSame(journey, this.resume("traveller", departure(EXIT.east())));

        Journey turned = this.resume("traveller", new Departure(BlockPos.ZERO, Direction.Axis.Z, EXIT, true));
        assertNotSame(journey, turned);
        this.awaitReady(turned, "traveller");
        assertEquals(Direction.Axis.Z, turned.search.turn().site().axis());

        // A player who has become a spectator meanwhile.
        Journey spectator = this.resume("traveller", new Departure(BlockPos.ZERO, Direction.Axis.Z, EXIT, false));
        assertNotSame(turned, spectator);
        this.tick("traveller");
        assertEquals(Stage.REFUSED, spectator.stage);
        assertEquals(2, this.journeys.progress().dropped());
    }

    @Test
    void aBorderFarFromTheExitBeginsAnotherJourney() {
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        journey.heldAt = Vec3.ZERO;
        this.arrivals.inReach = false;
        Journey next = this.resume("traveller", departure(FAR_EXIT));
        assertNotSame(journey, next);
        assertEquals(FAR_EXIT, next.departure.exit());
        assertEquals(Vec3.ZERO, next.heldAt, "a move in the same tick would not be noticed");

        // It has to look for a portal first, however far the border moves meanwhile.
        assertSame(next, this.resume("traveller", departure(EXIT)));
        this.arrivals.portals.add(FAR_EXIT);
        this.awaitReady(next, "traveller");
        assertSame(next, this.resume("traveller", departure(EXIT)));
        assertTrue(this.journeys.confirm(next));
    }

    @Test
    void aFailedLoadEndsTheJourney() {
        this.arrivals.broken.add(EXIT);
        Journey journey = this.begin("traveller", EXIT);
        this.tick("traveller");
        assertEquals(Stage.REFUSED, journey.stage);
        assertFalse(this.journeys.confirm(journey));
        assertEquals(1, this.journeys.progress().refused());
        this.journeys.giveUp("traveller");
        this.tick();
        assertEquals(0, this.arrivals.open());
    }

    @Test
    void aSpectatorBuildsNothing() {
        Journey journey = this.journeys.begin("spectator", id("spectator"),
                new Departure(BlockPos.ZERO, Direction.Axis.X, EXIT, false));
        this.tick("spectator");
        assertEquals(Stage.REFUSED, journey.stage);
        assertEquals(0, this.arrivals.captures);
    }

    @Test
    void onlySoManyLoadAtATimeAndTheNextFollows() {
        this.arrivals.stuck.add(EXIT);
        String[] travellers = new String[Journeys.MAX_STARTED + 1];
        for (int i = 0; i < travellers.length; i++) {
            travellers[i] = "traveller " + i;
            this.begin(travellers[i], EXIT);
        }
        this.tick(travellers);
        assertEquals(Journeys.MAX_STARTED, this.arrivals.loads.size());

        this.gone.add(travellers[0]);
        this.tick(travellers);
        assertEquals(Journeys.MAX_STARTED + 1, this.arrivals.loads.size());
        assertEquals(Journeys.MAX_STARTED, this.arrivals.open());
    }

    @Test
    void whatATravellerLeavesBehindStaysLoadedUntilTheTickEnds() {
        Journey journey = this.begin("traveller", EXIT);
        this.awaitReady(journey, "traveller");
        long open = this.arrivals.open();
        assertTrue(open > 0);
        this.journeys.depart("traveller");
        assertNull(this.journeys.ask("traveller"));
        assertEquals(open, this.arrivals.open());
        this.tick();
        assertEquals(0, this.arrivals.open());
    }

    @Test
    void anotherPortalBeginsAnotherJourney() {
        Journey first = this.begin("traveller", EXIT);
        this.awaitReady(first, "traveller");
        assertFalse(first.beginsAt(new Departure(new BlockPos(9, 0, 0), Direction.Axis.X, EXIT, true)));
        assertTrue(first.beginsAt(new Departure(BlockPos.ZERO, Direction.Axis.X, FAR_EXIT, true)));
        first.isPreparation = true;
        assertFalse(first.beginsAt(new Departure(BlockPos.ZERO, Direction.Axis.X, FAR_EXIT, true)));

        Journey second = this.begin("traveller", FAR_EXIT);
        assertNotSame(first, second);
        this.awaitReady(second, "traveller");
        assertTrue(this.arrivals.loads.stream().filter(load -> load.center.equals(EXIT)).allMatch(load -> load.closed));
    }
}
