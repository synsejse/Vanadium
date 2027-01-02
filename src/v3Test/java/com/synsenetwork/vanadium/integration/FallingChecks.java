package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.falling.FallGate;
import com.synsenetwork.vanadium.falling.FallProgress;
import com.synsenetwork.vanadium.falling.FallTrace;
import com.synsenetwork.vanadium.falling.FallTurns;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Sand, red sand and gravel fall in turns of their own, in a chunk far from all players. While a worker is held with
 * the turn of one block, and the server thread stands still, another block goes on, and then lands. A stone that is
 * placed under the held block stops it. The held block is also teleported, and unloaded with its chunk. Each time the
 * old turn comes to nothing. A torch and the end of its time turn a block into an item, and a tower comes down whole.
 * Whatever happens, there is one block or one item for each that fell.
 */
final class FallingChecks {
    /** Away from the players and from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-60, 120);

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks above the ground. A fall from there takes longer than a block needs to get its own turns. */
    private static final int DROP_HEIGHT = 48;

    private static final int TOWER_BLOCKS = 5;

    /** How far the other block has to come while the server thread stands still, in blocks. */
    private static final double PAUSED_DISTANCE = 0.5;

    /** In ticks. Vanilla ends a fall after 600. */
    private static final int ALMOST_OVER = 595;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_falling_checks", "release");

    private final ServerLevel level;
    private final FallTurns turns;
    private final FallTrace trace;

    /** On the ground, each in the middle of its own columns. */
    private final BlockPos held;
    private final BlockPos neighbour;
    private final BlockPos aside;

    /** Of the current part. */
    private @Nullable FallingBlockEntity block;
    private @Nullable FallingBlockEntity other;
    private FallProgress before = new FallProgress(0, 0, 0, 0);
    private Vec3 heldAt = Vec3.ZERO;
    private BlockPos stone = BlockPos.ZERO;

    FallingChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.turns = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .falls();
        this.trace = new FallTrace(this.turns);
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.held = CHUNK.getBlockAt(3, groundY, 3);
        this.neighbour = CHUNK.getBlockAt(12, groundY, 3);
        this.aside = CHUNK.getBlockAt(7, groundY, 12);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("falling blocks: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("falling blocks: the chunk ticks", LIMIT, this::isTicking);

        this.scheduleIndependence(checks);
        this.scheduleTeleport(checks);
        this.scheduleTorch(checks);
        this.scheduleTimeout(checks);
        this.scheduleTower(checks);
        this.scheduleUnload(checks);
        checks.then("falling blocks: let all turns pass and the chunk go", () -> {
            this.clear();
            this.turns.setGate(FallGate.OPEN);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private void scheduleIndependence(TickedChecks checks) {
        this.scheduleHold(checks, "held fall", Blocks.RED_SAND, () -> this.place(this.neighbour, Blocks.GRAVEL));
        checks.await("held fall: another block falls in turns of its own", LIMIT, () -> {
            this.checkHeld();
            this.other = this.fallingAt(this.neighbour);
            return this.other != null && this.trace.hasTurns(this.other);
        });
        checks.then("held fall: the other one goes on while the server thread stands still", () -> {
            FallingBlockEntity falling = Objects.requireNonNull(this.other);
            Vec3 position = falling.position();
            Threads.await(() -> Objects.requireNonNull(this.trace.position(falling)).y
                    < position.y - PAUSED_DISTANCE, "the other block does not fall without the server thread");
            check(falling.position().equals(position), "a worker has moved the live entity");
            check(this.heldAt.equals(this.trace.position(this.block())), "the held turn is published");
        });
        checks.await("held fall: the other one lands", LIMIT, () -> {
            this.checkHeld();
            check(this.block().position().equals(this.heldAt), "the held block went on");
            return Objects.requireNonNull(this.other).isRemoved();
        });
        checks.then("held fall: put a stone under the held block and release its turn", () -> {
            check(this.level.getBlockState(this.neighbour).is(Blocks.GRAVEL), "the gravel isn't on the ground");
            this.checkCount(Blocks.GRAVEL, 1, 0);
            check(this.turns.progress().installed() > this.before.installed(), "no motion came from a turn");
            check(!this.trace.hasTurns(Objects.requireNonNull(this.other)), "a block that has landed has turns");

            this.stone = this.block().blockPosition().below();
            check(this.level.setBlockAndUpdate(this.stone, Blocks.STONE.defaultBlockState()), "no stone was placed");
            this.trace.release();
        });
        checks.await("held fall: the block lands on the stone", LIMIT, () -> this.block().isRemoved());
        checks.then("held fall: it is there once", () -> {
            check(this.level.getBlockState(this.stone.above()).is(Blocks.RED_SAND), "the sand isn't on the stone");
            check(this.level.getBlockState(this.stone).is(Blocks.STONE), "the stone is gone");
            this.checkCount(Blocks.RED_SAND, 1, 0);
        });
    }

    /** What the old turn publishes, or tries to, doesn't take the block back. */
    private void scheduleTeleport(TickedChecks checks) {
        this.scheduleHold(checks, "teleported fall", Blocks.SAND, () -> {
        });
        checks.then("teleported fall: take it to another column", () -> {
            Vec3 target = Vec3.atBottomCenterOf(this.aside.above(DROP_HEIGHT));
            this.block().teleportTo(target.x, target.y, target.z);
        });
        checks.await("teleported fall: it has other turns there", LIMIT, () -> {
            this.checkHeld();
            return this.trace.hasTurns(this.block()) && this.turns.progress().disturbed() > this.before.disturbed();
        });
        checks.then("teleported fall: release the old turn", this.trace::release);
        checks.await("teleported fall: it lands", LIMIT, () -> {
            check(BlockPos.containing(this.block().position()).getX() == this.aside.getX(),
                    "the old turn has taken the block back");
            return this.block().isRemoved();
        });
        checks.then("teleported fall: it is there once", () -> {
            check(this.level.getBlockState(this.aside).is(Blocks.SAND), "the sand isn't where it was taken");
            this.checkCount(Blocks.SAND, 1, 0);
        });
    }

    /** Vanilla can't replace a torch, and drops the block. */
    private void scheduleTorch(TickedChecks checks) {
        checks.then("fall on a torch: place both", () -> {
            this.clear();
            this.before = this.turns.progress();
            this.level.setBlockAndUpdate(this.held, Blocks.TORCH.defaultBlockState());
            this.place(this.held, Blocks.GRAVEL);
        });
        checks.await("fall on a torch: the block is an item", LIMIT, () -> this.items(Blocks.GRAVEL) > 0);
        checks.then("fall on a torch: there is one, and the torch is still there", () -> {
            check(this.turns.progress().adopted() > this.before.adopted(), "the block had no turns");
            check(this.level.getBlockState(this.held).is(Blocks.TORCH), "the torch is gone");
            this.checkCount(Blocks.GRAVEL, 0, 1);
        });
    }

    private void scheduleTimeout(TickedChecks checks) {
        checks.then("fall without an end: place a block", () -> {
            this.clear();
            this.place(this.held, Blocks.RED_SAND);
        });
        checks.await("fall without an end: it has turns", LIMIT, () -> {
            this.block = this.fallingAt(this.held);
            return this.block != null && this.trace.hasTurns(this.block);
        });
        checks.then("fall without an end: its time is almost over", () -> this.block().time = ALMOST_OVER);
        checks.await("fall without an end: vanilla ends it", LIMIT, () -> this.block().isRemoved());
        checks.then("fall without an end: there is one item", () -> {
            check(!this.trace.hasTurns(this.block()), "a block that is gone has turns");
            this.checkCount(Blocks.RED_SAND, 0, 1);
        });
    }

    /** The blocks land one after the other in the cells that those above them fall through. */
    private void scheduleTower(TickedChecks checks) {
        checks.then("falling tower: build it", () -> {
            this.clear();
            for (int i = 0; i < TOWER_BLOCKS; i++) {
                this.level.setBlockAndUpdate(this.held.above(DROP_HEIGHT + i), Blocks.SAND.defaultBlockState());
            }
        });
        checks.await("falling tower: all of it is on the ground", LIMIT, () -> {
            for (int i = 0; i < TOWER_BLOCKS; i++) {
                if (!this.level.getBlockState(this.held.above(i)).is(Blocks.SAND)) {
                    return false;
                }
            }
            return true;
        });
        checks.then("falling tower: there is nothing else", () -> this.checkCount(Blocks.SAND, TOWER_BLOCKS, 0));
    }

    /** The old turn ends after the chunk has gone, and before the block comes back with the same UUID. */
    private void scheduleUnload(TickedChecks checks) {
        this.scheduleHold(checks, "unloaded fall", Blocks.GRAVEL, () -> {
        });
        checks.then("unloaded fall: let the chunk go",
                () -> this.level.getChunkSource().updateChunkForced(CHUNK, false));
        checks.await("unloaded fall: it is gone", LIMIT, () -> this.block().isRemoved()
                && this.level.getEntity(this.block().getUUID()) == null);
        checks.then("unloaded fall: release the turn and load the chunk again", () -> {
            check(!this.trace.hasTurns(this.block()), "a block that isn't loaded has turns");
            this.trace.release();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unloaded fall: it lands after that", LIMIT, () -> this.isTicking()
                && this.level.getBlockState(this.held).is(Blocks.GRAVEL));
        checks.then("unloaded fall: it is there once", () -> this.checkCount(Blocks.GRAVEL, 1, 0));
    }

    /**
     * Afterwards a worker is held with the turn of a block that vanilla has let fall, and the live entity is where that
     * turn began.
     *
     * @param besides what else to do when the block is placed
     */
    private void scheduleHold(TickedChecks checks, String part, Block falling, Runnable besides) {
        checks.then(part + ": place a block in the air", () -> {
            this.clear();
            this.before = this.turns.progress();
            this.trace.hold(this.held);
            this.place(this.held, falling);
            besides.run();
        });
        checks.await(part + ": a worker is held with its turn", LIMIT, () -> this.trace.heldWorker() != null);
        checks.then(part + ": vanilla has taken the original block away", () -> {
            this.block = (FallingBlockEntity) Objects.requireNonNull(
                    this.level.getEntity(Objects.requireNonNull(this.trace.heldBlock())), "the block is gone");
            this.checkHeld();
            this.heldAt = this.block().position();
            check(this.heldAt.equals(this.trace.position(this.block())), "the block isn't where its turn began");
            check(this.level.getBlockState(this.held.above(DROP_HEIGHT)).isAir(), "the original block is still there");
        });
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        Thread worker = this.trace.heldWorker();
        String turn = "falling block " + this.trace.heldBlock();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(vanadium.turns().runningTurns().stream().anyMatch(running -> running.thread() == worker
                && running.handle().turn().toString().equals(turn)), "the block's turn isn't held on a worker");
    }

    private FallingBlockEntity block() {
        return Objects.requireNonNull(this.block, "no block falls");
    }

    /** In the air above a place on the ground. Vanilla makes it fall by itself. */
    private void place(BlockPos ground, Block falling) {
        check(this.level.setBlockAndUpdate(ground.above(DROP_HEIGHT), falling.defaultBlockState()),
                "a block was not placed");
    }

    private @Nullable FallingBlockEntity fallingAt(BlockPos column) {
        return this.level.getEntitiesOfClass(FallingBlockEntity.class, this.scene()).stream()
                .filter(falling -> falling.getBlockX() == column.getX() && falling.getBlockZ() == column.getZ())
                .findFirst().orElse(null);
    }

    /** Of all that is in the chunk. Nothing of it falls any more. */
    private void checkCount(Block expected, int placed, int dropped) {
        long falling = this.level.getEntitiesOfClass(FallingBlockEntity.class, this.scene()).stream()
                .filter(entity -> entity.getBlockState().is(expected)).count();
        int blocks = 0;
        for (BlockPos pos : this.places()) {
            if (this.level.getBlockState(pos).is(expected)) {
                blocks++;
            }
        }
        int items = this.items(expected);
        int found = blocks;
        check(falling == 0 && blocks == placed && items == dropped, () -> "of " + expected + " there are " + found
                + " blocks and " + items + " items, and " + falling + " fall, instead of " + placed + " blocks and "
                + dropped + " items");
    }

    private int items(Block expected) {
        return this.level.getEntitiesOfClass(ItemEntity.class, this.scene()).stream()
                .filter(item -> item.getItem().is(expected.asItem()))
                .mapToInt(item -> item.getItem().getCount()).sum();
    }

    /** Removes what the last part has left. */
    private void clear() {
        for (BlockPos pos : this.places()) {
            if (!this.level.getBlockState(pos).isAir()) {
                this.level.setBlock(pos, Blocks.AIR.defaultBlockState(), Block.UPDATE_CLIENTS);
            }
        }
        for (Class<? extends Entity> type : List.of(FallingBlockEntity.class, ItemEntity.class)) {
            this.level.getEntitiesOfClass(type, this.scene()).forEach(Entity::discard);
        }
    }

    /** All blocks above the ground that something falls from, through or to. */
    private Iterable<BlockPos> places() {
        int groundY = this.held.getY();
        return BlockPos.betweenClosed(CHUNK.getBlockAt(0, groundY, 0),
                CHUNK.getBlockAt(15, groundY + DROP_HEIGHT + TOWER_BLOCKS, 15));
    }

    private AABB scene() {
        int groundY = this.held.getY();
        return AABB.encapsulatingFullBlocks(CHUNK.getBlockAt(0, groundY, 0),
                CHUNK.getBlockAt(15, groundY + DROP_HEIGHT + TOWER_BLOCKS, 15));
    }

    private boolean isTicking() {
        return this.level.isPositionEntityTicking(this.held);
    }
}
