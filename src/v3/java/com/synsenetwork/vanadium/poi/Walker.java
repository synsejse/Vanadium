package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.mixin.world.entity.ai.navigation.PathNavigationAccessor;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.GroundPathNavigation;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.pathfinder.NodeEvaluator;
import net.minecraft.world.level.pathfinder.PathType;
import net.minecraft.world.level.pathfinder.WalkNodeEvaluator;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/**
 * A villager as its search for a path sees it, copied when the search begins. Nobody changes it. Any thread, except
 * where it says otherwise.
 *
 * @param width      in blocks, less than 1, as the height
 * @param stepHeight how high it steps without a jump, in blocks
 * @param maxFall    how far it lets itself down, in blocks
 * @param floating   whether it is in a fluid that it swims in
 * @param minY       the lowest block of the world
 * @param maxLength  the longest way, in blocks
 * @param maxVisits  from so many places a search goes on at most
 * @param costs      what a place of a path type costs beside its distance, by ordinal; less than 0 for never
 */
record Walker(Vec3 position, float width, float height, float stepHeight, int maxFall, boolean onGround,
              boolean floating, int minY, float maxLength, int maxVisits, float[] costs) {
    /** Vanilla's height of a block that a mob still tries to jump onto, in blocks. */
    private static final double MIN_JUMP_HEIGHT = 1.125;

    /** Vanilla's places per block of the longest way. */
    private static final float VISITS_PER_BLOCK = 16.0F;

    /**
     * Whether a detached search knows all that vanilla's would do for the mob: by exact classes, as a mod's may do
     * more. Server thread.
     */
    static boolean isOrdinary(Mob mob) {
        PathNavigation navigation = mob.getNavigation();
        NodeEvaluator evaluator = navigation.getNodeEvaluator();
        return mob.getClass() == Villager.class && navigation.getClass() == GroundPathNavigation.class
                && evaluator.getClass() == WalkNodeEvaluator.class && evaluator.canPassDoors()
                && evaluator.canOpenDoors() && evaluator.canFloat() && !evaluator.canWalkOverFences()
                && mob.getBbWidth() < 1.0F;
    }

    /** Whether vanilla would search for a path from where the mob is, rather than in mid-air. Server thread. */
    static boolean canSearch(Mob mob) {
        return mob.getY() >= mob.level().getMinY()
                && ((PathNavigationAccessor) mob.getNavigation()).vanadium$canUpdatePath();
    }

    /** Server thread. */
    static Walker of(Mob mob) {
        PathNavigationAccessor navigation = (PathNavigationAccessor) mob.getNavigation();
        float maxLength = navigation.vanadium$maxPathLength();
        int maxVisits = (int) (Mth.floor(maxLength * VISITS_PER_BLOCK)
                * navigation.vanadium$maxVisitedNodesMultiplier());

        PathType[] types = PathType.values();
        float[] costs = new float[types.length];
        for (PathType type : types) {
            costs[type.ordinal()] = mob.getPathfindingMalus(type);
        }
        return new Walker(mob.position(), mob.getBbWidth(), mob.getBbHeight(), mob.maxUpStep(),
                mob.getMaxFallDistance(), mob.onGround(), mob.isInFloatableFluid(), mob.level().getMinY(), maxLength,
                maxVisits, costs);
    }

    float cost(PathType type) {
        return this.costs[type.ordinal()];
    }

    double jumpHeight() {
        return Math.max(MIN_JUMP_HEIGHT, this.stepHeight);
    }

    /** As vanilla's {@code EntityDimensions} make it. */
    AABB box() {
        float half = this.width / 2.0F;
        return new AABB(this.position.x - half, this.position.y, this.position.z - half,
                this.position.x + half, this.position.y + this.height, this.position.z + half);
    }
}
