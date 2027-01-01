package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.EvidenceTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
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
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow stands between walls, at negative coordinates, and its turns have proven that no block around it does anything.
 * Then its next turn is held, so nobody finds out anything new, and a block changes or the cow is put elsewhere. The
 * server thread has to see by itself that the evidence is old, and the block has to act on the cow before the turn
 * goes on.
 */
final class ProjectionEvidenceChecks {
    /** The phase of {@code SERVER_STOPPING} that lets the held turn go, before the turns have to end. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_evidence_checks", "release");

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build, and so far from the players that the cow stays idle. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -32);

    /** In the chunk, along x and z. All in one section. */
    private static final int PEN_IN_CHUNK = 4;
    private static final int OTHER_PEN_IN_CHUNK = 9;
    private static final int EDIT_IN_CHUNK = 13;

    /** So high that a cow can't get out, in blocks above the floor. */
    private static final int WALL_HEIGHT = 3;

    /** An idle cow doesn't stroll. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final ServerLevel level;
    private final Cow cow;
    private final EvidenceTrace trace;

    /** What the cow stands on, in each of the pens. */
    private final BlockPos floor;
    private final BlockPos otherFloor;
    private float healthBefore;
    private int holdsBefore;

    ProjectionEvidenceChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.floor = this.inChunk(PEN_IN_CHUNK);
        this.otherFloor = this.inChunk(OTHER_PEN_IN_CHUNK);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(Vec3.atBottomCenterOf(this.floor.above()), 0, 0);
        this.cow.setNoActionTime(IDLE_TICKS);
        this.trace = new EvidenceTrace(Objects.requireNonNull(WorldSimulation.of(this.level),
                "Vanadium does not simulate the level"), this.cow);

        // Also after a failed step.
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    private BlockPos inChunk(int offset) {
        return CHUNK.getBlockAt(offset, this.level.getMinY() + GROUND_LAYERS, offset);
    }

    /** Needs no client. After the checks that have a gate of their own, which this replaces. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("evidence: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("evidence: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(this.floor));
        checks.then("evidence: add a cow between walls", () -> {
            this.build(this.floor, Blocks.STONE.defaultBlockState());
            this.build(this.otherFloor, Blocks.STONE.defaultBlockState());
            this.trace.install();
            check(this.level.addFreshEntity(this.cow), "the cow was not added");
        });

        this.scheduleLostProof(checks);
        this.scheduleEdits(checks);
        this.scheduleEditBeside(checks);
        this.scheduleTeleport(checks);

        checks.then("evidence: clear the pens and let the chunk go", () -> {
            this.trace.release();
            Objects.requireNonNull(WorldSimulation.of(this.level)).mobs().setGate(TurnGate.OPEN);
            this.cow.discard();
            this.build(this.floor, Blocks.AIR.defaultBlockState());
            this.build(this.otherFloor, Blocks.AIR.defaultBlockState());
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /**
     * Grass that turns to dirt below the pen ends the evidence, too, and a held turn can't renew it. Here an edit does
     * so as soon as the next turn is to be held, and the setup has to let that turn go and hold a later one.
     */
    private void scheduleLostProof(TickedChecks checks) {
        BlockPos beside = this.inChunk(EDIT_IN_CHUNK);
        checks.await("evidence: lose the proof while a turn is about to be held", LIMIT, () -> {
            this.keepIdle();
            if (!this.trace.isProven()) {
                return false;
            }
            this.trace.hold();
            this.holdsBefore = this.trace.holds();
            check(this.level.setBlockAndUpdate(beside, Blocks.STONE.defaultBlockState()), "no block was placed");
            check(!this.trace.isProven(), "the evidence outlives an edit before the turn is held");
            return true;
        });
        this.editHeld(checks, "take the block away behind a later turn", () -> {
            check(this.trace.holds() > this.holdsBefore, "the turn without proof is still the one that is held");
            check(this.level.setBlockAndUpdate(beside, Blocks.AIR.defaultBlockState()), "no block was taken away");
            check(!this.trace.isProven(), "the later evidence outlives an edit in its section");
        });
        checks.then("evidence: let the later turn go", this.trace::release);
    }

    /** One for each of vanilla's searches that the evidence stands in for. */
    private void scheduleEdits(TickedChecks checks) {
        BlockPos feet = this.floor.above();
        this.changeUnseen(checks, "a pressure plate goes down", feet, Blocks.STONE_PRESSURE_PLATE,
                () -> this.level.getBlockState(feet).getValue(PressurePlateBlock.POWERED));
        this.changeUnseen(checks, "redstone ore lights up under the cow", this.floor, Blocks.REDSTONE_ORE,
                () -> this.level.getBlockState(this.floor).getValue(RedStoneOreBlock.LIT));
        this.changeUnseen(checks, "nothing holds the cow any more", this.floor, Blocks.AIR,
                () -> !this.cow.isSupportedBy(this.floor));
        // Vanilla gets the cow for these, and gives it back once it is dry and has got over its pain.
        this.changeUnseen(checks, "the cow is in water", feet, Blocks.WATER, this.cow::isInWater);
        checks.await("evidence: the cow is dry again", LIMIT, () -> !this.cow.isInWater());
        checks.then("evidence: note the cow's health", () -> this.healthBefore = this.cow.getHealth());
        this.changeUnseen(checks, "the cow suffocates", feet.above(), Blocks.STONE,
                () -> this.cow.getHealth() < this.healthBefore);
    }

