package com.synsenetwork.vanadium.locate;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.Future;
import java.util.function.Consumer;
import java.util.function.Predicate;

/**
 * Reads through Minecraft's own manager and in its own way, as it does for a chunk that loads. So there is one copy of
 * the records, which has the changes that are not saved yet, and what was read stays in memory as after vanilla's
 * {@code /locate}. Server thread.
 *
 * @param wanted asks the tags, which change with a reload
 */
record LivePoiRecords(PoiManager manager, Predicate<Holder<PoiType>> wanted) implements PoiRecords {
    @Override
    public Future<?> read(ChunkPos chunk) {
        return this.manager.prefetch(chunk);
    }

    @Override
    public void forEach(ChunkPos chunk, Consumer<BlockPos> action) {
        this.manager.getInChunk(this.wanted, chunk, PoiManager.Occupancy.ANY)
                .forEach(record -> action.accept(record.getPos()));
    }

    @Override
    public @Nullable Holder<PoiType> at(BlockPos pos) {
        return this.manager.getType(pos).filter(this.wanted).orElse(null);
    }
}
