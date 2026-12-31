package com.synsenetwork.vanadium.mixin.server.level;

import net.minecraft.server.level.ServerEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(ServerEntity.class)
public interface ServerEntityAccessor {
    @Accessor("teleportDelay")
    void vanadium$setTeleportDelay(int teleportDelay);
}
