package com.synsenetwork.vanadium.drop;

import net.minecraft.core.Holder;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.tags.TagKey;
import net.minecraft.tags.TagLoader;
import net.minecraft.world.level.block.Block;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * A block that has one more tag, as after {@code /reload} with another data pack, until this is closed. It tells
 * nobody, so tables of the old tags stay as they are. Server thread.
 */
public final class TaggedBlock implements AutoCloseable {
    private final Map<TagKey<Block>, List<Holder<Block>>> before = new HashMap<>();

    public TaggedBlock(Block block, TagKey<Block> tag) {
        BuiltInRegistries.BLOCK.getTags().forEach(known -> this.before.put(known.key(), known.stream().toList()));

        Map<TagKey<Block>, List<Holder<Block>>> tags = new HashMap<>(this.before);
        List<Holder<Block>> blocks = new ArrayList<>(tags.getOrDefault(tag, List.of()));
        blocks.add(BuiltInRegistries.BLOCK.wrapAsHolder(block));
        tags.put(tag, blocks);
        apply(tags);
    }

    private static void apply(Map<TagKey<Block>, List<Holder<Block>>> tags) {
        BuiltInRegistries.BLOCK.prepareTagReload(new TagLoader.LoadResult<>(Registries.BLOCK, tags)).apply();
    }

    @Override
    public void close() {
        apply(this.before);
    }
}
