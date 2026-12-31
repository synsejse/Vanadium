package com.synsenetwork.vanadium.integration

import com.synsenetwork.vanadium.io.MapFiles
import java.util.concurrent.TimeUnit
import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.maps.MapId
import net.minecraft.world.level.saveddata.maps.MapItemSavedData
import net.minecraft.world.level.storage.SavedDataStorage

/** Who carries a map does without it until its file is read in the background. Everybody gets the same map then. */
internal object MapFileChecks {
    private val CACHE = SavedDataStorage::class.java.getDeclaredField("cache").apply { isAccessible = true }

    fun run(level: ServerLevel) {
        val storage = level.server.dataStorage
        val id = level.freeMapId
        level.setMapData(id, MapItemSavedData.createFresh(4000.0, 4000.0, 2, false, false, level.dimension()))
        storage.saveAndJoin()
        // As after a restart.
        (CACHE.get(storage) as MutableMap<*, *>).remove(MapItemSavedData.type(id))
        check(MapFiles.getOrRead(id, level) == null) { "the server waited for the file" }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (MapFiles.getOrRead(id, level) == null) {
            check(System.nanoTime() < deadline) { "the map was never read" }
            Thread.sleep(1)
        }
        val read = checkNotNull(MapFiles.getOrRead(id, level))
        check(read.scale.toInt() == 2 && level.getMapData(id) === read) { "$id is another map for whoever needs it at once" }
        check(MapFiles.getOrRead(MapId(1_000_000), level) == null) { "there is a map that nobody made" }
        println("MAP_FILE_CHECKS_PASSED")
    }
}
