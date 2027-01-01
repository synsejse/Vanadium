package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.List;

/**
 * A move that no block stands in the way of: the player gets as far as they want to along x and z, and no block is in
 * the box at the end. Only true together with everything that it was worked out from. Other entities and the world
 * border are not part of it.
 *
 * @param life         of the {@link MoveBase}
 * @param from         the player's box before the move
 * @param movement     how far the player wants to go
 * @param displacement how far blocks let them, which can be less along y
 * @param to           where the player wants to be
 * @param target       the box there, without the margin in which vanilla ignores blocks
 * @param sections     all terrain that was read
 */
record SolvedMove(long life, AABB from, Vec3 movement, Vec3 displacement, Vec3 to, AABB target,
                  List<TerrainSection> sections) implements MoveResult {
    /** Whether it answers this very question, to the last bit. */
    boolean answers(long life, AABB from, Vec3 movement) {
        return this.life == life && this.from.equals(from) && this.movement.equals(movement);
    }

    /**
     * Whether the terrain is still the same. Sections above and below the world count as changed, because they are
     * never the same object twice.
     */
    boolean isCurrent(TerrainView terrain) {
        for (TerrainSection section : this.sections) {
            if (terrain.section(section.sectionX(), section.sectionY(), section.sectionZ()) != section) {
                return false;
            }
        }
        return true;
    }
}
