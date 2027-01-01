package com.synsenetwork.vanadium.poi;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.behavior.EntityTracker;
import net.minecraft.world.entity.ai.behavior.MoveToTargetSink;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.WalkTarget;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.ai.util.DefaultRandomPos;
import net.minecraft.world.level.pathfinder.Path;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Vanilla's {@code MoveToTargetSink} with the search for a path on the workers ({@link VillagerWalks}). The villager
 * keeps its walk target while it waits. If the target moves during a walk, it goes on along its old way until the
 * other one is found.
 *
 * <p>Part of one villager's brain. A baby, whatever isn't an ordinary villager and any without {@link VillagerWalks}
 * has vanilla's own behaviour. Server thread.
 */
public final class WalkToTarget extends MoveToTargetSink {
    /** Vanilla's: a target that has moved no further keeps its way. In blocks, squared. */
    private static final double MAX_TARGET_MOVE_SQR = 4.0;

    /** Vanilla's, in game ticks. */
    private static final int MAX_STUCK_COOLDOWN = 40;

    /** Vanilla's place on the way to a target that isn't loaded, in blocks. */
    private static final int PARTIAL_DISTANCE = 10;
    private static final int PARTIAL_HEIGHT = 7;

    /** May have ended without this behaviour. */
    private @Nullable WalkRequest search;

    /** What the villager walks, or null if it doesn't or vanilla's behaviour runs. */
    private @Nullable WalkRoute route;

    /** After the villager got stuck, in calls that would start a walk. */
    private int cooldown;

    @Override
    protected boolean checkExtraStartConditions(ServerLevel level, Mob body) {
        VillagerWalks walks = VillagerWalks.of(level);
        if (walks == null || !VillagerWalks.supports(body)) {
            this.dropSearch(walks);
            return super.checkExtraStartConditions(level, body);
        }
        if (this.cooldown > 0) {
            this.cooldown--;
            return false;
        }

        Brain<?> brain = body.getBrain();
        WalkTarget target = brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow();
        if (isReached(body, target)) {
            this.dropSearch(walks);
            brain.eraseMemory(MemoryModuleType.WALK_TARGET);
            brain.eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
            return false;
        }
        this.route = this.findRoute(level, walks, body, target);
        return this.route != null;
    }

