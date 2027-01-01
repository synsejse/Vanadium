package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;

/**
 * What a turn has found out about the blocks around the pose that it publishes: the mob stands on one that does
 * nothing, neither a block nor a fluid does anything to it on the way there, and its eyes are in none. So
 * {@link MobProjection} can leave out vanilla's searches for all that, as long as the mob is exactly there and the
 * terrain is the same. There is either all of it or none ({@link ProjectionSurvey}). Unchanging.
 *
 * @param traits   the mob's size is theirs
 * @param position the pose's
 * @param touched  the blocks that do nothing to the mob, with all those that it touches at the position
 * @param support  the block that holds the mob, as vanilla's {@code mainSupportingBlockPos}. Always there
 * @param sections all terrain that was read
 */
record ProjectionEvidence(MobTraits traits, Vec3 position, BlockRange touched, Optional<BlockPos> support,
                          List<TerrainSection> sections) {
    /** Whether it is about a mob of this size at this position, to the last bit. Sizes are in blocks. */
    boolean isAbout(Vec3 position, float width, float height, float eyeHeight) {
        return this.position.equals(position) && this.traits.width() == width && this.traits.height() == height
                && this.traits.eyeHeight() == eyeHeight;
    }

    /** Whether no block or fluid does anything to the mob if it comes to the position straight from this one. */
    boolean coversWayFrom(Vec3 from) {
        BlockRange way = DryLand.touchedBlocks(from, this.position, this.traits.width(), this.traits.height());
        return way != null && this.touched.contains(way);
    }

    /**
     * Whether the terrain is still the same, which an edit anywhere in a section ends. Sections above and below the
     * world are never the same object twice, so they count as changed.
     */
    boolean isCurrent(TerrainView terrain) {
        for (int i = 0; i < this.sections.size(); i++) {
            TerrainSection section = this.sections.get(i);
            if (terrain.section(section.sectionX(), section.sectionY(), section.sectionZ()) != section) {
                return false;
            }
        }
        return true;
    }

    /** Whether this block holds the mob. */
    boolean isSupportedBy(BlockPos pos) {
        return this.support.orElseThrow().equals(pos);
    }
}
