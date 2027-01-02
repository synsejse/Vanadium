package com.synsenetwork.vanadium.fill;

import com.synsenetwork.vanadium.commands.DirectEdit;
import com.synsenetwork.vanadium.commands.EditArea;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * One {@code /fill} that is done in visits. As in vanilla, it first places all blocks, along x, then y, then z, and
 * only then do they tell their neighbours, in the same order. A visit ends between two positions, never within one.
 * The sender hears of the result once, at the end. Server thread.
 */
final class FillRequest implements DirectEdit {
    static final String COMMAND = "fill";

    /** In one visit, in either phase. Chosen, not measured. */
    static final int MAX_POSITIONS = 1024;

    private enum Phase {
        PLACE, UPDATE, ENDED
    }

    private final BoundingBox region;
    private final EditArea area;
    private final FillHost host;

    /** What is placed next. */
    private final BlockPos.MutableBlockPos next;
    private Phase phase = Phase.PLACE;
    private int changed;

    /** How many of the placed blocks have told their neighbours. */
    private int updated;

    FillRequest(ResourceKey<Level> dimension, BoundingBox region, FillHost host) {
        this.region = region;
        this.area = EditArea.writing(dimension, region);
        this.host = host;
        this.next = new BlockPos.MutableBlockPos(region.minX(), region.minY(), region.minZ());
    }

    @Override
    public String command() {
        return COMMAND;
    }

    @Override
    public EditArea area() {
        return this.area;
    }

    @Override
    public boolean isEnded() {
        return this.phase == Phase.ENDED;
    }

    @Override
    public boolean visit(long budgetNanos) {
        if (!this.host.begin()) {
            this.cancel("its dimension was unloaded");
            return true;
        }

        long start = System.nanoTime();
        for (int visited = 0; visited < MAX_POSITIONS && this.phase != Phase.ENDED; visited++) {
            if (visited > 0 && System.nanoTime() - start >= budgetNanos) {
                return true;
            }
            BlockPos pos = this.phase == Phase.PLACE ? this.next : this.host.placedAt(this.updated);
            if (!this.host.prepare(pos)) {
                return visited > 0;
            }

            if (this.phase == Phase.PLACE) {
                this.placeNext();
            } else {
                this.host.updateNeighbours(this.updated);
                this.updated++;
            }
            if (this.phase == Phase.UPDATE && this.updated == this.host.placedCount()) {
                this.end();
            }
        }
        return true;
    }

    private void placeNext() {
        if (this.host.place(this.next)) {
            this.changed++;
        }

        if (this.next.getX() < this.region.maxX()) {
            this.next.move(1, 0, 0);
        } else if (this.next.getY() < this.region.maxY()) {
            this.next.set(this.region.minX(), this.next.getY() + 1, this.next.getZ());
        } else if (this.next.getZ() < this.region.maxZ()) {
            this.next.set(this.region.minX(), this.region.minY(), this.next.getZ() + 1);
        } else {
            this.phase = Phase.UPDATE;
        }
    }

    private void end() {
        this.phase = Phase.ENDED;
        if (this.changed == 0) {
            this.host.reportUnchanged();
        } else {
            this.host.reportDone(this.changed);
        }
    }

    @Override
    public void cancel(String reason) {
        if (this.phase != Phase.ENDED) {
            this.phase = Phase.ENDED;
            this.host.reportCancelled(this.changed, reason);
        }
    }
}
