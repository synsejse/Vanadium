package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.publication.Kind;
import net.minecraft.world.phys.AABB;

/**
 * Where an item, experience orb or falling block can move in its turns. The server thread has seen no solid entity
 * there. An item's range is in a slot of its own, so that neither side makes the other try again.
 *
 * @param region in block coordinates
 */
public record DropRange(AABB region) {
    static final Kind<DropRange> KIND = Kind.inMemory(261, "drop range");

    /**
     * How far it reaches around the box of what it is for, in blocks. There is another one after half of it, so that
     * the fastest item still has a whole turn in it.
     */
    static final double SIZE = 2.0 * DropMotion.MAX_SPEED;

    public static DropRange around(AABB box) {
        return new DropRange(box.inflate(SIZE));
    }

    /** This one, or another one around the box, which has the same size as before, if that has come far. */
    public DropRange movedWith(AABB box) {
        // Of boxes of the same size around the same middle.
        double away = Math.max(Math.abs(box.minX - this.region.minX - SIZE),
                Math.max(Math.abs(box.minY - this.region.minY - SIZE), Math.abs(box.minZ - this.region.minZ - SIZE)));
        return away > SIZE / 2.0 ? around(box) : this;
    }

    public boolean covers(AABB box) {
        return box.minX >= this.region.minX && box.maxX <= this.region.maxX
                && box.minY >= this.region.minY && box.maxY <= this.region.maxY
                && box.minZ >= this.region.minZ && box.maxZ <= this.region.maxZ;
    }
}
