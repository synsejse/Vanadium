package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import net.minecraft.util.thread.ConsecutiveExecutor;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** What vanilla's {@code flush} waits for, for who doesn't want to wait. Server thread. */
@Mixin(EntityStorage.class)
public interface EntityStorageAccessor {
    @Accessor("simpleRegionStorage")
    SimpleRegionStorage vanadium$files();

    /** Turns what has been read into entities. */
    @Accessor("entityDeserializerQueue")
    ConsecutiveExecutor vanadium$deserializer();
}
