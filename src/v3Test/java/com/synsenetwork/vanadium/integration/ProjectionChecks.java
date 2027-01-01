package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.PressurePlateBlock;
import net.minecraft.world.level.block.RedStoneOreBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow with turns of its own stands between walls, at negative coordinates, while the blocks that it stands on and in
 * are replaced. Its vanilla entity has to follow each change of the ground, and everything has to act on it that
 * would without Vanadium: a block that it steps on, a pressure plate, water and fire.
 */
final class ProjectionChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -8);
    private static final int IN_CHUNK = 8;

    /** So high that a cow can't get out, in blocks above the floor. */
    private static final int WALL_HEIGHT = 3;

    /** After a change, so that the cow has been projected since, and hasn't gone back to vanilla. */
    private static final int MORE_TURNS = 3;

    private static final double ROUNDING = 1.0E-6;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final ServerLevel level;

    /** What the cow stands on at first. There is one more block below it. */
    private final BlockPos floor;
    private final Cow cow;

    /** Completed turns of the cow. Written by workers. */
    private final AtomicInteger turns = new AtomicInteger();

    /** Of {@link #turns}, when the last change was made. */
    private int turnsBefore;
    private float healthBefore;

    ProjectionChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.floor = CHUNK.getBlockAt(IN_CHUNK, this.level.getMinY() + GROUND_LAYERS + 1, IN_CHUNK);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(Vec3.atBottomCenterOf(this.floor.above()), 0, 0);
    }

    /** After the checks that have a gate of their own, which this replaces. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("projection: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("projection: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(this.floor));
        checks.then("projection: add a cow between walls", this::addCow);
        checks.await("projection: the cow stands on the floor in its own turns", LIMIT,
                () -> this.hasTurned() && this.standsOn(this.floor, 1.0));

        this.scheduleGroundChanges(checks);
        this.scheduleEffects(checks);

        checks.then("projection: clear the chunk and let it go", () -> {
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.cow.discard();
            this.build(Blocks.AIR.defaultBlockState());
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private void scheduleGroundChanges(TickedChecks checks) {
        this.change(checks, "the floor becomes a slab", this.floor, Blocks.STONE_SLAB,
                () -> this.hasTurned() && this.standsOn(this.floor, 0.5));
        this.change(checks, "the floor goes", this.floor, Blocks.AIR,
                () -> this.hasTurned() && this.standsOn(this.floor.below(), 1.0));
    }

    private void scheduleEffects(TickedChecks checks) {
        this.change(checks, "redstone ore lights up under the cow", this.floor.below(), Blocks.REDSTONE_ORE,
                () -> this.hasTurned() && this.level.getBlockState(this.floor.below())
                        .getValue(RedStoneOreBlock.LIT));
        this.change(checks, "a pressure plate goes down", this.floor, Blocks.STONE_PRESSURE_PLATE,
                () -> this.hasTurned() && this.level.getBlockState(this.floor).getValue(PressurePlateBlock.POWERED));

        // From here on vanilla may have the cow: its turns know neither water nor fire.
        this.change(checks, "water reaches the cow", this.floor, Blocks.WATER, this.cow::isInWater);
        this.change(checks, "the cow is dry again", this.floor, Blocks.AIR, () -> !this.cow.isInWater()
                && this.hasTurned());
        checks.then("projection: note the cow's health", () -> this.healthBefore = this.cow.getHealth());
        this.change(checks, "fire hurts the cow", this.floor, Blocks.FIRE,
                () -> this.cow.getHealth() < this.healthBefore);
    }

    /** Places a block, and waits for what comes of it. */
    private void change(TickedChecks checks, String label, BlockPos pos, Block block, BooleanSupplier isDone) {
        checks.then("projection: place " + block.getDescriptionId(), () -> {
            check(this.cow.isAlive(), "the cow is gone");
            this.turnsBefore = this.turns.get();
            check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), "a block could not be placed");
        });
        checks.await("projection: " + label, LIMIT, isDone);
    }

    private void addCow() {
        this.build(Blocks.STONE.defaultBlockState());
        UUID uuid = this.cow.getUUID();
        this.simulation().mobs().setGate(new TurnGate() {
            @Override
            public void drafted(UUID mob, Vec3 published, Vec3 planned) {
            }

            @Override
            public void published(UUID mob) {
                if (mob.equals(uuid)) {
                    ProjectionChecks.this.turns.incrementAndGet();
                }
            }
        });
        check(this.level.addFreshEntity(this.cow), "the cow was not added");
    }

    /** The floor with the block below it and the walls around the cow, whose place is air. */
    private void build(BlockState state) {
        for (BlockPos pos : BlockPos.betweenClosed(this.floor.offset(-1, -1, -1),
                this.floor.offset(1, WALL_HEIGHT, 1))) {
            boolean isInside = pos.getX() == this.floor.getX() && pos.getZ() == this.floor.getZ()
                    && pos.getY() > this.floor.getY();
            this.level.setBlockAndUpdate(pos, isInside ? Blocks.AIR.defaultBlockState() : state);
        }
    }

    private boolean hasTurned() {
        return this.turns.get() - this.turnsBefore >= MORE_TURNS;
    }

    /** @param height of the block's upper side in it */
    private boolean standsOn(BlockPos block, double height) {
        return this.cow.onGround() && this.cow.isSupportedBy(block)
                && Math.abs(this.cow.getY() - block.getY() - height) < ROUNDING;
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }
}
