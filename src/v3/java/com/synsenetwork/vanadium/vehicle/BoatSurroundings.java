package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * The water and the ground around a boat, with the arithmetic of {@code AbstractBoat}, {@code EntityFluidInteraction}
 * and {@code FlowingFluid} on captured terrain. One per worker, which begins it anew for each turn.
 *
 * <p>Where terrain is missing or a block is unknown to {@link BoatBlocks}, the answers mean nothing. They are still
 * given, and the turn asks {@link #isMissing} and {@link #isUnsupported} before it uses what came of them.
 */
final class BoatSurroundings {
    /** In place of a block that isn't there. Vanilla registers air first. */
    private static final int AIR = 0;

    private static final Direction[] HORIZONTAL = {Direction.NORTH, Direction.EAST, Direction.SOUTH, Direction.WEST};

    /** How deep under a boat vanilla looks for the ground that it rests on, in blocks. */
    private static final double GROUND_DEPTH = 0.001;

    /** The same for the water that carries it, and for the water above it. */
    private static final double WATER_DEPTH = 0.001;

    /** What vanilla takes off an entity's box before it looks for fluids in it, in blocks. */
    private static final double FLUID_MARGIN = 0.001;

    /** In less water than this a current pushes less. In blocks. */
    private static final double FULL_CURRENT_HEIGHT = 0.4;

    /** A current's push on any entity, in blocks per tick. */
    private static final double CURRENT_SPEED = 0.014;

    /** What lies still gets at least this push, so that friction doesn't hold it. */
    private static final double STILL_SPEED = 0.003;
    private static final double MIN_CURRENT_SPEED = 0.0045000000000000005;

    /** By how much vanilla's water falls short of a block. */
    private static final float SURFACE_HEIGHT = 0.8888889F;

    private final BoatBlocks blocks;

    /** Null between turns. */
    private @Nullable TerrainView terrain;

    /** The last one that was read. */
    private @Nullable TerrainSection section;
    private boolean missing;
    private boolean unsupported;

    /** From {@link #status}: the surface's height, and the average friction of the ground. */
    private double waterLevel;
    private float friction;

    /** From {@link #pushedByCurrent}. */
    private boolean touchesWater;

    BoatSurroundings(BoatBlocks blocks) {
        this.blocks = blocks;
    }

    void begin(TerrainView terrain) {
        this.terrain = terrain;
        this.section = null;
        this.missing = false;
        this.unsupported = false;
        this.touchesWater = false;
    }

    /** Lets go of the terrain. */
    void end() {
        this.terrain = null;
        this.section = null;
    }

    /** Whether something that was asked for isn't captured. */
    boolean isMissing() {
        return this.missing;
    }

    /** Whether something that was asked for is known to vanilla only. */
    boolean isUnsupported() {
        return this.unsupported;
    }

    /** What carries a boat: {@code AbstractBoat.getStatus}. */
    AbstractBoat.Status status(AABB box) {
        AbstractBoat.Status submerged = this.submergedStatus(box);
        if (submerged != null) {
            this.waterLevel = box.maxY;
            return submerged;
        }
        if (this.floats(box)) {
            return AbstractBoat.Status.IN_WATER;
        }

        float ground = this.groundFriction(box);
        if (ground > 0.0F) {
            this.friction = ground;
            return AbstractBoat.Status.ON_LAND;
        }
        return AbstractBoat.Status.IN_AIR;
    }

    /** After {@link AbstractBoat.Status#IN_WATER}, as a height in the world. */
    double waterLevel() {
        return this.waterLevel;
    }

    /** After {@link AbstractBoat.Status#ON_LAND}. */
    float friction() {
        return this.friction;
    }

    private AbstractBoat.@Nullable Status submergedStatus(AABB box) {
        double top = box.maxY + WATER_DEPTH;
        boolean underWater = false;
        for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++) {
            for (int y = Mth.floor(box.maxY); y < Mth.ceil(top); y++) {
                for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
                    float height = this.waterHeight(x, y, z);
                    if (height == 0.0F || top >= y + height) {
                        continue;
                    }
                    if (!this.blocks.isSource(this.stateId(x, y, z))) {
                        return AbstractBoat.Status.UNDER_FLOWING_WATER;
                    }
                    underWater = true;
                }
            }
        }
        return underWater ? AbstractBoat.Status.UNDER_WATER : null;
    }

    private boolean floats(AABB box) {
        boolean inWater = false;
        this.waterLevel = -Double.MAX_VALUE;
        for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++) {
            for (int y = Mth.floor(box.minY); y < Mth.ceil(box.minY + WATER_DEPTH); y++) {
                for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
                    float height = this.waterHeight(x, y, z);
                    if (height == 0.0F) {
                        continue;
                    }
                    // Vanilla adds as floats.
                    float surface = y + height;
                    this.waterLevel = Math.max(surface, this.waterLevel);
                    inWater |= box.minY < surface;
                }
            }
        }
        return inWater;
    }

    /** NaN without any ground: {@code AbstractBoat.getGroundFriction}. */
    private float groundFriction(AABB box) {
        AABB ground = new AABB(box.minX, box.minY - GROUND_DEPTH, box.minZ, box.maxX, box.minY, box.maxZ);
        int firstX = Mth.floor(ground.minX) - 1;
        int firstY = Mth.floor(ground.minY) - 1;
        int firstZ = Mth.floor(ground.minZ) - 1;
        int lastX = Mth.ceil(ground.maxX);
        int lastY = Mth.ceil(ground.maxY);
        int lastZ = Mth.ceil(ground.maxZ);

        float sum = 0.0F;
        int count = 0;
        for (int x = firstX; x <= lastX; x++) {
            for (int z = firstZ; z <= lastZ; z++) {
                int edges = (x == firstX || x == lastX ? 1 : 0) + (z == firstZ || z == lastZ ? 1 : 0);
                if (edges == 2) {
                    continue;
                }
                for (int y = firstY; y <= lastY; y++) {
                    if ((edges == 0 || y != firstY && y != lastY) && this.isSolidIn(ground, x, y, z)) {
                        sum += this.blocks.friction(this.stateId(x, y, z));
                        count++;
                    }
                }
            }
        }
        return sum / count;
    }

    /**
     * The velocity of a boat after the currents in it have pushed: what vanilla's {@code Entity.baseTick} does with the
     * water.
     */
    Vec3 pushedByCurrent(AABB boat, Vec3 velocity) {
        AABB box = boat.deflate(FLUID_MARGIN);
        // Vanilla counts still and flowing water as two fluids, which share one current.
        double sourceHeight = 0.0;
        double flowingHeight = 0.0;
        double currentHeight = 0.0;
        Vec3 current = Vec3.ZERO;
        for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++) {
            for (int y = Mth.floor(box.minY); y < Mth.ceil(box.maxY); y++) {
                for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
                    float height = this.waterHeight(x, y, z);
                    double top = (double) y + height;
                    if (height == 0.0F || top < box.minY) {
                        continue;
                    }

                    double depth;
                    if (this.blocks.isSource(this.stateId(x, y, z))) {
                        sourceHeight = Math.max(top - boat.minY, sourceHeight);
                        depth = sourceHeight;
                    } else {
                        flowingHeight = Math.max(top - boat.minY, flowingHeight);
                        depth = flowingHeight;
                    }
                    currentHeight = Math.max(depth, currentHeight);
                    Vec3 flow = this.flow(x, y, z);
                    current = current.add(currentHeight < FULL_CURRENT_HEIGHT ? flow.scale(currentHeight) : flow);
                }
            }
        }

        this.touchesWater = sourceHeight > 0.0 || flowingHeight > 0.0;
        if (!this.touchesWater || current.lengthSqr() < 1.0E-5F) {
            return velocity;
        }
        Vec3 push = current.normalize().scale(CURRENT_SPEED);
        if (Math.abs(velocity.x) < STILL_SPEED && Math.abs(velocity.z) < STILL_SPEED
                && push.length() < MIN_CURRENT_SPEED) {
            push = push.normalize().scale(MIN_CURRENT_SPEED);
        }
        return velocity.add(push);
    }

    /** Whether the boat was in any water at the last {@link #pushedByCurrent}. */
    boolean touchesWater() {
        return this.touchesWater;
    }

    /** The direction of the water in a block that has some: {@code FlowingFluid.getFlow}. */
    Vec3 flow(int x, int y, int z) {
        int stateId = this.stateId(x, y, z);
        if (this.blocks.isFalling(stateId)) {
            // Whether it pulls down depends on the sides of the blocks around it.
            this.unsupported = true;
            return Vec3.ZERO;
        }

        float own = this.blocks.waterHeight(stateId);
        double flowX = 0.0;
        double flowZ = 0.0;
        for (Direction direction : HORIZONTAL) {
            int besideX = x + direction.getStepX();
            int besideZ = z + direction.getStepZ();
            int beside = this.stateId(besideX, y, besideZ);
            if (this.blocks.hasOtherFluid(beside)) {
                continue;
            }

            float height = this.blocks.waterHeight(beside);
            float distance = 0.0F;
            if (height > 0.0F) {
                distance = own - height;
            } else if (!this.blocks.stopsFlow(beside)) {
                float below = this.blocks.waterHeight(this.stateId(besideX, y - 1, besideZ));
                if (below > 0.0F) {
                    distance = own - (below - SURFACE_HEIGHT);
                }
            }
            flowX += direction.getStepX() * distance;
            flowZ += direction.getStepZ() * distance;
        }
        return new Vec3(flowX, 0.0, flowZ).normalize();
    }

    /**
     * How high the water is that a falling boat has come into: {@code AbstractBoat.getWaterLevelAbove}.
     *
     * @param lastVerticalSpeed in blocks per tick, negative for a boat that fell
     */
    float surfaceAbove(AABB box, double lastVerticalSpeed) {
        int endY = Mth.ceil(box.maxY - lastVerticalSpeed);
        for (int y = Mth.floor(box.maxY); y < endY; y++) {
            float height = this.highestWater(box, y);
            if (height < 1.0F) {
                return y + height;
            }
        }
        return endY + 1;
    }

    /** In one layer of blocks. At least 1 if one of them is full. */
    private float highestWater(AABB box, int y) {
        float highest = 0.0F;
        for (int x = Mth.floor(box.minX); x < Mth.ceil(box.maxX); x++) {
            for (int z = Mth.floor(box.minZ); z < Mth.ceil(box.maxZ); z++) {
                highest = Math.max(highest, this.waterHeight(x, y, z));
                if (highest >= 1.0F) {
                    return highest;
                }
            }
        }
        return highest;
    }

    boolean isWater(int x, int y, int z) {
        return this.blocks.waterHeight(this.stateId(x, y, z)) > 0.0F;
    }

    /** Whether nothing solid is in the box. */
    boolean isFree(AABB box) {
        // A fence reaches up into the block above it.
        for (int x = Mth.floor(box.minX) - 1; x <= Mth.floor(box.maxX) + 1; x++) {
            for (int y = Mth.floor(box.minY) - 1; y <= Mth.floor(box.maxY) + 1; y++) {
                for (int z = Mth.floor(box.minZ) - 1; z <= Mth.floor(box.maxZ) + 1; z++) {
                    if (this.isSolidIn(box, x, y, z)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Looks at all blocks that the box reaches, for {@link #isUnsupported} to tell of those that turns don't know. */
    void examine(AABB box) {
        for (int x = Mth.floor(box.minX); x <= Mth.floor(box.maxX); x++) {
            for (int y = Mth.floor(box.minY); y <= Mth.floor(box.maxY); y++) {
                for (int z = Mth.floor(box.minZ); z <= Mth.floor(box.maxZ); z++) {
                    this.unsupported |= !this.blocks.isSupported(this.stateId(x, y, z));
                }
            }
        }
    }

    private boolean isSolidIn(AABB box, int x, int y, int z) {
        AABB[] solids = this.blocks.boxes(this.stateId(x, y, z));
        if (solids == null) {
            this.unsupported = true;
            return false;
        }
        for (AABB solid : solids) {
            if (overlap(box.minX, box.maxX, x + solid.minX, x + solid.maxX) > Obstacles.TOLERANCE
                    && overlap(box.minY, box.maxY, y + solid.minY, y + solid.maxY) > Obstacles.TOLERANCE
                    && overlap(box.minZ, box.maxZ, z + solid.minZ, z + solid.maxZ) > Obstacles.TOLERANCE) {
                return true;
            }
        }
        return false;
    }

    private static double overlap(double min, double max, double otherMin, double otherMax) {
        return Math.min(max, otherMax) - Math.max(min, otherMin);
    }

    /** From the block's lower face on, 1 under more water, and 0 without any: {@code FluidState.getHeight}. */
    private float waterHeight(int x, int y, int z) {
        float own = this.blocks.waterHeight(this.stateId(x, y, z));
        return own > 0.0F && this.isWater(x, y + 1, z) ? 1.0F : own;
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
        if (current == null || current.sectionX() != sectionX || current.sectionY() != sectionY
                || current.sectionZ() != sectionZ) {
            current = Objects.requireNonNull(this.terrain, "no turn has begun")
                    .section(sectionX, sectionY, sectionZ);
            this.section = current;
            if (current == null) {
                this.missing = true;
                return AIR;
            }
        }
        return current.stateId(x, y, z);
    }
}
