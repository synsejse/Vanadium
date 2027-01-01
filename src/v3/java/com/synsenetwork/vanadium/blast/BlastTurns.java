package com.synsenetwork.vanadium.blast;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.turn.TurnPool;
import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.PrimedTnt;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.LongAdder;

/**
 * Lets turns find the blocks that the ordinary primed TNT of one level destroys. TNT whose fuse has burnt down stays in
 * the world, without moving, and asks in each of its ticks. Once its blast is traced it explodes in its own tick, as in
 * vanilla, which hurts entities, drops items and tells the clients.
 *
 * <p>Every TNT has a turn of its own, so a trace that takes long delays no other blast, however near. A result counts
 * only if no block that the rays met takes more from them than it did: a wall that was built meanwhile shields what is
 * behind it, and the blast is traced again. What others opened meanwhile doesn't matter to it. It then destroys nothing
 * that vanilla would spare, but maybe less: blasts of one tick that overlap don't dig into each other's craters.
 *
 * <p>The TNT itself is all the state there is: a save has it with a fuse of 0, and it asks anew after loading. If it is
 * removed, unloaded or frozen, nothing happens without it, and nobody reckons with its crater.
 *
 * <p>A blast takes place as a whole. Between blasts the level's time for them can run out, and the rest wait for a
 * later tick.
 *
 * <p>One per level, which closes it. Server thread, except where it says otherwise.
 */
public final class BlastTurns implements AutoCloseable {
    /** After this much time in a tick no other blast is looked at; one always is. Chosen, not measured. */
    private static final long BLAST_NANOS = TimeUnit.MILLISECONDS.toNanos(5);

    private final ServerLevel level;
    private final BlastMaterials materials;
    private final BlastTracer tracer;
    private final PendingBlasts<PrimedTnt> pending;

    /** What the blasts of this tick have taken, with the checks of their results. */
    private long spentNanos;

    /** The TNT that explodes at this moment, and what its explosion gets in place of vanilla's search, once. */
    private @Nullable PrimedTnt exploding;
    private @Nullable List<BlockPos> targets;

    private final LongAdder handedOver = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private boolean closed;

    /** Before the level ticks, once the registries are frozen. */
    public BlastTurns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.materials = BlastMaterials.ofRegisteredBlocks();
        TurnPool pool = server.turns();
        this.tracer = new BlastTracer(server.publications(), pool.workerCount(), columns::view, this.materials,
                level.getMinY(), level.getMaxY());
        this.pending = new PendingBlasts<>(this.tracer, pool);
    }

    /** For tests, from any thread: every blast that is traced from now on passes this gate. */
    public void setGate(BlastGate gate) {
        this.tracer.setGate(gate);
    }

    /** Any thread. */
    public BlastProgress progress() {
        return new BlastProgress(this.tracer.traced(), this.handedOver.sum(), this.refused.sum());
    }

    /**
     * In a tick of a TNT whose fuse has burnt down, before it is removed. True if its tick is over: it waits, or it has
     * exploded. False if vanilla has to do it.
     */
    public boolean hold(PrimedTnt tnt) {
        if (this.closed || !this.isOrdinary(tnt)) {
            return false;
        }

        BlastOrigin origin = this.originOf(tnt);
        PendingBlast blast = this.pending.ask(tnt);
        if (blast == null) {
            this.pending.add(tnt, origin);
            return true;
        }
        if (this.spentNanos >= BLAST_NANOS) {
            blast.postponed |= blast.finishedTurn() != null;
            return true;
        }

        long start = System.nanoTime();
        try {
            this.advance(tnt, blast, origin);
        } finally {
            this.spentNanos += System.nanoTime() - start;
        }
        return true;
    }

    /** Carries the blast out if there is a result that counts, and has it traced again if there is another one. */
    private void advance(PrimedTnt tnt, PendingBlast blast, BlastOrigin origin) {
        BlastTurn turn = blast.finishedTurn();
        if (turn == null) {
            return;
        }
        BlastTargets traced = turn.targets();
        if (traced == null) {
            this.pending.traceAgain(blast, origin);
            return;
        }
        if (!turn.origin().equals(origin)) {
            this.refuse(blast, origin);
            return;
        }

        switch (traced.verdict(this::liveState, this.materials)) {
            case CURRENT -> this.carryOut(tnt, traced);
            case OPENED -> {
                // It has lost a tick anyway, so it may dig deeper than those that went before it.
                if (blast.postponed) {
                    this.pending.traceAgain(blast, origin);
                } else {
                    this.carryOut(tnt, traced);
                }
            }
            case SHIELDED -> this.refuse(blast, origin);
            case MISSING -> this.pending.traceAgain(blast, origin);
        }
    }

    /** A moving charge or changing shield goes to the back of the queue, even after repeated refusals. */
    private void refuse(PendingBlast blast, BlastOrigin origin) {
        this.refused.increment();
        this.pending.traceAgain(blast, origin);
    }

    private void carryOut(PrimedTnt tnt, BlastTargets traced) {
        this.pending.remove(tnt);
        this.exploding = tnt;
        try {
            this.targets = traced.reachedPositions();
            tnt.discard();
            ((PrimedTntAccess) tnt).vanadium$explode();
        } finally {
            this.exploding = null;
            this.targets = null;
        }
    }

    /** Null if the chunk isn't loaded. Never waits for one. */
    private @Nullable BlockState liveState(BlockPos pos) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
        return chunk == null ? null : chunk.getBlockState(pos);
    }

    /** By exact class, as a mod's may do more. Elsewhere vanilla has other rules for blocks, or no explosion at all. */
    private boolean isOrdinary(PrimedTnt tnt) {
        PrimedTntAccess access = (PrimedTntAccess) tnt;
        double border = Level.MAX_LEVEL_SIZE - BlastRays.REACH;
        return tnt.getClass() == PrimedTnt.class && !tnt.isRemoved() && !tnt.isPassenger() && !tnt.isVehicle()
                && access.vanadium$explosionPower() == BlastRays.POWER && !access.vanadium$usedPortal()
                && Math.abs(tnt.getX()) < border && Math.abs(tnt.getZ()) < border
                && this.level.getGameRules().get(GameRules.TNT_EXPLODES);
    }

    /** The seed is the TNT's own: asking again must not change its blast, nor take from the level's random numbers. */
    private BlastOrigin originOf(PrimedTnt tnt) {
        UUID uuid = tnt.getUUID();
        long seed = HashCommon.mix(this.level.getSeed()
                ^ HashCommon.mix(uuid.getMostSignificantBits()) + uuid.getLeastSignificantBits());
        return new BlastOrigin(tnt.getX(), tnt.getY(PrimedTntAccess.CENTER_HEIGHT), tnt.getZ(), seed);
    }

    /**
     * In place of vanilla's search for the blocks that an explosion destroys: what a turn has found for it, in a list
     * that the caller may change, or null if vanilla has to search.
     */
    public @Nullable List<BlockPos> takeTargets(@Nullable Entity source) {
        if (source == null || source != this.exploding) {
            return null;
        }
        List<BlockPos> taken = this.targets;
        this.targets = null;
        if (taken != null) {
            this.handedOver.increment();
        }
        return taken;
    }

    /** At the end of each tick of the level, also while the game is frozen. */
    public void endTick() {
        this.pending.endTick();
        this.spentNanos = 0;
    }

    /**
     * Before the level is saved for the last time: TNT that waits is saved as it is. Waits for no turn. Calling it
     * again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.pending.close();
    }
}
