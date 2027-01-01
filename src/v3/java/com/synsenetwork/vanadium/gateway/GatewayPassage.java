package com.synsenetwork.vanadium.gateway;

import com.synsenetwork.vanadium.travel.ChunkLoad;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.Future;

/**
 * Prepares the other side of one End gateway for all who wait in it. Without an exit it looks for the place of one,
 * and goes on each time the next chunk is there. Then it loads the surroundings and has the exit built in one go, so
 * whoever gives up before leaves no trace. Once the gateway has an exit, it loads the chunks around that.
 *
 * <p>It keeps the chunks of one place at a time. Nothing of it is saved. Server thread.
 */
final class GatewayPassage implements ChunkLoad {
    /** In chunks around the exit. Vanilla looks for a place to arrive up to 5 blocks away from it. */
    static final int ARRIVAL_RADIUS = 1;

    /**
     * In chunks around the place of the scan. The exit can be 16 blocks outside that chunk or, on a new island, in the
     * first column of the second chunk from it. Its frame and the block updates from that take two blocks more.
     */
    static final int CREATION_RADIUS = 2;

    private record Area(ChunkPos center, int radius, ChunkLoad load) {
    }

    private final GatewayHost host;

    /** Null while the gateway has an exit, and before the first look at it. */
    private @Nullable ExitScan scan;
    private @Nullable Area area;
    private boolean hasFailed;

    GatewayPassage(GatewayHost host) {
        this.host = host;
    }

    /** Takes the next step if its chunks are there. After a success vanilla finds all chunks that it reads. */
    @Override
    public Future.State state() {
        if (this.hasFailed) {
            return Future.State.FAILED;
        }

        BlockPos exit = this.host.exit();
        if (exit != null) {
            this.scan = null;
            return this.load(ChunkPos.containing(exit), ARRIVAL_RADIUS);
        }
        if (this.scan == null) {
            this.scan = new ExitScan(this.host.pos());
        }
        return this.search(this.scan);
    }

    private Future.State search(ExitScan scan) {
        ChunkPos chunk = scan.chunk();
        Future.State state = this.load(chunk, scan.isDone() ? CREATION_RADIUS : 0);
        if (state != Future.State.SUCCESS) {
            return state;
        }

        if (!scan.isDone()) {
            scan.advance(this.host.isEmpty(chunk));
            return Future.State.RUNNING;
        }

        // If this throws, half of it may be there. The others who wait must not build it once more.
        this.hasFailed = true;
        this.host.createExit(scan.place());
        this.hasFailed = false;
        return Future.State.RUNNING;
    }

    /** Lets go of the last place only after it has asked for the next one, which can have chunks in common. */
    private Future.State load(ChunkPos center, int radius) {
        Area old = this.area;
        if (old != null && old.radius == radius && old.center.equals(center)) {
            return old.load.state();
        }

        Area next = new Area(center, radius, this.host.load(center, radius));
        this.area = next;
        if (old != null) {
            old.load.close();
        }
        return next.load.state();
    }

    @Override
    public void close() {
        if (this.area != null) {
            this.area.load.close();
            this.area = null;
        }
    }
}
