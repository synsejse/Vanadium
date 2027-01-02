package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;

import java.util.List;
import java.util.Optional;

/**
 * What a turn has found out about the blocks around the pose that it publishes: the item or the experience orb is in
 * nothing solid, and no block or fluid on its way or under it does anything to it. So the server thread can leave out
 * vanilla's searches for all that, as long as the terrain is the same. Unchanging.
 *
 * @param support  the block that holds the item, as vanilla's {@code mainSupportingBlockPos}. Empty in the air
 * @param sections all terrain that this follows from
 */
public record DropEvidence(Optional<BlockPos> support, List<TerrainSection> sections) {
    /**
     * Whether the terrain is still the same, which an edit anywhere in a section ends. Sections above and below the
     * world are never the same object twice, so they count as changed.
     */
    public boolean isCurrent(TerrainView terrain) {
        for (int i = 0; i < this.sections.size(); i++) {
            TerrainSection section = this.sections.get(i);
            if (terrain.section(section.sectionX(), section.sectionY(), section.sectionZ()) != section) {
                return false;
            }
        }
        return true;
    }
}