    /** Holds a turn, changes a block behind its back, waits for what comes of it and puts the old block back. */
    private void changeUnseen(TickedChecks checks, String label, BlockPos pos, Block block, BooleanSupplier isDone) {
        // Written by the step that places the block.
        BlockState[] replaced = new BlockState[1];
        this.editHeld(checks, "place " + block.getDescriptionId(), () -> {
            replaced[0] = this.level.getBlockState(pos);
            check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), "a block could not be placed");
            check(!this.trace.isProven(), "the evidence outlives the block that it is about");
        });
        checks.await("evidence: " + label + ", although no turn has seen the block", LIMIT, () -> {
            check(this.trace.isHeld(), "the turn is not held, so this proves nothing");
            return isDone.getAsBoolean();
        });
        checks.then("evidence: put the old block back", () -> {
            this.level.setBlockAndUpdate(pos, replaced[0]);
            this.trace.release();
        });
    }

    /** The server thread can't tell that the block is too far away to matter. The next turn can. */
    private void scheduleEditBeside(TickedChecks checks) {
        BlockPos beside = this.inChunk(EDIT_IN_CHUNK);
        this.editHeld(checks, "place a block elsewhere in the section", () -> {
            check(this.level.setBlockAndUpdate(beside, Blocks.STONE.defaultBlockState()), "no block was placed");
            check(!this.trace.isProven(), "the evidence outlives an edit in its section");
        });
        checks.then("evidence: the cow still stands on its floor", () -> {
            check(this.trace.isHeld() && !this.trace.isProven(), "the evidence has come back without a turn");
            check(this.cow.onGround() && this.cow.isSupportedBy(this.floor), "the cow has lost its floor");
            this.trace.release();
        });
        checks.await("evidence: the next turns prove it again", LIMIT, this.trace::isProven);
        checks.then("evidence: take the block away", () ->
                this.level.setBlockAndUpdate(beside, Blocks.AIR.defaultBlockState()));
    }

    private void scheduleTeleport(TickedChecks checks) {
        Vec3 place = Vec3.atBottomCenterOf(this.otherFloor.above());
        this.editHeld(checks, "put the cow elsewhere", () -> {
            this.cow.teleportTo(place.x, place.y, place.z);
            check(!this.trace.isProven(), "the evidence has come along with the cow");
        });
        checks.then("evidence: nothing is proven there without a turn", () -> {
            check(this.trace.isHeld() && !this.trace.isProven(), "the evidence is not of this place");
            this.trace.release();
        });
        checks.await("evidence: the next turns prove the new place", LIMIT, () -> this.trace.isProven()
                && this.cow.isSupportedBy(this.otherFloor));
    }

    /**
     * Holds a turn and makes the edit while the evidence before it holds: else nothing would have to notice that it is
     * old. Both are checked in the call that makes the edit, so nothing comes between. A turn whose evidence is lost
     * before that is let go, and a later one is held.
     */
    private void editHeld(TickedChecks checks, String label, Runnable edit) {
        checks.await("evidence: " + label + ", with a turn held and the cow's place proven", LIMIT, () -> {
            this.keepIdle();
            if (!this.trace.isHolding()) {
                if (this.trace.isProven()) {
                    this.trace.hold();
                }
                return false;
            }

            if (this.trace.isHeld() && this.trace.isProven()) {
                edit.run();
                return true;
            }
            if (this.trace.hasLostProof()) {
                this.trace.release();
            }
            return false;
        });
    }

    /** Pain makes the cow active again, and then it could jump while its turn is held. */
    private void keepIdle() {
        check(this.cow.isAlive(), "the cow is gone");
        this.cow.setNoActionTime(IDLE_TICKS);
    }

    /** The floor and the walls around the cow, whose place is air. */
    private void build(BlockPos floor, BlockState state) {
        for (BlockPos pos : BlockPos.betweenClosed(floor.offset(-1, 0, -1), floor.offset(1, WALL_HEIGHT, 1))) {
            boolean isInside = pos.getX() == floor.getX() && pos.getZ() == floor.getZ()
                    && pos.getY() > floor.getY();
            this.level.setBlockAndUpdate(pos, isInside ? Blocks.AIR.defaultBlockState() : state);
        }
    }
}
