package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The blocks of captured terrain for a {@link DryLand}. It asks the terrain for each section once and notes it, so that
 * an answer can be kept together with everything that it follows from. What changes after {@link #begin} can go unseen,
 * so the server thread begins again for each question. Used by one thread at a time.
 */
final class NotedSections implements DryLand.BlockSource {
    /** Null outside of {@link #begin} and {@link #end}. */
    private @Nullable TerrainView terrain;

    /** Few enough to look through: a mob is hardly ever in more than two. */
    private final List<TerrainSection> sections = new ArrayList<>();

    /** Reads this terrain from now on, and forgets what it has noted of any other. */
    void begin(TerrainView terrain) {
        this.terrain = terrain;
        this.sections.clear();
    }

    /** Lets go of the terrain. */
    void end() {
        this.terrain = null;
        this.sections.clear();
    }

    /** All sections that have been read since {@link #begin}. */
    List<TerrainSection> sections() {
        return List.copyOf(this.sections);
    }

    @Override
    public int stateId(int x, int y, int z) {
        TerrainSection section = this.section(SectionPos.blockToSectionCoord(x), SectionPos.blockToSectionCoord(y),
                SectionPos.blockToSectionCoord(z));
        return section == null ? DryLand.MISSING : section.stateId(x, y, z);
    }

    private @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        for (int i = 0; i < this.sections.size(); i++) {
            TerrainSection known = this.sections.get(i);
            if (known.sectionX() == sectionX && known.sectionY() == sectionY && known.sectionZ() == sectionZ) {
                return known;
            }
        }

        if (this.terrain == null) {
            throw new IllegalStateException("begin comes first");
        }
        TerrainSection section = this.terrain.section(sectionX, sectionY, sectionZ);
        if (section != null) {
            this.sections.add(section);
        }
        return section;
    }
}
