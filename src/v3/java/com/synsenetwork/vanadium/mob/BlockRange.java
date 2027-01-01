package com.synsenetwork.vanadium.mob;

/** A box of whole blocks, in block coordinates. The last ones are part of it. */
record BlockRange(int firstX, int firstY, int firstZ, int lastX, int lastY, int lastZ) {
    boolean contains(BlockRange other) {
        return this.firstX <= other.firstX && other.lastX <= this.lastX
                && this.firstY <= other.firstY && other.lastY <= this.lastY
                && this.firstZ <= other.firstZ && other.lastZ <= this.lastZ;
    }
}
