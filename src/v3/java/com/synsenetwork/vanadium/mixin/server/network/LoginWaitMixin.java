package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.travel.LoginArea;
import com.synsenetwork.vanadium.travel.LoginAreaAccess;
import net.minecraft.network.Connection;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ConfigurationTask;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.config.PrepareSpawnTask;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.concurrent.Future;

/**
 * Vanilla goes on with a login once its request for chunks has an answer, which can also be that they were unloaded,
 * and stops the server for their entities when the player joins. Here the login's task goes on until both are there.
 * Vanilla renews its tickets meanwhile. If they can't be read, or are lost before the player joins, only this player
 * is disconnected.
 */
@Mixin(ServerConfigurationPacketListenerImpl.class)
public abstract class LoginWaitMixin {
    @WrapOperation(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ConfigurationTask;tick()Z"))
    private boolean vanadium$awaitArea(ConfigurationTask task, Operation<Boolean> original) {
        boolean isDone = original.call(task);
        if (!isDone || !(task instanceof PrepareSpawnTask login)) {
            return isDone;
        }
        LoginArea area = ((LoginAreaAccess) login).vanadium$area();
        if (area == null) {
            return true;
        }

        return switch (area.advance()) {
            case RUNNING -> false;
            case SUCCESS -> true;
            case FAILED, CANCELLED -> {
                this.vanadium$refuse(login, area);
                yield false;
            }
        };
    }

    /** The client has confirmed the end of the configuration since the wait, and chunks can be lost meanwhile. */
    @WrapOperation(method = "handleConfigurationFinished", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/config/PrepareSpawnTask;spawnPlayer("
                    + "Lnet/minecraft/network/Connection;Lnet/minecraft/server/network/CommonListenerCookie;)"
                    + "Lnet/minecraft/server/level/ServerPlayer;"))
    private @Nullable ServerPlayer vanadium$checkArea(PrepareSpawnTask login, Connection connection,
            CommonListenerCookie cookie, Operation<ServerPlayer> original) {
        LoginArea area = ((LoginAreaAccess) login).vanadium$area();
        if (area == null || area.state() == Future.State.SUCCESS) {
            return original.call(login, connection, cookie);
        }

        this.vanadium$refuse(login, area);
        // Vanilla's handler doesn't use the player.
        return null;
    }

    @Unique
    private void vanadium$refuse(PrepareSpawnTask login, LoginArea area) {
        // The connection can tick again before it has ended. A closed task does nothing then.
        login.close();
        area.refuse((ServerConfigurationPacketListenerImpl) (Object) this);
    }
}
