package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Optional;

/**
 * Finds the {@link ProjectionEvidence} for what a turn is about to publish, in the terrain that its plan depends on. A
 * mob that stays where it is keeps the evidence that it has. One per worker.
 */
final class ProjectionSurvey {
    private final NotedSections blocks = new NotedSections();
    private final DryLand land;

    ProjectionSurvey(BlockResponses responses) {
        this.land = new DryLand(this.blocks, responses);
    }

    /**
     * Null if the body doesn't stand, or anything around it needs vanilla or is missing.
     *
     * @param before the body that the turn began with
     * @param after  what the turn has made of it
     */
    @Nullable ProjectionEvidence survey(MobBody before, MobBody after, TerrainView terrain) {
        if (!after.pose().onGround() || after.handedBack()) {
            return null;
        }
        Vec3 from = before.pose().position();
        Vec3 to = after.pose().position();
        ProjectionEvidence known = before.evidence();
        if (known != null && from.equals(to) && known.isCurrent(terrain)) {
            return known;
        }

        this.blocks.begin(terrain);
        try {
            return this.look(after.traits(), from, to, known);
        } finally {
            this.blocks.end();
        }
    }

    /** @param known about the earlier position, or null */
    private @Nullable ProjectionEvidence look(MobTraits traits, Vec3 from, Vec3 to,
                                              @Nullable ProjectionEvidence known) {
        int supportY = this.land.supportY(to);
        if (supportY == DryLand.UNKNOWN) {
            return null;
        }
        BlockPos block = new BlockPos(Mth.floor(to.x), supportY, Mth.floor(to.z));
        if (!this.land.ignoresStep(block, to.y)
                || !this.land.leavesEyesFree(to, traits.width(), traits.eyeHeight())) {
            return null;
        }
        BlockRange touched = DryLand.touchedBlocks(from, to, traits.width(), traits.height());
        if (touched == null || !this.land.ignoresTouch(touched)) {
            return null;
        }

        Optional<BlockPos> support = known != null && known.isSupportedBy(block) ? known.support()
                : Optional.of(block);
        return new ProjectionEvidence(traits, to, touched, support, this.blocks.sections());
    }
}