    /** Takes the answer of a search that still fits, or sees to it that there is one. Null until there is a route. */
    private @Nullable WalkRoute findRoute(ServerLevel level, VillagerWalks walks, Mob body, WalkTarget target) {
        if (this.search != null && hasMoved(target, this.search.target())) {
            this.dropSearch(walks);
        }
        if (this.search == null || this.search.isOver()) {
            // In mid-air there is no place to search from. Vanilla gives the target up then.
            this.search = Walker.canSearch(body) ? this.beginSearch(level, walks, body, target) : null;
            return null;
        }

        WalkRoute found = walks.take(this.search);
        if (found == null) {
            return null;
        }
        this.search = null;
        if (found.path().canReach()) {
            body.getBrain().eraseMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE);
        } else {
            noteUnreachable(level, body);
        }
        return found;
    }

    /** A full pool leaves the target for another attempt. Only a missing goal makes the villager give up. */
    private @Nullable WalkRequest beginSearch(ServerLevel level, VillagerWalks walks, Mob body, WalkTarget target) {
        BlockPos pos = target.getTarget().currentBlockPosition();
        BlockPos goal = walks.goalAt(body, pos);
        if (goal != null) {
            return walks.begin(body, pos, goal, false);
        }

        // As in vanilla, which only knows loaded chunks.
        noteUnreachable(level, body);
        Vec3 step = DefaultRandomPos.getPosTowards((PathfinderMob) body, PARTIAL_DISTANCE, PARTIAL_HEIGHT,
                Vec3.atBottomCenterOf(pos), Math.PI / 2);
        goal = step == null ? null : walks.goalAt(body, BlockPos.containing(step));
        if (goal == null) {
            body.getBrain().eraseMemory(MemoryModuleType.WALK_TARGET);
            return null;
        }
        return walks.begin(body, pos, goal, true);
    }

    /** Since when, if that isn't known yet. */
    private static void noteUnreachable(ServerLevel level, Mob body) {
        Brain<?> brain = body.getBrain();
        if (!brain.hasMemoryValue(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE)) {
            brain.setMemory(MemoryModuleType.CANT_REACH_WALK_TARGET_SINCE, level.getGameTime());
        }
    }

    @Override
    protected void start(ServerLevel level, Mob body, long timestamp) {
        if (this.route == null) {
            super.start(level, body, timestamp);
            return;
        }

        Brain<?> brain = body.getBrain();
        WalkTarget target = brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow();
        Path path = this.route.path();
        PathNavigation navigation = body.getNavigation();
        // It would keep an old path through the same places, with the progress on it.
        navigation.stop();
        navigation.moveTo(path, target.getSpeedModifier());
        ((WalkRouteAccess) navigation).vanadium$follow(this.route);
        brain.setMemory(MemoryModuleType.PATH, path);
    }

    @Override
    protected boolean canStillUse(ServerLevel level, Mob body, long timestamp) {
        if (this.route == null) {
            return super.canStillUse(level, body, timestamp);
        }
        WalkTarget target = body.getBrain().getMemory(MemoryModuleType.WALK_TARGET).orElse(null);
        return target != null && !body.getNavigation().isDone() && isOpen(body, target);
    }

    @Override
    protected void tick(ServerLevel level, Mob body, long timestamp) {
        if (this.route == null) {
            super.tick(level, body, timestamp);
            return;
        }

        Brain<?> brain = body.getBrain();
        PathNavigation navigation = body.getNavigation();
        Path path = navigation.getPath();
        if (path != null && brain.getMemory(MemoryModuleType.PATH).orElse(null) != path) {
            brain.setMemory(MemoryModuleType.PATH, path);
        }

        VillagerWalks walks = VillagerWalks.of(level);
        if (walks == null || !VillagerWalks.supports(body)) {
            return;
        }
        if (path == this.route.path()) {
            walks.recheck(body, this.route);
            if (this.route.isBlocked()) {
                navigation.stop();
            }
        }

        WalkTarget target = brain.getMemory(MemoryModuleType.WALK_TARGET).orElseThrow();
        if (!this.route.isBlocked() && !hasMoved(target, this.route.target())) {
            this.dropSearch(walks);
            return;
        }
        WalkRoute found = this.findRoute(level, walks, body, target);
        if (found != null) {
            this.route = found;
            this.start(level, body, timestamp);
        }
    }

    /** Also when the way ends before the one to a moved target is found: then the villager still wants to go there. */
    @Override
    protected void stop(ServerLevel level, Mob body, long timestamp) {
        WalkRoute walked = this.route;
        if (walked == null) {
            super.stop(level, body, timestamp);
            return;
        }

        this.route = null;
        Brain<?> brain = body.getBrain();
        PathNavigation navigation = body.getNavigation();
        Optional<WalkTarget> target = brain.getMemory(MemoryModuleType.WALK_TARGET);
        boolean stuck = navigation.isStuck();
        if (stuck && target.isPresent() && !isReached(body, target.get())) {
            this.cooldown = level.getRandom().nextInt(MAX_STUCK_COOLDOWN);
        }
        navigation.stop();
        brain.eraseMemory(MemoryModuleType.PATH);

        boolean needsOtherWay = !stuck && target.isPresent() && isOpen(body, target.get())
                && (walked.isBlocked() || hasMoved(target.get(), walked.target()));
        if (!needsOtherWay) {
            this.dropSearch(VillagerWalks.of(level));
            brain.eraseMemory(MemoryModuleType.WALK_TARGET);
        }
    }

    /** @param walks null if they have closed, and the search with them */
    private void dropSearch(@Nullable VillagerWalks walks) {
        if (this.search != null && walks != null) {
            walks.drop(this.search);
        }
        this.search = null;
    }

    /** Whether the villager still has to walk to the target. */
    private static boolean isOpen(Mob body, WalkTarget target) {
        return !isReached(body, target)
                && !(target.getTarget() instanceof EntityTracker tracker && tracker.getEntity().isSpectator());
    }

    private static boolean isReached(Mob body, WalkTarget target) {
        return target.getTarget().currentBlockPosition().distManhattan(body.blockPosition())
                <= target.getCloseEnoughDist();
    }

    /** @param known where the target was when a way was searched for */
    private static boolean hasMoved(WalkTarget target, BlockPos known) {
        return target.getTarget().currentBlockPosition().distSqr(known) > MAX_TARGET_MOVE_SQR;
    }
}
