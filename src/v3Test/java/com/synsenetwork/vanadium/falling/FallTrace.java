package com.synsenetwork.vanadium.falling;

import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Shows what the turns of a level's falling blocks have published, and holds one turn of one block on its worker at a
 * time. Others pass, also later ones of the same block. The gate runs on the workers. Everything else is the server
 * thread's, except {@link #release}.
 */
public final class FallTrace implements FallGate {
    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 90;

    /** The turn that is held: of which block, and where. */
    private record Held(UUID block, Thread worker) {
    }

    /** By its place, because vanilla only makes the entity when the block begins to fall. */
    private static final class Hold {
        private final int blockX;
        private final int blockZ;
        private final AtomicReference<@Nullable Held> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private Hold(BlockPos column) {
            this.blockX = column.getX();
            this.blockZ = column.getZ();
        }

        private boolean isAbout(Vec3 position) {
            return Mth.floor(position.x) == this.blockX && Mth.floor(position.z) == this.blockZ;
        }
    }

    private final FallTurns turns;

    /** The last one, or null before the first. Written by the server thread, read by workers. */
    private volatile @Nullable Hold hold;

    public FallTrace(FallTurns turns) {
        this.turns = turns;
    }

    @Override
    public void drafted(UUID block, Vec3 published, Vec3 planned) {
        Hold current = this.hold;
        if (current == null || !current.isAbout(published)
                || !current.held.compareAndSet(null, new Held(block, Thread.currentThread()))) {
            return;
        }
        try {
            check(current.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held turn was interrupted", e);
        }
    }

    /** Holds the next turn of a block that falls in this column once it has worked out its next tick. */
    public void hold(BlockPos column) {
        Hold last = this.hold;
        check(last == null || last.released.getCount() == 0, "another turn is held");
        this.hold = new Hold(column);
        this.turns.setGate(this);
    }

    /** The worker that is held, or null if the turn hasn't come yet. Stays after the release. */
    public @Nullable Thread heldWorker() {
        Held held = this.held();
        return held == null ? null : held.worker;
    }

    /** The UUID of the block whose turn is held, or null like {@link #heldWorker}. */
    public @Nullable UUID heldBlock() {
        Held held = this.held();
        return held == null ? null : held.block;
    }

    private @Nullable Held held() {
        return Objects.requireNonNull(this.hold, "nothing is held").held.get();
    }

    /** Lets the turn go on. Without one, or a second time, it does nothing. Any thread. */
    public void release() {
        Hold current = this.hold;
        if (current != null) {
            current.released.countDown();
        }
    }

    public boolean hasTurns(Entity block) {
        return this.turns.adopted(block) != null;
    }

    /** Where the block is published, or null if it has no turns of its own. */
    public @Nullable Vec3 position(Entity block) {
        AdoptedFall known = this.turns.adopted(block);
        FallState state = known == null ? null : known.state();
        return state == null ? null : state.pose().position();
    }
}
