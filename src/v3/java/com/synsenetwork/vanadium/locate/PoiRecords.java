package com.synsenetwork.vanadium.locate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.Future;
import java.util.function.Consumer;

/** The points of interest of a level, as far as a {@link PoiScan} wants them. Server thread. */
interface PoiRecords {
    /** Has a chunk's records read from disk, unless they are in memory. Done once {@link #forEach} needs no wait. */
    Future<?> read(ChunkPos chunk);

    /** The places of the wanted ones in vanilla's order. Only once the {@linkplain #read read} is done. */
    void forEach(ChunkPos chunk, Consumer<BlockPos> action);

    /** What is there now, or null if that isn't wanted any more. Only for a place from {@link #forEach}. */
    @Nullable Holder<PoiType> at(BlockPos pos);
}
