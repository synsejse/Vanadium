package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Does to a vanilla mob that follows its published pose what the blocks around it do, and leaves out vanilla's searches
 * where {@link DryLand} knows their result. Everywhere else it calls vanilla's method, before it has changed anything.
 * One per level. Server thread.
 */
final class MobProjection {
    /** The built-in state registry is frozen before the first level and shared by all dimensions. */
    private static final BlockResponses RESPONSES = BlockResponses.ofRegisteredBlocks();

    /** How far below the feet vanilla looks for the block that is stepped on ({@code Entity.getOnPosLegacy}). */
    private static final float STEP_DEPTH = 0.2F;

    private final ServerLevel level;
    private final DryLand land;
    private final BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();

    MobProjection(ServerLevel level) {
        this.level = level;
        this.land = new DryLand(this::block, RESPONSES);
    }

    /** Loads nothing, as vanilla's collisions. */
    private @Nullable BlockState block(int x, int y, int z) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(x),
                SectionPos.blockToSectionCoord(z));
        return chunk == null ? null : chunk.getBlockState(this.pos.set(x, y, z));
    }

    /**
     * {@code Entity.setOnGroundWithMovement} for a mob that {@code Entity.setPos} has just put where it is.
     *
     * @param movement how it came there
     */
    void setOnGround(Animal mob, boolean onGround, boolean horizontalCollision, Vec3 movement) {
        int supportY = onGround ? this.land.supportY(mob.position()) : DryLand.UNKNOWN;
        if (supportY == DryLand.UNKNOWN) {
            mob.setOnGroundWithMovement(onGround, horizontalCollision, movement);
            return;
        }

        int x = mob.getBlockX();
        int z = mob.getBlockZ();
        Optional<BlockPos> support = mob.mainSupportingBlockPos;
        if (support.isEmpty() || support.get().getX() != x || support.get().getY() != supportY
                || support.get().getZ() != z) {
            support = Optional.of(new BlockPos(x, supportY, z));
        }
        ((SupportAccess) mob).vanadium$standOn(support, horizontalCollision);
    }

    /** {@code Entity.applyEffectsFromBlocks} for a mob that has moved straight from one position to the other. */
    void applyEffectsFromBlocks(Animal mob, Vec3 from, Vec3 to) {
        // Without fire, rain has nothing to put out, and the fire ticks stay what vanilla would set them to.
        boolean unaffected = mob.getRemainingFireTicks() == 0 && this.ignoresStep(mob)
                && this.land.ignoresMovement(from, to, mob.getBbWidth(), mob.getBbHeight())
                && !this.level.getServer().debugSubscribers()
                        .hasAnySubscriberFor(DebugSubscriptions.ENTITY_BLOCK_INTERSECTIONS);
        if (!unaffected) {
            mob.applyEffectsFromBlocks(from, to);
        }
    }

    /** Whether the block that the mob steps on does nothing. */
    private boolean ignoresStep(Animal mob) {
        if (!mob.onGround()) {
            return true;
        }
        if (mob.mainSupportingBlockPos.isEmpty()) {
            return false;
        }

        // Vanilla takes the one that holds the mob if that is a fence, and else the one at this depth in its column.
        BlockPos support = mob.mainSupportingBlockPos.get();
        int stepY = Mth.floor(mob.getY() - STEP_DEPTH);
        return this.land.ignoresStep(support.getX(), support.getY(), support.getZ())
                && (stepY == support.getY() || this.land.ignoresStep(support.getX(), stepY, support.getZ()));
    }
}
