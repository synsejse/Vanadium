package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.mob.EntityMaintenanceAccess;
import com.synsenetwork.vanadium.mob.SupportAccess;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

/**
 * Gives the live items or experience orbs of a level the poses that their turns have published, and does the part of
 * {@code Entity.tick} that needs the world. Each of its owners has one of its own. Server thread.
 */
public final class LivePoses {
    private final ServerLevel level;

    /** Only read, for whether evidence is current. Empty between two questions. */
    private final Plan plan;
    private final TerrainView terrain;

    public LivePoses(ServerLevel level, ColumnDirectory columns, Publications publications) {
        this.level = level;
        this.plan = publications.newPlan();
        this.terrain = columns.view(this.plan);
    }

    /** What a turn has found out about the blocks around the entity, or null if the server thread has to look. */
    public @Nullable DropEvidence ifCurrent(@Nullable DropEvidence evidence) {
        if (evidence == null) {
            return null;
        }
        try {
            return evidence.isCurrent(this.terrain) ? evidence : null;
        } finally {
            this.plan.clear();
        }
    }

    /** @param evidence about this pose, or null if the server thread has to look for what holds the entity */
    public void install(Entity entity, DropPose pose, @Nullable DropEvidence evidence) {
        Vec3 displacement = pose.position().subtract(entity.position());
        if (!pose.position().equals(entity.position())) {
            // May end the turns, if nothing ticks there. The entity gets the rest of its state all the same.
            entity.setPos(pose.position());
            entity.recordMovement(MoverType.SELF, displacement);
        }
        entity.setDeltaMovement(pose.velocity());

        entity.verticalCollision = pose.onGround();
        entity.verticalCollisionBelow = pose.onGround();
        entity.minorHorizontalCollision = false;
        if (pose.onGround() && evidence != null) {
            ((SupportAccess) entity).vanadium$standOn(evidence.support(), pose.blocked());
        } else {
            entity.setOnGroundWithMovement(pose.onGround(), pose.blocked(), displacement);
        }
        entity.fallDistance = pose.fallDistance();
    }

    /** The end of {@code Entity.checkFallDamage}, which sculk sensors hear. */
    public void land(Entity entity, double fallDistance) {
        // Vanilla selects the landing effect with this offset, too.
        @SuppressWarnings("deprecation")
        BlockPos below = entity.getOnPosLegacy();
        BlockState state = this.level.getBlockState(below);
        state.getBlock().fallOn(this.level, state, below, entity, fallDistance);

        BlockState support = entity.mainSupportingBlockPos.isPresent()
                ? this.level.getBlockState(entity.mainSupportingBlockPos.get()) : state;
        this.level.gameEvent(GameEvent.HIT_GROUND, entity.position(), GameEvent.Context.of(entity, support));
    }

    /** {@code Entity.baseTick}. Returns whether the evidence made vanilla's searches unnecessary. */
    public boolean tickBase(Entity entity, @Nullable DropEvidence evidence) {
        if (evidence != null && OrdinaryDrops.isRoutine(entity)) {
            ((EntityMaintenanceAccess) entity).vanadium$noteEntityTick();
            return true;
        }
        entity.baseTick();
        return false;
    }

    /**
     * {@code Entity.applyEffectsFromBlocks}, unless the evidence says that there are none.
     *
     * @param from where the entity was before this tick
     */
    public void applyBlocks(Entity entity, Vec3 from, @Nullable DropEvidence evidence) {
        // Without fire, rain has nothing to put out.
        boolean unaffected = evidence != null && entity.getRemainingFireTicks() == 0
                && !this.level.getServer().debugSubscribers()
                        .hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS);
        if (!unaffected) {
            entity.applyEffectsFromBlocks(from, entity.position());
        }
    }
}
