package com.synsenetwork.vanadium.demand;

import net.minecraft.world.level.ChunkPos;

/** The chunks up to a distance from a centre. As in vanilla, a diagonal step is no longer than a straight one. */
record ChunkSquare(int centreX, int centreZ, int radius) {
    ChunkSquare withRadius(int radius) {
        return new ChunkSquare(this.centreX, this.centreZ, radius);
    }

    /** @param chunk packed position */
    int distanceTo(long chunk) {
        return Math.max(Math.abs(ChunkPos.getX(chunk) - this.centreX), Math.abs(ChunkPos.getZ(chunk) - this.centreZ));
    }

    /** @param chunk packed position */
    boolean contains(long chunk) {
        return this.distanceTo(chunk) <= this.radius;
    }

    boolean overlaps(ChunkSquare other) {
        int reach = this.radius + other.radius;
        return Math.abs(this.centreX - other.centreX) <= reach && Math.abs(this.centreZ - other.centreZ) <= reach;
    }
}
