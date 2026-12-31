package com.synsenetwork.vanadium.tick;

/** Planned regions for tests in other packages, which can't make any themselves. */
public final class TestRegions {
    private TestRegions() {
    }

    /** One chunk with one task. */
    public static Region region(int chunkX, int chunkZ, Runnable task) {
        Region region = new Region();
        region.minX = chunkX;
        region.minZ = chunkZ;
        region.maxX = chunkX;
        region.maxZ = chunkZ;
        region.tasks.add(task);
        return region;
    }
}
