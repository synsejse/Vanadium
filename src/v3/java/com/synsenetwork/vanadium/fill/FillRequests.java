package com.synsenetwork.vanadium.fill;

import com.synsenetwork.vanadium.commands.DirectCommand;
import com.synsenetwork.vanadium.commands.DirectEdits;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Decides which {@code /fill} commands of one server are done in visits, and hands them to its {@link DirectEdits}.
 * Takes only what a player or the console enters as {@code /fill} itself ({@link DirectCommand}).
 *
 * <p>Server thread.
 */
public final class FillRequests {
    /** Bounds both the retained block lists and the earlier boxes to check before a visit. */
    static final int MAX_REQUESTS = 64;

    private final DirectEdits edits;

    public FillRequests(DirectEdits edits) {
        this.edits = edits;
    }

    /**
     * Takes a command that vanilla has checked and is about to run.
     *
     * @return false if vanilla has to run it now: its result is wanted at once, or it fits into one visit
     */
    public boolean take(CommandSourceStack source, BoundingBox region, BlockInput block, FillModeAccess mode,
                        @Nullable Predicate<BlockInWorld> predicate, boolean strict) {
        if (this.edits.isClosed() || !DirectCommand.of(source.getServer()).take(source, FillRequest.COMMAND)) {
            return false;
        }

        FillRequest request = new FillRequest(source.getLevel().dimension(), region,
                new LiveFill(source, region, block, mode, predicate, strict));
        long positions = (long) region.getXSpan() * region.getYSpan() * region.getZSpan();
        if (positions <= FillRequest.MAX_POSITIONS && !this.edits.hasToWait(request.area())) {
            return false;
        }
        this.submit(request);
        return true;
    }

    void submit(FillRequest request) {
        if (this.size() >= MAX_REQUESTS) {
            request.cancel("too many fills are already in progress");
            return;
        }
        this.edits.add(request);
    }

    /** How many are under way. */
    public int size() {
        return this.edits.count(FillRequest.class);
    }
}
