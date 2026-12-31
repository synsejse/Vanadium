package com.synsenetwork.vanadium.tick

/** Planned regions for tests in other packages, which can't make any themselves. */
object TestRegions {
    /** One chunk with one task. */
    fun region(chunkX: Int, chunkZ: Int, task: Runnable) = Region().apply {
        minX = chunkX
        minZ = chunkZ
        maxX = chunkX
        maxZ = chunkZ
        tasks.add(task)
    }
}
