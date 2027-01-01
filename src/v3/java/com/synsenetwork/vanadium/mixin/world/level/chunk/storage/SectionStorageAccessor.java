package com.synsenetwork.vanadium.mixin.world.level.chunk.storage;

import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Optional;

/** A loaded section, empty for an absent record and null for a chunk that has not been read. Server thread. */
@Mixin(SectionStorage.class)
public interface SectionStorageAccessor {
    @Invoker("get")
    @Nullable Optional<?> vanadium$loaded(long sectionPos);
}
