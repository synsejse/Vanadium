package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;

/**
 * The captured terrain of one level as it is at the moment of each question, for the server thread, which asks for the
 * same few sections for many mobs. It remembers them with a plan each, which tells in two reads whether a section has
 * changed since. So an edit counts at once, also between two questions about the same mob.
 *
 * <p>Captured terrain is the level's own on the server thread: every block that changes is published before whoever
 * changed it goes on. Somebody has to {@link #clear} it now and then, as it never forgets a section by itself.
 */
final class CurrentTerrain implements TerrainView {
    /** Where the level's terrain comes from: its {@code ColumnDirectory}, or what a test has instead. */
    @FunctionalInterface
    interface Source {
        /** What a plan reads through the view it depends on, also after it was cleared. */
        TerrainView view(Plan plan);
    }

    /** One section, and what says whether it is still current. Used again for others. */
    private static final class Watched {
        private final Plan plan;
        private final TerrainView terrain;

        /** Null if it was missing, which the plan depends on, too. */
        private @Nullable TerrainSection section;

        private Watched(Plan plan, TerrainView terrain) {
            this.plan = plan;
            this.terrain = terrain;
        }

        private void look(int sectionX, int sectionY, int sectionZ) {
            this.plan.clear();
            this.section = this.terrain.section(sectionX, sectionY, sectionZ);
        }

        private void forget() {
            this.plan.clear();
            this.section = null;
        }
    }

    private final Publications publications;
    private final Source source;

    /** By packed section position. */
    private final Long2ObjectOpenHashMap<Watched> watched = new Long2ObjectOpenHashMap<>();

    /** Those that watch nothing. */
    private final ArrayDeque<Watched> spare = new ArrayDeque<>();

    CurrentTerrain(Publications publications, Source source) {
        this.publications = publications;
        this.source = source;
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        long position = SectionPos.asLong(sectionX, sectionY, sectionZ);
        Watched known = this.watched.get(position);
        if (known != null && known.plan.isCurrent()) {
            return known.section;
        }

        if (known == null) {
            known = this.spare.pollLast();
            if (known == null) {
                Plan plan = this.publications.newPlan();
                known = new Watched(plan, this.source.view(plan));
            }
            this.watched.put(position, known);
        }
        known.look(sectionX, sectionY, sectionZ);
        return known.section;
    }

    /** Lets go of all terrain. */
    void clear() {
        for (Watched known : this.watched.values()) {
            known.forget();
            this.spare.addLast(known);
        }
        this.watched.clear();
    }
}
