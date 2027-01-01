package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.mixin.world.level.chunk.BlockEntityTickersInvoker;
import it.unimi.dsi.fastutil.objects.ReferenceOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlastFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.FurnaceBlockEntity;
import net.minecraft.world.level.block.entity.SmokerBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Gives the furnaces, smokers and blast furnaces of one level turns of their own while they burn, cook or cool down.
 * {@link LiveFurnaces} says which recipes and fuels they know. Vanilla ticks a furnace with others until its contents
 * change or the data packs are loaded again.
 *
 * <p>The live furnace stays the truth, for players, hoppers, comparators and saves. The turns follow the server's
 * clock: a furnace goes on while the server thread is late, and gets all of it with its next tick. That tick counts the
 * live timers and looks for what the turns have published, without looking at the items.
 *
 * <p>A furnace with nothing to do has no turns, and the level doesn't tick it either: its ticker is removed until
 * somebody touches it. Server thread, except {@link #progress}.
 */
public final class FurnaceTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final ServerLevel level;
    private final VanadiumServer server;
    private final LiveFurnaces live;
    private final FurnaceMirrors mirrors;

    /** Furnaces that sleep with an ingredient and something in the fuel slot: other recipes could wake them. */
    private final Set<AbstractFurnaceBlockEntity> stalled = new ReferenceOpenHashSet<>();

    /** The {@link LiveFurnaces#version} that they sleep under. */
    private int stalledVersion;

    private boolean fullReported;
    private boolean closed;

    /** @param dimension the server's number for this level in the keys of its slots */
    public FurnaceTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.server = server;
        ItemIdentities identities = new ItemIdentities();
        this.live = new LiveFurnaces(level, identities);
        this.mirrors = new FurnaceMirrors(dimension, this.live, identities, server.publications(),
                server.hostPublisher(), server.turns(), server.clock(), server::requireRunning);
    }

    /** For tests: every turn from now on passes this gate. */
    public void setGate(FurnaceGate gate) {
        this.mirrors.setGate(gate);
    }

    /** Any thread. */
    public FurnaceProgress progress() {
        return this.mirrors.progress();
    }

    /** Whether the furnace there has turns now. */
    public boolean hasTurns(BlockPos pos) {
        return this.mirrors.find(pos.asLong()) != null;
    }

    /** In place of vanilla's tick of a furnace. False if vanilla has to do it. */
    public boolean tick(BlockPos pos, AbstractFurnaceBlockEntity entity) {
        if (this.closed || !isVanilla(entity)) {
            return false;
        }

        LiveFurnaceAccess furnace = (LiveFurnaceAccess) entity;
        FurnaceMirrors.Tick result = this.mirrors.tick(pos.asLong(), furnace, this.server.clock().slot(),
                this.level.getGameTime());
        if (this.mirrors.isFull() && !this.fullReported) {
            this.fullReported = true;
            LOGGER.warn("Vanadium has no room for another furnace in {}. Minecraft itself ticks those that find none",
                    this.level.dimension().identifier());
        }
        if (result == FurnaceMirrors.Tick.RESTING) {
            this.sleep(entity, furnace);
        }
        return result != FurnaceMirrors.Tick.VANILLA;
    }

    /** A mod's own class can do anything in its tick, or change its items without telling anyone. */
    private static boolean isVanilla(AbstractFurnaceBlockEntity entity) {
        Class<? extends BlockEntity> type = entity.getClass();
        return type == FurnaceBlockEntity.class || type == SmokerBlockEntity.class
                || type == BlastFurnaceBlockEntity.class;
    }

    private @Nullable LevelChunk chunkOf(BlockEntity entity) {
        BlockPos pos = entity.getBlockPos();
        return this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
    }

    private void sleep(AbstractFurnaceBlockEntity entity, LiveFurnaceAccess furnace) {
        LevelChunk chunk = this.chunkOf(entity);
        if (chunk == null || entity.isRemoved()) {
            return;
        }

        ((BlockEntityTickersInvoker) chunk).vanadium$removeTicker(entity.getBlockPos());
        furnace.vanadium$setAsleep(true);
        if (!entity.getItem(FurnaceContents.INPUT).isEmpty() && !entity.getItem(FurnaceContents.FUEL).isEmpty()) {
            this.stalled.add(entity);
        }
    }

    /** When somebody touches a furnace that sleeps. The level ticks it again from its next tick on. */
    public void wake(AbstractFurnaceBlockEntity entity) {
        LevelChunk chunk = this.chunkOf(entity);
        if (chunk == null || entity.isRemoved()) {
            return;
        }

        this.stalled.remove(entity);
        ((LiveFurnaceAccess) entity).vanadium$setAsleep(false);
        ((BlockEntityTickersInvoker) chunk).vanadium$addTicker(entity);
    }

    /** When a furnace leaves the level: its block is replaced or its chunk goes. */
    public void remove(AbstractFurnaceBlockEntity entity) {
        this.stalled.remove(entity);
        this.mirrors.forget(entity.getBlockPos().asLong(), (LiveFurnaceAccess) entity);
    }

    /**
     * At the end of each tick of the level, after its block entities. Ends the turns of furnaces that it hasn't ticked,
     * such as those in chunks that no longer tick, and wakes those that other recipes could be for.
     */
    public void endTick() {
        if (this.closed) {
            return;
        }

        this.mirrors.sweep(this.level.getGameTime());
        int version = this.live.version();
        if (version != this.stalledVersion) {
            this.stalledVersion = version;
            List.copyOf(this.stalled).forEach(this::wake);
        }
    }

    /**
     * When the level goes. What isn't installed by then has not happened: the live furnaces are complete, and can be
     * saved. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        this.mirrors.close();
        this.stalled.clear();
    }
}
