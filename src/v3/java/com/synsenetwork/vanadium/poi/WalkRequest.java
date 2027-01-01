package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.turn.TurnHandle;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;

/**
 * A villager's search for a way, with the live objects that the answer is about. The workers never see it.
 * {@link VillagerWalks} begins and ends it. Server thread.
 */
final class WalkRequest {
    private final WalkTurn turn;
    private final TurnHandle handle;
    private final Mob body;
    private final BlockPos target;
    private final BlockPos goal;
    private final boolean partial;
    private final long deadline;

    /** The villager's then; it gets another one with a new profession or when it grows up. */
    private final Brain<?> brain;
    private boolean over;

    /**
     * @param target   where the villager wanted to go
     * @param goal     where the search looks for a way to
     * @param partial  whether the goal is only a place on the way to the target
     * @param deadline the game time after which nobody waits for the answer
     */
    WalkRequest(WalkTurn turn, TurnHandle handle, Mob body, BlockPos target, BlockPos goal, boolean partial,
                long deadline) {
        this.turn = turn;
        this.handle = handle;
        this.body = body;
        this.target = target;
        this.goal = goal;
        this.partial = partial;
        this.deadline = deadline;
        this.brain = body.getBrain();
    }

    WalkTurn turn() {
        return this.turn;
    }

    Mob body() {
        return this.body;
    }

    BlockPos target() {
        return this.target;
    }

    BlockPos goal() {
        return this.goal;
    }

    /** Whether the way that was found gets the villager to its target. */
    boolean reachesTarget() {
        return !this.partial && this.turn.reachesGoal();
    }

    /** Whether the villager is still the one that asked, lives in the level and wants to go somewhere. */
    boolean isWanted(ServerLevel level) {
        return this.body.isAlive() && !this.body.isRemoved() && this.body.level() == level
                && this.body.getBrain() == this.brain && this.brain.hasMemoryValue(MemoryModuleType.WALK_TARGET)
                && level.getGameTime() < this.deadline;
    }

    boolean isOver() {
        return this.over;
    }

    /** Lets go of the turn. One that runs is its last, and nobody looks at its answer. */
    void end() {
        this.over = true;
        this.handle.retire();
    }
}
