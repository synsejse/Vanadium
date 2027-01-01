package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.collections.ConcurrentLongSet;
import com.synsenetwork.vanadium.collections.SectionColumns;
import com.synsenetwork.vanadium.concurrent.SectionStorageAccess;
import com.synsenetwork.vanadium.tick.Attempt;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongLinkedOpenHashSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.BitSet;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.locks.LockSupport;

/** Priority above Lithium's default so its constructor hook runs after Lithium's {@code ai.poi} replaces storage. */
@Mixin(value = SectionStorage.class, priority = 1100)
public abstract class SectionStorageMixin<R, P> implements SectionStorageAccess {
    /** A power of two. */
    @Unique
    private static final int VANADIUM$UNPACK_LOCKS = 32;

    /** How often a search loads a column that is unloaded meanwhile, and how long it waits in between. */
    @Unique
    private static final int VANADIUM$MOST_LOADS = 1000;

    @Unique
    private static final long VANADIUM$PAUSE_NANOS = 100_000;

    @Shadow
    @Final
    @Mutable
    private Long2ObjectMap<Optional<R>> storage;

    @Shadow
    @Final
    protected LevelHeightAccessor levelHeightAccessor;

    /** {@link #storage}, by its own type. */
    @Unique
    private SectionColumns<R> vanadium$columns;

    @Shadow
    @Final
    @Mutable
    private LongLinkedOpenHashSet dirtyChunks;

    @Unique
    private final Object[] vanadium$unpackLocks = vanadium$locks();

    @Shadow
    public abstract CompletableFuture<?> prefetch(ChunkPos pos);

    @Shadow
    private void unpackChunk(ChunkPos pos) {
        throw new AssertionError();
    }

    @Unique
    private static Object[] vanadium$locks() {
        Object[] locks = new Object[VANADIUM$UNPACK_LOCKS];
        for (int i = 0; i < locks.length; i++) {
            locks[i] = new Object();
        }
        return locks;
    }

    /**
     * Installed explicitly rather than through field initializers, whose merge order is not guaranteed once
     * other mixins add fields.
     */
    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$installConcurrentStorage(CallbackInfo ci) {
        this.vanadium$columns = new SectionColumns<>(this.levelHeightAccessor.getMinSectionY(),
                this.levelHeightAccessor.getSectionsCount());
        this.storage = this.vanadium$columns;
        ConcurrentLongSet dirty = new ConcurrentLongSet();
        dirty.addAll(this.dirtyChunks);
        this.dirtyChunks = dirty;
    }

    /**
     * Vanilla marks a column loaded before storing its sections, so a second caller could return early and
     * read a missing section ({@code getOrLoad} then throws). Callers for one column wait for the first to finish.
     * The wait covers only that column's disk read and unpacking, never the server thread.
     */
    @WrapMethod(method = "unpackChunk(Lnet/minecraft/world/level/ChunkPos;)V")
    private void vanadium$unpackOnce(ChunkPos pos, Operation<Void> original) {
        synchronized (this.vanadium$unpackLock(pos.pack())) {
            original.call(pos);
        }
    }

    /** Most columns hold nothing: those are stored with one write. */
    @WrapMethod(method = "unpackChunk(Lnet/minecraft/world/level/ChunkPos;"
            + "Lnet/minecraft/world/level/chunk/storage/SectionStorage$PackedChunk;)V")
    private void vanadium$unpackColumn(ChunkPos pos, SectionStorage.@Nullable PackedChunk<P> column,
                                       Operation<Void> original) {
        if (column == null || column.sectionsByY().isEmpty()) {
            this.vanadium$columns.addEmpty(pos.pack());
        } else {
            original.call(pos, column);
        }
    }

    /**
     * Lithium's {@code ai.poi} looks the sections of a column that hold something up in an index of its own, which it
     * keeps from inside the map that {@link #storage} replaces. All its searches come here.
     *
     * <p>The search of a mob, or of lightning for a rod, does not wait for the disk: far from what is loaded it finds
     * nothing the first time. One for a portal needs every column.
     */
    @WrapMethod(method = "lithium$getNonEmptyPOISections", require = 0)
    private BitSet vanadium$occupiedSections(int chunkX, int chunkZ, Operation<BitSet> original) {
        long chunk = ChunkPos.pack(chunkX, chunkZ);
        BitSet occupied = this.vanadium$columns.occupied(chunk);
        if (occupied != null) {
            return occupied;
        }

        ChunkPos pos = ChunkPos.unpack(chunk);
        VanadiumServer vanadium = VanadiumServer.instance();
        boolean waits = vanadium == null || !Attempt.isRunning() || vanadium.arrivals().isSearching();
        if (!waits && !this.prefetch(pos).isDone()) {
            return new BitSet();
        }

        // C2ME may be unloading the column on the server thread while /locate asks from another: it can be loaded again
        // after that.
        for (int loads = 0; loads < VANADIUM$MOST_LOADS; loads++) {
            this.unpackChunk(pos);
            occupied = this.vanadium$columns.occupied(chunk);
            if (occupied != null) {
                return occupied;
            }

            LockSupport.parkNanos(VANADIUM$PAUSE_NANOS);
        }
        throw new IllegalStateException("POI column " + pos + " was not loaded");
    }

    /**
     * Vanilla publishes a new section by checking the slot, then putting it: two callers creating one empty section
     * (POI added by block changes, or by a chunk load's consistency check on the server thread) could both put one,
     * and the records added to the first would be lost with it. Creation holds the column's unpack stripe, which
     * also covers loading the column first, so a later caller finds the installed section. Callers hold no POI
     * section or graph monitor here; the section's {@code add} runs after this returns.
     */
    @WrapMethod(method = "getOrCreate(J)Ljava/lang/Object;")
    private R vanadium$createOnce(long sectionPos, Operation<R> original) {
        synchronized (this.vanadium$unpackLock(ChunkPos.pack(SectionPos.x(sectionPos), SectionPos.z(sectionPos)))) {
            return original.call(sectionPos);
        }
    }

    @Unique
    private Object vanadium$unpackLock(long chunkPos) {
        return this.vanadium$unpackLocks[(int) HashCommon.mix(chunkPos) & (this.vanadium$unpackLocks.length - 1)];
    }

    @Override
    public Object vanadium$installed(long sectionPos) {
        Optional<R> section = this.storage.get(sectionPos);
        return section == null ? null : section.orElse(null);
    }
}
