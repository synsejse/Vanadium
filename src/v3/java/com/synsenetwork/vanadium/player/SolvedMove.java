package com.synsenetwork.vanadium.player;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * How far blocks let a player go, whether they leave room where the player wants to be, and what the player stands on
 * and in there. Only true together with everything that it was worked out from. Other entities and the world border are
 * not part of it.
 *
 * @param life         of the {@link MoveBase}
 * @param from         the player's box before the move
 * @param movement     how far the player wants to go
 * @param stepHeight   the most that the player steps up, in blocks
 * @param displacement how far blocks let them
 * @param to           where the player wants to be
 * @param target       the box there, without the margin in which vanilla ignores blocks, or null if a block may be in
 *                     it. Then vanilla has to look
 * @param end          the player's whole box where they want to be
 * @param footing      what holds the player there, or null if vanilla has to look
 * @param dry          whether no block that the box touches there has a fluid in it. False if nobody has looked
 * @param sections     all terrain that was read
 */
record SolvedMove(long life, AABB from, Vec3 movement, float stepHeight, Vec3 displacement, Vec3 to,
                  @Nullable AABB target, AABB end, @Nullable Footing footing, boolean dry,
                  List<TerrainSection> sections) implements MoveResult {
    /** Whether it answers this very question, to the last bit. */
    boolean answers(long life, AABB from, Vec3 movement, float stepHeight) {
        return this.life == life && this.from.equals(from) && this.movement.equals(movement)
                && this.stepHeight == stepHeight;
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
