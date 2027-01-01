package com.synsenetwork.vanadium.travel;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host, and strings stand for the destinations. */
final class SharedLoadsTest {
    private static final class Load implements ChunkLoad {
        private Future.State state = Future.State.RUNNING;
        private int closed;

        @Override
        public Future.State state() {
            return this.state;
        }

        @Override
        public void close() {
            this.closed++;
        }
    }

    private final List<Load> opened = new ArrayList<>();
    private final SharedLoads<String> loads = new SharedLoads<>(_ -> {
        Load load = new Load();
        this.opened.add(load);
        return load;
    });
    private String destination = "spawn";

    private ChunkLoad share() {
        ChunkLoad share = this.loads.share(() -> this.destination);
        share.state();
        return share;
    }

    @Test
    void nothingIsLoadedBeforeSomebodyAsks() {
        ChunkLoad share = this.loads.share(() -> this.destination);
        assertTrue(this.opened.isEmpty());
        share.close();
        assertTrue(this.opened.isEmpty());
    }

    @Test
    void theLastUserLetsGoOfTheChunks() {
        ChunkLoad first = this.share();
        ChunkLoad second = this.share();
        assertEquals(1, this.opened.size());
        Load load = this.opened.getFirst();
        load.state = Future.State.SUCCESS;
        assertEquals(Future.State.SUCCESS, first.state());
        assertEquals(Future.State.SUCCESS, second.state());

        first.close();
        first.close();
        assertEquals(0, load.closed);
        second.close();
        assertEquals(1, load.closed);
    }

    @Test
    void whoComesAfterTheLastUserLoadsThemAgain() {
        this.share().close();
        ChunkLoad next = this.share();
        assertEquals(2, this.opened.size());
        next.close();
        assertEquals(1, this.opened.getLast().closed);
    }

    @Test
    void anotherDestinationMovesEveryUserOnce() {
        ChunkLoad first = this.share();
        ChunkLoad second = this.share();
        this.destination = "other spawn";
        first.state();
        assertEquals(2, this.opened.size());
        assertEquals(0, this.opened.getFirst().closed);
        second.state();
        assertEquals(2, this.opened.size());
        assertEquals(1, this.opened.getFirst().closed);

        first.close();
        second.close();
        assertEquals(1, this.opened.getLast().closed);
    }

    @Test
    void differentDestinationsAreSharedApart() {
        ChunkLoad spawn = this.loads.share(() -> "spawn");
        ChunkLoad gateway = this.loads.share(() -> "gateway");
        spawn.state();
        gateway.state();
        ChunkLoad late = this.loads.share(() -> "spawn");
        late.state();
        assertEquals(2, this.opened.size());

        spawn.close();
        assertEquals(0, this.opened.getFirst().closed);
        late.close();
        assertEquals(1, this.opened.getFirst().closed);
        assertEquals(0, this.opened.getLast().closed);
        gateway.close();
        assertEquals(1, this.opened.getLast().closed);
    }

    @Test
    void aNewTryDoesNotGetTheFailureOfAnOldOne() {
        ChunkLoad failed = this.share();
        this.opened.getFirst().state = Future.State.FAILED;
        ChunkLoad retry = this.share();
        assertEquals(Future.State.FAILED, failed.state());
        assertEquals(Future.State.RUNNING, retry.state());
        assertEquals(2, this.opened.size());

        failed.close();
        assertEquals(1, this.opened.getFirst().closed);
        assertFalse(this.opened.getLast().closed > 0);
        retry.close();
        assertEquals(1, this.opened.getLast().closed);
    }
}
