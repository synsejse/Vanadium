package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReferenceArray;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** Vanilla's holder without a level. A chunk whose load has callbacks needs one, so the live checks have those. */
final class ChunkLookupTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private static final ChunkPos POS = new ChunkPos(-1, -33);
    private static final Field FUTURES = Reflection.field(GenerationChunkHolder.class, "futures");

    /** Has no chunk map, so that it fails if anybody asks it to generate its chunk. */
    private static final class Holder extends GenerationChunkHolder {
        private int ticketLevel;

        private Holder(ChunkStatus reached) {
            super(POS);
            this.reach(reached);
        }

        /** Changes the tickets so that they allow just this step. */
        private void reach(ChunkStatus status) {
            this.ticketLevel = ChunkLevel.byStatus(status);
            this.updateHighestAllowedStatus(null);
        }

        private AtomicReferenceArray<CompletableFuture<ChunkResult<ChunkAccess>>> futures() {
            return Reflection.get(FUTURES, this);
        }

        private CompletableFuture<ChunkResult<ChunkAccess>> begin(ChunkStatus status) {
            CompletableFuture<ChunkResult<ChunkAccess>> future = new CompletableFuture<>();
            this.futures().set(status.getIndex(), future);
            return future;
        }

        @Override
        public int getTicketLevel() {
            return this.ticketLevel;
        }

        @Override
        public int getQueueLevel() {
            return this.ticketLevel;
        }

        @Override
        protected void addSaveDependency(CompletableFuture<?> sync) {
            throw new AssertionError("nothing is generated here");
        }
    }

    /** Without sections, which would need the registry of biomes. */
    private static ChunkAccess chunk() {
        return new ProtoChunk(POS, UpgradeData.EMPTY, LevelHeightAccessor.create(0, 0), null, null);
    }

    @Test
    void findsNothingWithoutAHolder() {
        assertNull(ChunkLookup.find(null, ChunkStatus.FULL));
        assertNull(ChunkLookup.findInstalling(null));
    }

    @Test
    void doesNotAskForAChunkThatNobodyGenerates() {
        Holder holder = new Holder(ChunkStatus.FULL);
        for (ChunkStatus status : ChunkStatus.getStatusList()) {
            assertNull(ChunkLookup.find(holder, status));
        }
        for (int i = 0; i < holder.futures().length(); i++) {
            assertNull(holder.futures().get(i), "a lookup has asked for a step");
        }
    }

    @Test
    void findsAPendingChunkOnceItIsThere() {
        Holder holder = new Holder(ChunkStatus.FULL);
        ChunkAccess chunk = chunk();
        holder.begin(ChunkStatus.FULL.getParent()).complete(ChunkResult.of(chunk));
        CompletableFuture<ChunkResult<ChunkAccess>> full = holder.begin(ChunkStatus.FULL);

        assertNull(ChunkLookup.find(holder, ChunkStatus.FULL));
        assertSame(chunk, ChunkLookup.find(holder, ChunkStatus.FULL.getParent()));
        assertFalse(full.isDone());

        full.complete(ChunkResult.of(chunk));
        assertSame(chunk, ChunkLookup.find(holder, ChunkStatus.FULL));
    }

    /** Vanilla can take the same chunk back until it is unloaded. */
    @Test
    void findsAChunkOnlyAsFarAsItsTicketsReach() {
        Holder holder = new Holder(ChunkStatus.FULL);
        ChunkAccess chunk = chunk();
        holder.begin(ChunkStatus.EMPTY).complete(ChunkResult.of(chunk));
        holder.begin(ChunkStatus.FULL).complete(ChunkResult.of(chunk));

        holder.reach(ChunkStatus.EMPTY);
        assertNull(ChunkLookup.find(holder, ChunkStatus.FULL));
        assertSame(chunk, ChunkLookup.find(holder, ChunkStatus.EMPTY));

        holder.reach(ChunkStatus.FULL);
        assertSame(chunk, ChunkLookup.find(holder, ChunkStatus.FULL));
    }

    @Test
    void findsNothingOfALoadThatFailed() {
        Holder holder = new Holder(ChunkStatus.FULL);
        holder.begin(ChunkStatus.FULL).complete(GenerationChunkHolder.UNLOADED_CHUNK);

        assertNull(ChunkLookup.find(holder, ChunkStatus.FULL));
    }
}
