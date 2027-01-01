package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.turn.TurnClock;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.WorldlyContainerHolder;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.DispenserBlockEntity;
import net.minecraft.world.level.block.entity.DropperBlockEntity;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.function.Predicate;

/**
 * Gives the hoppers of one level turns of their own, where all that they can touch is simple: they are enabled, face a
 * hopper, single chest, barrel, dispenser or dropper, and have one of those above them or no container at all, and no
 * item or container entity. None of these may still have a loot table. Every other hopper is vanilla's, and one that
 * changes sides does so between two ticks.
 *
 * <p>The live containers stay the truth, for players, comparators and saves. In the tick in which vanilla would move
 * an item, the server thread looks at the blocks again and installs what the hopper's turn has moved. The turns follow
 * the {@link TurnClock}, like everything that Vanadium simulates: they hold still during {@code /tick step}, and keep
 * their rate during a sprint. While the server thread is busy they go on from hopper to hopper, each until it has
 * {@link CompletedTransfers#MAX} transfers that aren't installed. If the live world has changed by then, the transfers
 * that it contradicts are refused, and the turns begin again with what is there.
 *
 * <p>Server thread, except for the counts.
 */
public final class MachineTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** What vanilla takes from above a hopper if no block's container is there. */
    private static final Predicate<Entity> FEEDS_HOPPERS =
            entity -> entity.isAlive() && (entity instanceof ItemEntity || entity instanceof Container);

    private final ServerLevel level;
    private final TurnClock clock;
    private final HopperMirrors mirrors;
    private boolean fullReported;
    private boolean pauseReported;
    private boolean closed;

    /** @param dimension the server's number for this level in the keys of its slots */
    public MachineTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.clock = server.clock();
        this.mirrors = new HopperMirrors(dimension, server.publications(), server.hostPublisher(), server.turns(),
                server.clock(), server::requireRunning, this::routeAt);
    }

    /**
     * How many transfers turns have published. Those that are neither installed nor refused wait for the server thread.
     * Any thread.
     */
    public long completedTransfers() {
        return this.mirrors.completedTransfers();
    }

    /** How many transfers that turns have moved are in the live containers. Any thread. */
    public long installedTransfers() {
        return this.mirrors.installedTransfers();
    }

    /** How many were dropped because the live world had changed meanwhile. Any thread. */
    public long refusedTransfers() {
        return this.mirrors.refusedTransfers();
    }

    /** How often a hopper had as many transfers as can wait for the server thread, and stood still. Any thread. */
    public long pausedHoppers() {
        return this.mirrors.pausedHoppers();
    }

    /** In place of vanilla's tick of a hopper. False if vanilla has to do it. */
    public boolean tick(BlockPos pos, BlockState state, HopperBlockEntity entity) {
        if (this.closed) {
            return false;
        }

        long slot = this.clock.slot();
        long gameTime = this.level.getGameTime();
        MirroredHopper hopper = this.mirrors.find(pos.asLong());
        if (hopper == null) {
            // Vanilla only counts down in this tick.
            if (((HopperAccess) entity).vanadium$cooldown() > 1) {
                return false;
            }
        } else if (this.mirrors.isCoolingDown(hopper, entity, slot)) {
            this.mirrors.countDown(hopper, slot, gameTime);
            return true;
        }

        HopperRoute route = this.route(pos, state, entity);
        if (hopper != null && (hopper.releasing || route == null || !hopper.follows(route))) {
            if (!this.mirrors.release(hopper, slot, gameTime)) {
                return false;
            }
            hopper = null;
        }
        if (route == null) {
            return false;
        }
        if (hopper == null) {
            hopper = this.mirrors.admit(route);
            if (hopper == null) {
                this.reportFull();
                return false;
            }
        }

        this.mirrors.exchange(hopper, route, slot, gameTime);
        if (!this.pauseReported && this.mirrors.pausedHoppers() > 0) {
            this.pauseReported = true;
            LOGGER.warn("Hoppers in {} paused because the server thread was late. {} transfers of each wait for it",
                    this.level.dimension().identifier(), CompletedTransfers.MAX);
        }
        return true;
    }

    private void reportFull() {
        if (!this.fullReported) {
            this.fullReported = true;
            LOGGER.warn("Vanadium has no room for another hopper in {}. Minecraft itself ticks those that find none",
                    this.level.dimension().identifier());
        }
    }

    /** {@link #route} for a hopper that isn't ticking, by its packed position. Null also if no hopper is there. */
    private @Nullable HopperRoute routeAt(long position) {
        BlockPos pos = BlockPos.of(position);
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
        // A neighbour must not advance a hopper whose own ticker would be skipped by LevelChunk.
        if (chunk == null || !chunk.getFullStatus().isOrAfter(FullChunkStatus.BLOCK_TICKING)
                || !this.level.getWorldBorder().isWithinBounds(pos) || !this.level.areEntitiesLoaded(ChunkPos.pack(pos))
                || !(this.level.getBlockEntity(pos) instanceof HopperBlockEntity hopper) || hopper.isRemoved()) {
            return null;
        }
        return this.route(pos, chunk.getBlockState(pos), hopper);
    }

    /** What the hopper moves items between, or null if it is vanilla's in this tick. */
    private @Nullable HopperRoute route(BlockPos pos, BlockState state, HopperBlockEntity hopper) {
        if (!state.getValue(HopperBlock.ENABLED) || !isSimple(hopper)) {
            return null;
        }
        BlockPos destinationPos = pos.relative(state.getValue(HopperBlock.FACING));
        Container destination = this.simpleContainer(destinationPos);
        if (destination == null) {
            return null;
        }

        BlockPos sourcePos = pos.above();
        Container source = this.simpleContainer(sourcePos);
        if (source == null) {
            BlockState above = this.level.getBlockState(sourcePos);
            if (above.hasBlockEntity() || above.getBlock() instanceof WorldlyContainerHolder
                    || !this.level.getEntities((Entity) null, hopper.getSuckAabb().move(pos), FEEDS_HOPPERS)
                            .isEmpty()) {
                return null;
            }
        }
        return new HopperRoute(pos.asLong(), hopper, destinationPos.asLong(), destination, sourcePos.asLong(), source);
    }

    /** Null also if the chunk isn't loaded, which is not waited for. */
    private @Nullable Container simpleContainer(BlockPos pos) {
        if (this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ())) == null) {
            return null;
        }
        return this.level.getBlockEntity(pos) instanceof RandomizableContainerBlockEntity entity && isSimple(entity)
                ? entity : null;
    }

    /**
     * Whether each slot takes and gives every item from every side. Asks for the exact class, because a mod's own can
     * override anything. Reading a container with a loot table would fill it.
     */
    private static boolean isSimple(RandomizableContainerBlockEntity entity) {
        Class<? extends BlockEntity> type = entity.getClass();
        if (type == ChestBlockEntity.class || type == TrappedChestBlockEntity.class) {
            BlockState state = entity.getBlockState();
            if (!(state.getBlock() instanceof ChestBlock) || state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                return false;
            }
        } else if (type != HopperBlockEntity.class && type != BarrelBlockEntity.class
                && type != DispenserBlockEntity.class && type != DropperBlockEntity.class) {
            return false;
        }
        return entity.getLootTable() == null;
    }

    /**
     * At the end of each tick of the level, after its block entities. Gives back hoppers that it hasn't ticked: those
     * that were removed, whose chunks no longer tick, or all while the level stands still.
     */
    public void endTick() {
        if (!this.closed) {
            this.mirrors.sweep(this.clock.slot(), this.level.getGameTime());
        }
    }

    /** When a chunk goes, as long as it has its block entities. Gives back every hopper that reaches into it. */
    public void unload(LevelChunk chunk) {
        if (this.closed) {
            return;
        }

        long slot = this.clock.slot();
        long gameTime = this.level.getGameTime();
        for (BlockPos pos : chunk.getBlockEntities().keySet()) {
            this.mirrors.releaseUsers(pos.asLong(), slot, gameTime);
        }
    }

    /**
     * When the level goes. What isn't installed by then has not happened: the live containers are complete, and can be
     * saved. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        this.mirrors.close();
    }
}
