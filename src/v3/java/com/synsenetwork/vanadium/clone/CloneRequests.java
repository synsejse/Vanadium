package com.synsenetwork.vanadium.clone;

import com.synsenetwork.vanadium.commands.DirectCommand;
import com.synsenetwork.vanadium.commands.DirectEdits;
import com.synsenetwork.vanadium.commands.EditArea;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

import java.util.function.Predicate;

/**
 * Decides which {@code /clone} commands of one server are done in visits, and hands them to its {@link DirectEdits}.
 * Takes only what a player or the console enters as {@code /clone} itself ({@link DirectCommand}), within one level and
 * between boxes that don't overlap.
 *
 * <p>Vanilla runs the others in one piece: with {@code move}, so nobody finds the blocks gone from one place and not
 * yet in the other. They can't wait, and an earlier edit that is still under way would undo them or be half copied. So
 * they are refused until that is done. What a function or a command block runs goes on with the result at once and is
 * never refused.
 *
 * <p>Keeps nothing but the edits. Server thread.
 */
public final class CloneRequests {
    /** Bounds the copies of sources that are kept. Chosen, not measured. */
    static final int MAX_REQUESTS = 16;

    private final DirectEdits edits;

    public CloneRequests(DirectEdits edits) {
        this.edits = edits;
    }

    /**
     * Takes a command that vanilla has checked and is about to run.
     *
     * @param move whether it empties the source
     * @return false if vanilla has to run it now: its result is wanted at once, it fits into one visit, or it can't be
     *     done in parts and nothing is in its way
     */
    public boolean take(CommandSourceStack source, ServerLevel from, BoundingBox region, ServerLevel to,
                        BoundingBox destination, Predicate<BlockInWorld> filter, boolean move, boolean strict) {
        if (this.edits.isClosed() || !DirectCommand.of(source.getServer()).take(source, CloneRequest.COMMAND)) {
            return false;
        }

        if (move || from != to || region.intersects(destination)) {
            if (!this.isInTheWay(from.dimension(), region, to.dimension(), destination, move)) {
                return false;
            }
            source.sendFailure(Component.literal("/clone did nothing: an earlier /fill or /clone is still busy with "
                    + "these blocks. Try again when it is done"));
            return true;
        }

        BlockPos offset = new BlockPos(destination.minX() - region.minX(), destination.minY() - region.minY(),
                destination.minZ() - region.minZ());
        CloneRequest request = new CloneRequest(from.dimension(), region, offset, strict,
                new LiveClone(source, from, region, offset, filter, strict));
        long positions = (long) region.getXSpan() * region.getYSpan() * region.getZSpan();
        if (positions <= CloneRequest.MAX_POSITIONS && !this.edits.hasToWait(request.area())) {
            return false;
        }
        this.submit(request);
        return true;
    }

    /** Whether an edit under way conflicts with a clone in one piece. Apart so that it can be tested without levels. */
    boolean isInTheWay(ResourceKey<Level> from, BoundingBox region, ResourceKey<Level> to, BoundingBox destination,
                       boolean move) {
        return this.edits.hasToWait(EditArea.copying(from, region, to, destination))
                || move && this.edits.hasToWait(EditArea.writing(from, region));
    }

    void submit(CloneRequest request) {
        if (this.size() >= MAX_REQUESTS) {
            request.cancel("too many clones are already in progress");
            return;
        }
        this.edits.add(request);
    }

    /** How many are under way. */
    public int size() {
        return this.edits.count(CloneRequest.class);
    }
}
