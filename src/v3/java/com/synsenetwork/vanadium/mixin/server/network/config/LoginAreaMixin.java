package com.synsenetwork.vanadium.mixin.server.network.config;

import com.synsenetwork.vanadium.travel.LoginArea;
import com.synsenetwork.vanadium.travel.LoginAreaAccess;
import net.minecraft.server.network.config.PrepareSpawnTask;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Keeps the area of a login for the connection, which has to wait for it and can end the login. */
@Mixin(PrepareSpawnTask.class)
public abstract class LoginAreaMixin implements LoginAreaAccess {
    @Unique
    private @Nullable LoginArea vanadium$area;

    @Override
    public void vanadium$awaitArea(LoginArea area) {
        this.vanadium$area = area;
    }

    @Override
    public @Nullable LoginArea vanadium$area() {
        return this.vanadium$area;
    }
}
