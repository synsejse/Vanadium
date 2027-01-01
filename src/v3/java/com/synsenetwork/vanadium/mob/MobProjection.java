package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Does to a vanilla mob that follows its published pose what the blocks around it do, and leaves out vanilla's searches
 * where the turn's {@link ProjectionEvidence} still holds, or else where {@link DryLand} knows their result. Everywhere
 * else it calls vanilla's method, before it has changed anything. One per level. Server thread.
 */
final class MobProjection {
    /** The built-in state registry is frozen before the first level and shared by all dimensions. */
    static final BlockResponses RESPONSES = BlockResponses.ofRegisteredBlocks();

    private final ServerLevel level;

    /** Loads nothing, as vanilla's collisions. */
    private final CurrentTerrain terrain;
    private final NotedSections blocks = new NotedSections();
    private final DryLand land = new DryLand(this.blocks, RESPONSES);

    /** @param terrain the level's */
    MobProjection(ServerLevel level, CurrentTerrain terrain) {
        this.level = level;
        this.terrain = terrain;
    }

    /** Lets go of the terrain that it has read. In each tick, as the mobs move on. */
    void clear() {
        this.blocks.end();
        this.terrain.clear();
    }

    /**
     * Whether what a turn has found out about the mob's pose is still so: the mob is exactly there, in the same size,
     * and nothing has changed in the sections around it.
     */
    boolean isProven(AdoptedMob known) {
        return this.evidence(known) != null;
    }

    /** The evidence if {@link #isProven}, else null. */
    private @Nullable ProjectionEvidence evidence(AdoptedMob known) {
        ProjectionEvidence evidence = known.evidence;
        Mob mob = known.mob;
        return evidence != null
                && evidence.isAbout(mob.position(), mob.getBbWidth(), mob.getBbHeight(), mob.getEyeHeight())
                && evidence.isCurrent(this.terrain) ? evidence : null;
    }

    /**
     * {@code Entity.setOnGroundWithMovement} for a mob that {@code Entity.setPos} has just put where it is.
     *
     * @param movement how it came there
     */
    void setOnGround(AdoptedMob known, boolean onGround, boolean horizontalCollision, Vec3 movement) {
        Mob mob = known.mob;
        Optional<BlockPos> support = onGround ? this.support(known) : Optional.empty();
        if (support.isEmpty()) {
            mob.setOnGroundWithMovement(onGround, horizontalCollision, movement);
        } else {
            ((SupportAccess) mob).vanadium$standOn(support, horizontalCollision);
        }
    }

    /** The block that holds a mob on the ground, or empty if only vanilla can find it. */
    private Optional<BlockPos> support(AdoptedMob known) {
        ProjectionEvidence evidence = this.evidence(known);
        if (evidence != null) {
            return evidence.support();
        }

        Mob mob = known.mob;
        this.blocks.begin(this.terrain);
        int supportY = this.land.supportY(mob.position());
        if (supportY == DryLand.UNKNOWN) {
            return Optional.empty();
        }
        int x = mob.getBlockX();
        int z = mob.getBlockZ();
        Optional<BlockPos> support = mob.mainSupportingBlockPos;
        if (support.isEmpty() || support.get().getX() != x || support.get().getY() != supportY
                || support.get().getZ() != z) {
            return Optional.of(new BlockPos(x, supportY, z));
        }
        return support;
    }

    /** {@code Entity.applyEffectsFromBlocks} for a mob that has moved straight from one position to the other. */
    void applyEffectsFromBlocks(AdoptedMob known, Vec3 from, Vec3 to) {
        Mob mob = known.mob;
        // Without fire, rain has nothing to put out, and the fire ticks stay what vanilla would set them to.
        boolean unaffected = mob.getRemainingFireTicks() == 0
                && !this.level.getServer().debugSubscribers()
                        .hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS)
                && this.ignoresMovement(known, from, to);
        if (!unaffected) {
            mob.applyEffectsFromBlocks(from, to);
        }
    }

    /** Whether neither the block that the mob steps on nor any on its way does anything. */
    private boolean ignoresMovement(AdoptedMob known, Vec3 from, Vec3 to) {
        Mob mob = known.mob;
        // What has hurt the mob since it was given its pose may have lifted it off the ground.
        BlockPos support = mob.onGround() ? mob.mainSupportingBlockPos.orElse(null) : null;
        if (mob.onGround() && support == null) {
            return false;
        }

        ProjectionEvidence evidence = this.evidence(known);
        if (evidence != null && evidence.position().equals(to) && evidence.coversWayFrom(from)
                && (support == null || evidence.isSupportedBy(support))) {
            return true;
        }

        this.blocks.begin(this.terrain);
        return (support == null || this.land.ignoresStep(support, mob.getY()))
                && this.land.ignoresMovement(from, to, mob.getBbWidth(), mob.getBbHeight());
    }
}
