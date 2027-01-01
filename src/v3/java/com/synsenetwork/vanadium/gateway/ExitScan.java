package com.synsenetwork.vanadium.gateway;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

/**
 * Vanilla's way to the chunk for a new exit ({@code TheEndGatewayBlockEntity.findExitPortalXZPosTentative}), one chunk
 * at a time. It begins far out in the direction of the gateway, goes back over chunks with blocks, and then out again
 * to the first one that has some. Each direction has a limit. Unless blocks change meanwhile, the scan looks at 17
 * places at most, and at one of them twice.
 */
final class ExitScan {
    /** From the middle of the level, in blocks. */
    private static final double START_DISTANCE = 1024;

    /** In blocks. */
    private static final double STEP = 16;

    /** In each direction. */
    private static final int MAX_STEPS = 16;

    private final Vec3 outwards;
    private Vec3 place;
    private boolean goesOut;
    private boolean isDone;

    /** In the current direction. */
    private int steps;

    ExitScan(BlockPos gateway) {
        this.outwards = new Vec3(gateway.getX(), 0, gateway.getZ()).normalize();
        this.place = this.outwards.scale(START_DISTANCE);
    }

    /** The one to look at next, or the chunk for the exit once the scan is done. */
    ChunkPos chunk() {
        return new ChunkPos(Mth.floor(this.place.x / STEP), Mth.floor(this.place.z / STEP));
    }

    /** In blocks. The height means nothing. */
    Vec3 place() {
        return this.place;
    }

    boolean isDone() {
        return this.isDone;
    }

    /** @param isEmpty whether {@link #chunk} has only air */
    void advance(boolean isEmpty) {
        if (!this.goesOut) {
            if (!isEmpty && this.steps < MAX_STEPS) {
                this.step(-STEP);
                return;
            }
            this.goesOut = true;
            this.steps = 0;
        }

        if (isEmpty && this.steps < MAX_STEPS) {
            this.step(STEP);
        } else {
            this.isDone = true;
        }
    }

    private void step(double blocks) {
        this.place = this.place.add(this.outwards.scale(blocks));
        this.steps++;
    }
}
