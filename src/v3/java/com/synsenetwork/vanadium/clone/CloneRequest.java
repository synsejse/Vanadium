package com.synsenetwork.vanadium.clone;

import com.synsenetwork.vanadium.commands.DirectEdit;
import com.synsenetwork.vanadium.commands.EditArea;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Vec3i;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * One {@code /clone} that is done in visits. The first one copies the whole source, so the result is the source as it
 * was at that moment, and what changes there later is neither missing nor there twice. Then each block of the
 * destination is replaced in one step, with all that belongs to it. Who edits the destination meanwhile keeps the edit
 * if the block was placed already, and loses it otherwise, as with any block that a clone replaces.
 *
 * <p>Vanilla fills the destination with barriers first. Here the old blocks stay until their turn, and no placed block
 * reacts to its neighbours until all are there. So nothing pops off in between and the world is never left with
 * barriers. A visit ends between two positions, never within one. The sender hears of the result once, at the end.
 * Server thread.
 */
final class CloneRequest implements DirectEdit {
    static final String COMMAND = "clone";

    /** In one visit, in any phase. Chosen, not measured. */
    static final int MAX_POSITIONS = 1024;

    private enum Phase {
        CAPTURE, SORT, PLACE, SETTLE, UPDATE, SCHEDULE, ENDED
    }

    private final ResourceKey<Level> dimension;
    private final BoundingBox source;
    private final BoundingBox destination;

    /** Without reactions and updates, as the command's own {@code strict} asks for. */
    private final boolean strict;
    private final CloneHost host;

    private Phase phase = Phase.CAPTURE;

    /** With the source until that is copied. */
    private EditArea area;

    /** Null until the capture, and complete once all positions are sorted. */
    private CloneOrder order;

    /** What is sorted next. */
    private final BlockPos.MutableBlockPos next;

    /** How many positions the current phase has done, or ticks. */
    private int done;
    private int changed;

    /** @param offset from the source to the destination, which don't overlap */
    CloneRequest(ResourceKey<Level> dimension, BoundingBox source, Vec3i offset, boolean strict, CloneHost host) {
        this.dimension = dimension;
        this.source = source;
        this.destination = source.moved(offset.getX(), offset.getY(), offset.getZ());
        this.area = EditArea.copying(dimension, source, dimension, this.destination);
        this.strict = strict;
        this.host = host;
        this.next = new BlockPos.MutableBlockPos(source.minX(), source.minY(), source.minZ());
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

    /** The copy of the source is a visit of its own. */
    @Override
    public boolean visit(long budgetNanos) {
        if (!this.host.begin()) {
            this.cancel("its dimension was unloaded");
            return true;
        }
        if (this.phase == Phase.CAPTURE) {
            return this.capture();
        }

        long start = System.nanoTime();
        for (int visited = 0; visited < MAX_POSITIONS && this.phase != Phase.ENDED; visited++) {
            if (visited > 0 && System.nanoTime() - start >= budgetNanos) {
                return true;
            }
            if (!this.doNext()) {
                return visited > 0;
            }
        }
        return true;
    }

    private boolean capture() {
        if (!this.host.capture()) {
            return false;
        }
        this.area = EditArea.writing(this.dimension, this.destination);
        this.order = new CloneOrder(this.source);
        this.phase = Phase.SORT;
        return true;
    }

    /** Does one position. Returns false if its terrain is missing. */
    private boolean doNext() {
        switch (this.phase) {
            case SORT -> this.sortNext();
            case PLACE -> {
                BlockPos pos = this.order.get(this.done);
                if (!this.host.prepare(pos)) {
                    return false;
                }
                if (this.host.place(pos)) {
                    this.changed++;
                }
                this.done++;
                this.endPhaseAfter(this.order.size(), this.strict ? Phase.SCHEDULE : Phase.SETTLE);
            }
            case SETTLE -> {
                BlockPos pos = this.order.get(this.done);
                if (!this.host.prepare(pos)) {
                    return false;
                }
                this.host.settle(pos, this.order);
                this.done++;
                this.endPhaseAfter(this.order.size(), Phase.UPDATE);
            }
            case UPDATE -> {
                // Backwards, as in vanilla.
                int index = this.order.size() - 1 - this.done;
                BlockPos pos = this.order.get(index);
                if (!this.host.prepare(pos)) {
                    return false;
                }
                this.host.updateNeighbours(index, pos);
                this.done++;
                this.endPhaseAfter(this.order.size(), Phase.SCHEDULE);
            }
            case SCHEDULE -> {
                if (this.done < this.host.tickCount()) {
                    this.host.scheduleTick(this.done);
                    this.done++;
                } else {
                    this.end();
                }
            }
            case CAPTURE, ENDED -> throw new IllegalStateException("no position to do while " + this.phase);
        }
        return true;
    }

    private void sortNext() {
        CloneOrder.Kind kind = this.host.kindOf(this.next);
        if (kind != null) {
            this.order.add(this.next, kind);
        }

        if (this.next.getX() < this.source.maxX()) {
            this.next.move(1, 0, 0);
        } else if (this.next.getY() < this.source.maxY()) {
            this.next.set(this.source.minX(), this.next.getY() + 1, this.next.getZ());
        } else if (this.next.getZ() < this.source.maxZ()) {
            this.next.set(this.source.minX(), this.source.minY(), this.next.getZ() + 1);
        } else {
            // Vanilla copies scheduled ticks even if the filter leaves out every block.
            this.phase = this.order.size() == 0 ? Phase.SCHEDULE : Phase.PLACE;
        }
    }

    private void endPhaseAfter(int count, Phase following) {
        if (this.done == count) {
            this.done = 0;
            this.phase = following;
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

    /**
     * Leaves the world as it is by now and tells the sender. What was placed still gets its scheduled ticks, as a
     * button would stay pressed without one. Does nothing after the end.
     */
    @Override
    public void cancel(String reason) {
        if (this.phase == Phase.ENDED) {
            return;
        }

        int firstTick = this.phase == Phase.SCHEDULE ? this.done : 0;
        this.phase = Phase.ENDED;
        if (this.changed > 0) {
            for (int i = firstTick; i < this.host.tickCount(); i++) {
                this.host.scheduleTick(i);
            }
        }
        this.host.reportCancelled(this.changed, reason);
    }
}
