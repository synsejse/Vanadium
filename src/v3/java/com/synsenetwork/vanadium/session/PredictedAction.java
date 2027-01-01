package com.synsenetwork.vanadium.session;

import net.minecraft.core.BlockPos;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A block action whose outcome the client already shows. It is settled once: by the first result
 * ({@link PredictionReceipts#complete}), or without one when the session's route changes.
 */
public final class PredictedAction {
    /** In place of a result, when the route changed first. */
    private static final PacketGroup CANCELLED = new PacketGroup(List.of(), 0);

    private final SessionRoute route;
    private final int sequence;
    private final List<BlockPos> blocks;
    private final AtomicReference<@Nullable PacketGroup> effects = new AtomicReference<>();

    /** Only the session's input uses it. */
    private boolean received;

    /**
     * @param sequence the client's number for it; 0 for an action that it does not predict
     * @param blocks those the client may show wrongly until the action is acknowledged
     */
    public PredictedAction(SessionRoute route, int sequence, List<BlockPos> blocks) {
        if (sequence < 0) {
            throw new IllegalArgumentException("Negative sequence number " + sequence);
        }
        this.route = route;
        this.sequence = sequence;
        this.blocks = blocks.stream().map(BlockPos::immutable).toList();
    }

    public SessionRoute route() {
        return this.route;
    }

    public int sequence() {
        return this.sequence;
    }

    public List<BlockPos> blocks() {
        return this.blocks;
    }

    void markReceived() {
        if (this.received) {
            throw new IllegalStateException("Action " + this.sequence + " was already received");
        }
        this.received = true;
    }

    /** Null while there is no result. */
    @Nullable PacketGroup effects() {
        return this.effects.get();
    }

    /** False if it was settled before. */
    boolean complete(PacketGroup result) {
        return this.effects.compareAndSet(null, result);
    }

    /** False if it has a result. */
    boolean cancel() {
        return this.effects.compareAndSet(null, CANCELLED);
    }

    boolean isCancelled() {
        return this.effects.get() == CANCELLED;
    }
}
