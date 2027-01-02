package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The blocks around an item or an experience orb, with vanilla's rules for which of them holds it and which it slides
 * on. One per worker, which begins it anew for each turn.
 *
 * <p>Where terrain is missing or a block does something that only vanilla knows, the answers mean nothing. They are
 * still given, and the turn asks {@link #isMissing} and {@link #isUnsupported} before it uses what came of them.
 */
public final class DropGround {
    /** In place of a block that isn't there. Vanilla registers air first. */
    private static final int AIR = 0;

    /** Vanilla's: overlaps up to this size don't count, in blocks. */
    private static final double TOLERANCE = 1.0E-7;

    /** More than vanilla's search along a way strays from it, in blocks. */
    private static final double WAY_PADDING = 1.0E-4;

    /** How far below an item vanilla looks for what holds it, steps on and slides on, in blocks. */
    private static final double SUPPORT_DEPTH = 1.0E-6;
    private static final float STEP_DEPTH = 0.2F;
    private static final float SLIDE_DEPTH = 0.999999F;

    /** Of the last turn that began. */
    private DropBlocks blocks;

    /** Null between turns. */
    private @Nullable TerrainView terrain;

    /** All that were read since the turn began, each once, and the last one. */
    private final List<TerrainSection> sections = new ArrayList<>();
    private @Nullable TerrainSection section;

    private boolean missing;
    private boolean unsupported;
    private float friction;

    public void begin(DropBlocks blocks, TerrainView terrain) {
        this.blocks = blocks;
        this.terrain = terrain;
        this.sections.clear();
        this.section = null;
        this.missing = false;
        this.unsupported = false;
    }

    /** Lets go of the terrain. */
    public void end() {
        this.terrain = null;
        this.sections.clear();
        this.section = null;
    }

    /** Whether something that was asked for isn't captured. */
    public boolean isMissing() {
        return this.missing;
    }

    /** Whether something that was asked for is known to vanilla only. */
    public boolean isUnsupported() {
        return this.unsupported;
    }

    /** Of the block that the item slides on, after {@link #survey}. */
    public float friction() {
        return this.friction;
    }

    /** Whether the item is in something solid, out of which vanilla pushes it. */
    public boolean holdsFast(AABB item) {
        AABB box = item.deflate(TOLERANCE);
        for (int x = Mth.floor(box.minX); x <= Mth.floor(box.maxX); x++) {
            for (int z = Mth.floor(box.minZ); z <= Mth.floor(box.maxZ); z++) {
                for (int y = Mth.floor(box.minY); y <= Mth.floor(box.maxY); y++) {
                    if (this.isSolidIn(box, x, y, z)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * Looks at all blocks that can do something to an item on its way and where it ends. Null if the server thread has
     * to do that as well, because the item is said to stand where nothing holds it.
     *
     * @param before the item's box at the start
     * @param after  the same at the end
     * @param moved  how it got there
     */
    public @Nullable DropEvidence survey(AABB before, AABB after, Vec3 position, boolean onGround, Vec3 moved) {
        this.examine(before.minmax(after));
        BlockPos support = onGround ? this.support(after, position, moved) : null;
        if (support != null) {
            // Also a low one, which a tag can make a wall.
            this.unsupported |= this.blocks.isTall(this.stateId(support.getX(), support.getY(), support.getZ()));
        }
        int x = support == null ? Mth.floor(position.x) : support.getX();
        int z = support == null ? Mth.floor(position.z) : support.getZ();
        int slideId = this.stateId(x, Mth.floor(position.y - SLIDE_DEPTH), z);
        this.friction = this.blocks.friction(slideId);
        // Also in the air, where a block slows down what flies close above it.
        this.unsupported |= this.blocks.slows(slideId);
        if (onGround) {
            this.unsupported |= !this.blocks.isInert(this.stateId(x, Mth.floor(position.y - STEP_DEPTH), z));
        }

        if (this.missing || this.unsupported || onGround && support == null) {
            return null;
        }
        return new DropEvidence(Optional.ofNullable(support), List.copyOf(this.sections));
    }

    private void examine(AABB way) {
        int firstY = Mth.floor(way.minY - WAY_PADDING);
        int lastY = Mth.floor(way.maxY + WAY_PADDING);
        int lastX = Mth.floor(way.maxX + WAY_PADDING);
        int lastZ = Mth.floor(way.maxZ + WAY_PADDING);
        for (int x = Mth.floor(way.minX - WAY_PADDING); x <= lastX; x++) {
            for (int z = Mth.floor(way.minZ - WAY_PADDING); z <= lastZ; z++) {
                // A fence under the item reaches up to it.
                this.unsupported |= this.blocks.isTall(this.stateId(x, firstY - 1, z));
                for (int y = firstY; y <= lastY; y++) {
                    this.unsupported |= !this.blocks.isInert(this.stateId(x, y, z));
                }
            }
        }
    }

    /** {@code Entity.checkSupportingBlock}: also the block that the item has just slid off holds it. */
    private @Nullable BlockPos support(AABB item, Vec3 position, Vec3 moved) {
        BlockPos support = this.nearestUnder(item, position);
        return support != null ? support : this.nearestUnder(item.move(-moved.x, 0.0, -moved.z), position);
    }

    /** {@code CollisionGetter.findSupportingBlock}. */
    private @Nullable BlockPos nearestUnder(AABB item, Vec3 position) {
        AABB under = new AABB(item.minX, item.minY - SUPPORT_DEPTH, item.minZ, item.maxX, item.minY, item.maxZ);
        BlockPos nearest = null;
        double nearestDistance = Double.MAX_VALUE;
        // In the order of BlockPos, of which vanilla takes the last if several are as near.
        for (int y = Mth.floor(under.minY); y <= Mth.floor(under.maxY); y++) {
            for (int z = Mth.floor(under.minZ); z <= Mth.floor(under.maxZ); z++) {
                for (int x = Mth.floor(under.minX); x <= Mth.floor(under.maxX); x++) {
                    double distance = Mth.square(x + 0.5 - position.x) + Mth.square(y + 0.5 - position.y)
                            + Mth.square(z + 0.5 - position.z);
                    if (distance <= nearestDistance && this.isSolidIn(under, x, y, z)) {
                        nearest = new BlockPos(x, y, z);
                        nearestDistance = distance;
                    }
                }
            }
        }
        return nearest;
    }

    private boolean isSolidIn(AABB box, int x, int y, int z) {
        int stateId = this.stateId(x, y, z);
        double tolerance = this.blocks.isFull(stateId) ? 0.0 : TOLERANCE;
        for (AABB solid : this.blocks.boxes(stateId)) {
            if (overlap(box.minX, box.maxX, x + solid.minX, x + solid.maxX) > tolerance
                    && overlap(box.minY, box.maxY, y + solid.minY, y + solid.maxY) > tolerance
                    && overlap(box.minZ, box.maxZ, z + solid.minZ, z + solid.maxZ) > tolerance) {
                return true;
            }
        }
        return false;
    }

    private static double overlap(double min, double max, double otherMin, double otherMax) {
        return Math.min(max, otherMax) - Math.max(min, otherMin);
    }

    /** Air where the terrain is missing, which is asked for then. */
    private int stateId(int x, int y, int z) {
        if (this.missing) {
            return AIR;
        }

        int sectionX = SectionPos.blockToSectionCoord(x);
        int sectionY = SectionPos.blockToSectionCoord(y);
        int sectionZ = SectionPos.blockToSectionCoord(z);
        TerrainSection current = this.section;
        if (current == null || !isAt(current, sectionX, sectionY, sectionZ)) {
            current = this.read(sectionX, sectionY, sectionZ);
            this.section = current;
            if (current == null) {
                this.missing = true;
                return AIR;
            }
        }
        return current.stateId(x, y, z);
    }

    private @Nullable TerrainSection read(int sectionX, int sectionY, int sectionZ) {
        for (int i = 0; i < this.sections.size(); i++) {
            TerrainSection known = this.sections.get(i);
            if (isAt(known, sectionX, sectionY, sectionZ)) {
                return known;
            }
        }

        TerrainSection read = Objects.requireNonNull(this.terrain, "no turn has begun")
                .section(sectionX, sectionY, sectionZ);
        if (read != null) {
            this.sections.add(read);
        }
        return read;
    }

    private static boolean isAt(TerrainSection section, int sectionX, int sectionY, int sectionZ) {
        return section.sectionX() == sectionX && section.sectionY() == sectionY && section.sectionZ() == sectionZ;
    }
}
