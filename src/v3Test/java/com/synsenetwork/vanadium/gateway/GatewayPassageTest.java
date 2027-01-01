package com.synsenetwork.vanadium.gateway;

import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, which loads chunks as late as it wants to. */
final class GatewayPassageTest {
    private static final BlockPos GATEWAY = new BlockPos(-96, 75, 0);
    private static final ChunkPos FIRST = new ChunkPos(-64, 0);

    private static final class Load implements ChunkLoad {
        private final ChunkPos center;
        private final int radius;
        private Future.State state = Future.State.RUNNING;
        private boolean closed;

        private Load(ChunkPos center, int radius) {
            this.center = center;
            this.radius = radius;
        }

        @Override
        public Future.State state() {
            assertFalse(this.closed, "asked for chunks that are gone");
            return this.state;
        }

        @Override
        public void close() {
            this.closed = true;
        }
    }

    private static final class Host implements GatewayHost {
        private final List<Load> loads = new ArrayList<>();
        private @Nullable BlockPos exit;
        private boolean isBroken;
        private int created;

        @Override
        public BlockPos pos() {
            return GATEWAY;
        }

        @Override
        public @Nullable BlockPos exit() {
            return this.exit;
        }

        @Override
        public ChunkLoad load(ChunkPos center, int radius) {
            Load load = new Load(center, radius);
            this.loads.add(load);
            return load;
        }

        /** Only the first chunk of the scan and those behind it have blocks. */
        @Override
        public boolean isEmpty(ChunkPos chunk) {
            this.checkLoaded(chunk, 0);
            return chunk.x() > FIRST.x();
        }

        @Override
        public void createExit(Vec3 place) {
            this.checkLoaded(FIRST, GatewayPassage.CREATION_RADIUS);
            this.created++;
            if (this.isBroken) {
                throw new IllegalStateException("half an exit");
            }
            this.exit = BlockPos.containing(place.x, 70, place.z);
        }

        private void checkLoaded(ChunkPos center, int radius) {
            Load last = this.loads.getLast();
            assertEquals(center, last.center);
            assertEquals(radius, last.radius);
            assertTrue(last.state == Future.State.SUCCESS && !last.closed, "the chunks aren't there");
        }

        private long open() {
            return this.loads.stream().filter(load -> !load.closed).count();
        }
    }

    private final Host host = new Host();
    private final GatewayPassage passage = new GatewayPassage(this.host);

    /** Loads what the passage waits for, which is one place at a time. */
    private void arrive() {
        assertEquals(1, this.host.open());
        this.host.loads.getLast().state = Future.State.SUCCESS;
    }

    /** Until the surroundings of the new exit are asked for. */
    private void finishScan() {
        this.passage.state();
        while (this.host.loads.getLast().radius != GatewayPassage.CREATION_RADIUS) {
            this.arrive();
            assertEquals(Future.State.RUNNING, this.passage.state());
        }
    }

    @Test
    void nothingIsLoadedBeforeSomebodyAsks() {
        this.passage.close();
        assertTrue(this.host.loads.isEmpty());
    }

    @Test
    void aMissingChunkHoldsTheScanWithoutAnotherTicket() {
        for (int i = 0; i < 3; i++) {
            assertEquals(Future.State.RUNNING, this.passage.state());
        }
        assertEquals(1, this.host.loads.size());
        assertEquals(FIRST, this.host.loads.getFirst().center);
        assertEquals(0, this.host.loads.getFirst().radius);
    }

    @Test
    void theExitIsBuiltOnceAndItsSurroundingsLoaded() {
        this.finishScan();
        assertEquals(0, this.host.created);
        this.arrive();
        assertEquals(Future.State.RUNNING, this.passage.state());
        assertEquals(1, this.host.created);

        assertEquals(Future.State.RUNNING, this.passage.state());
        assertEquals(GatewayPassage.ARRIVAL_RADIUS, this.host.loads.getLast().radius);
        this.arrive();
        assertEquals(Future.State.SUCCESS, this.passage.state());
        assertEquals(Future.State.SUCCESS, this.passage.state());
        assertEquals(1, this.host.created);

        this.passage.close();
        assertEquals(0, this.host.open());
    }

    @Test
    void givingUpLeavesNoExitAndNoTickets() {
        this.finishScan();
        this.passage.close();
        this.passage.close();
        assertEquals(0, this.host.open());
        assertEquals(0, this.host.created);
    }

    @Test
    void aKnownExitNeedsNoScan() {
        this.host.exit = new BlockPos(-1, 60, -17);
        assertEquals(Future.State.RUNNING, this.passage.state());
        this.arrive();
        assertEquals(Future.State.SUCCESS, this.passage.state());
        assertEquals(1, this.host.loads.size());
        assertEquals(new ChunkPos(-1, -2), this.host.loads.getFirst().center);
    }

    @Test
    void anotherExitIsLoadedBeforeAnybodyLeaves() {
        this.host.exit = new BlockPos(0, 60, 0);
        this.passage.state();
        this.arrive();
        assertEquals(Future.State.SUCCESS, this.passage.state());

        this.host.exit = new BlockPos(800, 60, 0);
        assertEquals(Future.State.RUNNING, this.passage.state());
        assertEquals(1, this.host.open());
        assertEquals(new ChunkPos(50, 0), this.host.loads.getLast().center);
    }

    @Test
    void chunksThatCannotBeLoadedFailThePassage() {
        this.passage.state();
        this.host.loads.getLast().state = Future.State.FAILED;
        assertEquals(Future.State.FAILED, this.passage.state());
        assertEquals(0, this.host.created);
    }

    @Test
    void aFailedExitIsNotBuiltAgainForTheOthers() {
        this.host.isBroken = true;
        this.finishScan();
        this.arrive();
        assertThrows(IllegalStateException.class, this.passage::state);
        assertEquals(Future.State.FAILED, this.passage.state());
        assertEquals(1, this.host.created);
    }
}
