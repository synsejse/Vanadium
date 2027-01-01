package com.synsenetwork.vanadium.stage;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.Turns;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BeaconBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ConduitBlockEntity;
import net.minecraft.world.level.block.entity.DaylightDetectorBlockEntity;
import net.minecraft.world.level.block.entity.PotentSulfurBlockEntity;
import net.minecraft.world.level.block.entity.TickingBlockEntity;
import net.minecraft.world.level.block.entity.TrialSpawnerBlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Consumer;

/**
 * One server level's part of the BLOCK_ENTITY stage: what {@code Level.tickBlockEntities} queues for the wave of all
 * levels ({@link Frame#blockEntities}), created with the level.
 *
 * <p>A ticker runs in the wave only when parallel block entities are on, it ticks a block entity directly (not a
 * removed or rebound wrapper), and no serial type rule names it. Every other ticker ticks inline on the server thread,
 * in list order, as in vanilla. Neither ticks before the chunks around it are loaded ({@link #ready}).
 */
public final class BlockEntityStage {
    /** Kept as an object: a reference made per tick would allocate. */
    public static final Consumer<TickingBlockEntity> TICK = TickingBlockEntity::tick;

    private final ServerLevel level;

    /** The level's active ticker list, which only the server thread changes, at {@link #begin}. */
    private final List<TickingBlockEntity> tickers;
    private final Frame frame;
    private final TickScheduler scheduler;

    /** Registrations from any thread, also during a wave; they join {@link #tickers} at the next {@link #begin}. */
    private final Queue<TickingBlockEntity> pending = new ConcurrentLinkedQueue<>();

    /** What {@link #ready} answered last, if it was {@link #asked} since {@link #begin}, and for which packed chunk. */
    private boolean asked;
    private long lastChunk;
    private boolean lastReady;

    public BlockEntityStage(ServerLevel level, List<TickingBlockEntity> tickers, Frame frame,
                            TickScheduler scheduler) {
        this.level = level;
        this.tickers = tickers;
        this.frame = frame;
        this.scheduler = scheduler;
    }

    /** Replaces {@code addBlockEntityTicker}. Any thread. */
    public void add(TickingBlockEntity ticker) {
        this.pending.add(ticker);
    }

    /** {@code tickBlockEntities} HEAD: adds the pending tickers, as vanilla does with its own. */
    public void begin() {
        for (TickingBlockEntity ticker = this.pending.poll(); ticker != null; ticker = this.pending.poll()) {
            this.tickers.add(ticker);
        }
        this.asked = false;
    }

    /**
     * Replaces {@code tickBlockEntities}' {@code TickingBlockEntity.tick()}: queues {@code ticker} for the wave or
     * ticks it here.
     */
    public void tick(TickingBlockEntity ticker) {
        VanadiumConfig config = Vanadium.config();
        if (!config.enabled) {
            ticker.tick();
            return;
        }

        BlockPos pos = ticker.getPos();
        int chunkX = pos.getX() >> 4;
        int chunkZ = pos.getZ() >> 4;
        if (!this.ready(ChunkPos.pack(chunkX, chunkZ))) {
            return;
        }

        BlockEntity blockEntity = blockEntity(ticker);
        Turns turns = this.frame.blockEntityTurns();
        if (!turns.next()) {
            if (blockEntity == null || canWait(blockEntity)) {
                return;
            }

            turns.added();
        }

        if (!config.parallelBlockEntities || blockEntity == null) {
            Attempt.tick(TICK, ticker);
            return;
        }

        BlockEntityTaskAccess task = (BlockEntityTaskAccess) ticker;
        if (config.hasSerialBlockEntityRules() && isSerial(config, task, blockEntity)) {
            Attempt.tick(TICK, ticker);
            return;
        }

        if (this.scheduler.hasDetailedDiagnostics()) {
            String label = String.valueOf(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType()));
            this.frame.blockEntities().enqueue(chunkX, chunkZ, new WaveDiagnostics.NamedTask(label, task));
        } else {
            this.frame.blockEntities().enqueue(chunkX, chunkZ, task);
        }
    }

    /** What {@code ticker} ticks directly, or null. */
    private static @Nullable BlockEntity blockEntity(TickingBlockEntity ticker) {
        if (ticker instanceof LevelChunk.RebindableTickingBlockEntityWrapper wrapper
                && wrapper.ticker instanceof LevelChunk.BoundTickingBlockEntity<?> direct) {
            return direct.blockEntity;
        }
        return null;
    }

    /** Whether a rule names the type of {@code blockEntity}; {@code task} keeps the answer until the rules change. */
    private static boolean isSerial(VanadiumConfig config, BlockEntityTaskAccess task, BlockEntity blockEntity) {
        Object rulesKey = config.serialBlockEntityRulesKey();
        if (task.vanadium$serialRulesKey() == rulesKey) {
            return task.vanadium$isSerial();
        }

        // No rule can name an unregistered type.
        Identifier id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(blockEntity.getType());
        boolean serial = id != null && config.isSerialBlockEntity(id);
        task.vanadium$setSerial(rulesKey, serial);
        return serial;
    }

    /**
     * Whether {@code blockEntity} may miss a tick. Not if it moves blocks, which the blocks around it react to at their
     * own time. Nor if it acts only when the game time is a multiple of some number: those might be the very ticks it
     * always misses.
     */
    private static boolean canWait(BlockEntity blockEntity) {
        return switch (blockEntity) {
            case PistonMovingBlockEntity _, BeaconBlockEntity _, ConduitBlockEntity _, DaylightDetectorBlockEntity _,
                 TrialSpawnerBlockEntity _, VaultBlockEntity _, PotentSulfurBlockEntity _ -> false;
            default -> true;
        };
    }

    /**
     * Whether the block entities of packed chunk {@code chunkKey} may tick: once all the chunks around it are FULL,
     * like its scheduled ticks. Vanilla ticks them earlier, and one that reads past the chunk's edge waits for the
     * neighbour: {@code BlockEntity.setChanged} alone (furnaces, hoppers, vaults, …) looks for comparators up to two
     * blocks away.
     *
     * <p>The answer for the last chunk asked about is kept until the next {@link #begin}: tickers are registered chunk
     * by chunk, so consecutive block entities mostly share a chunk. Public for the live checks.
     */
    public boolean ready(long chunkKey) {
        if (this.asked && chunkKey == this.lastChunk) {
            return this.lastReady;
        }

        this.lastReady = this.level.getChunkSource().isPositionTicking(chunkKey);
        this.lastChunk = chunkKey;
        this.asked = true;
        return this.lastReady;
    }
}
