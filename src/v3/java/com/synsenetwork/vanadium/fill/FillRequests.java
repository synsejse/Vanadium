package com.synsenetwork.vanadium.fill;

import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.pattern.BlockInWorld;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * The large {@code /fill} commands of one server that are under way. Each gets short visits between two ticks, in turn
 * with the others, while the server thread has nothing else to do, and one before each tick in any case. One that
 * touches the box of an earlier one waits for that, so the blocks end up as if they had been run one after the other.
 *
 * <p>Takes only what a player or the console enters as {@code /fill} itself. Nobody but the sender waits for the
 * result of these. A function, a command block, RCON and {@code /execute} go on with the result at once, so vanilla
 * runs theirs in one piece.
 *
 * <p>Server thread.
 */
public final class FillRequests implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** After this much time a visit ends with the position it is at. Chosen, not measured. */
    private static final long VISIT_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** Bounds both the retained block lists and the earlier boxes to check before a visit. */
    static final int MAX_REQUESTS = 64;

    private static final String COMMAND = "fill ";

    /** Oldest first. */
    private final List<FillRequest> requests = new ArrayList<>();

    /** The index of the one whose turn it is, or the size of {@link #requests}. */
    private int next;

    /** Who has just entered a {@code /fill} that vanilla has not got to yet, or null. */
    private @Nullable CommandSourceStack direct;

    private boolean running;
    private boolean closed;

    /**
     * Before vanilla runs what a player or the console has entered. {@link #endDirect} has to follow.
     *
     * @param command without a slash in front
     */
    public void beginDirect(CommandSourceStack source, String command) {
        boolean isUnobserved = source.callback() == CommandResultCallback.EMPTY;
        this.direct = !this.closed && isUnobserved && command.startsWith(COMMAND) ? source : null;
    }

    public void endDirect() {
        this.direct = null;
    }

    /**
     * Takes a command that vanilla has checked and is about to run.
     *
     * @return false if vanilla has to run it now: its result is wanted at once, or it fits into one visit
     */
    public boolean take(CommandSourceStack source, BoundingBox region, BlockInput block, FillModeAccess mode,
                        @Nullable Predicate<BlockInWorld> predicate, boolean strict) {
        if (source != this.direct) {
            return false;
        }
        this.direct = null;

        ResourceKey<Level> dimension = source.getLevel().dimension();
        long positions = (long) region.getXSpan() * region.getYSpan() * region.getZSpan();
        if (positions <= FillRequest.MAX_POSITIONS && !this.hasToWait(dimension, region)) {
            return false;
        }
        this.submit(new FillRequest(dimension, region,
                new LiveFill(source, region, block, mode, predicate, strict)));
        return true;
    }

    private boolean hasToWait(ResourceKey<Level> dimension, BoundingBox region) {
        for (FillRequest request : this.requests) {
            if (request.touches(dimension, region)) {
                return true;
            }
        }
        return false;
    }

    void submit(FillRequest request) {
        if (this.requests.size() >= MAX_REQUESTS) {
            request.cancel("too many fills are already in progress");
            return;
        }
        this.requests.add(request);
    }

    /** How many are under way. Only for tests. */
    public int size() {
        return this.requests.size();
    }

    /** One visit to the next request that can go on. Returns false if none can. */
    public boolean runNext() {
        if (this.running || this.requests.isEmpty()) {
            return false;
        }

        this.running = true;
        try {
            int count = this.requests.size();
            for (int i = 0; i < count; i++) {
                int index = (this.next + i) % count;
                if (this.waitsForEarlier(index) || !this.visit(this.requests.get(index))) {
                    continue;
                }
                if (this.requests.get(index).isEnded()) {
                    this.requests.remove(index);
                    this.next = index;
                } else {
                    this.next = index + 1;
                }
                return true;
            }
            return false;
        } finally {
            this.running = false;
        }
    }

    private boolean waitsForEarlier(int index) {
        FillRequest request = this.requests.get(index);
        for (int i = 0; i < index; i++) {
            if (request.touches(this.requests.get(i))) {
                return true;
            }
        }
        return false;
    }

    /** As in vanilla, an edit that fails ends its command and not the server. */
    private boolean visit(FillRequest request) {
        try {
            return request.visit(VISIT_NANOS);
        } catch (Exception e) {
            this.fail(request, e);
            return true;
        }
    }

    private void fail(FillRequest request, Exception e) {
        LOGGER.error("A /fill failed", e);
        request.cancel("an edit failed, see the server's log");
    }

    /**
     * When the server begins to stop, before it saves. Finishes what was entered before, as vanilla would have done by
     * then. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (FillRequest request : this.requests) {
            try {
                request.finish();
            } catch (Exception e) {
                this.fail(request, e);
            }
        }
        this.requests.clear();
    }

    /** When the server has crashed: the levels can't be trusted with more edits. In front of {@link #close}. */
    public void abandon() {
        this.closed = true;
        if (!this.requests.isEmpty()) {
            LOGGER.error("The crash ended {} /fill command(s) early. The blocks they have changed stay",
                    this.requests.size());
            this.requests.clear();
        }
    }
}
