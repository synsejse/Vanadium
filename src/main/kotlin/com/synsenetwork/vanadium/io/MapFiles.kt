package com.synsenetwork.vanadium.io

import net.minecraft.server.level.ServerLevel
import net.minecraft.world.level.saveddata.maps.MapId
import net.minecraft.world.level.saveddata.maps.MapItemSavedData

/** Maps for those who look at one every few ticks, carried or framed, and can do without it until its file is read. */
object MapFiles {
    @JvmStatic
    fun getOrRead(id: MapId?, level: ServerLevel): MapItemSavedData? {
        if (id == null) return null
        return (level.server.dataStorage as SavedDataAccess).`vanadium$getOrRead`(MapItemSavedData.type(id))
    }
}
