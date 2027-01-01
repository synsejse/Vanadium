package com.synsenetwork.vanadium.mixin.server.network.config;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import com.synsenetwork.vanadium.playerfile.PlayerLogin;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.server.players.NameAndId;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.function.Consumer;

/**
 * Vanilla reads a player's files on the server thread, when the search for a place begins and when the player joins.
 * Here only this login waits until they are read, and keeps them in memory until the player has joined.
 *
 * <p>Vanilla can start the task on the connection's event loop. All else is the server thread's.
 */
@Mixin(PrepareSpawnTask.class)
public abstract class PlayerFileLoginMixin {
    @Shadow
    @Final
    private NameAndId nameAndId;

    /** Vanilla's start, until the files are there. Written before {@link #vanadium$login}. */
    @Unique
    private volatile @Nullable Runnable vanadium$start;

    @Unique
    private volatile @Nullable PlayerLogin vanadium$login;

    @Unique
    private volatile boolean vanadium$closed;

    @WrapMethod(method = "start")
    private void vanadium$readFilesFirst(Consumer<Packet<?>> connection, Operation<Void> original) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files == null) {
            original.call(connection);
            return;
        }

        this.vanadium$start = () -> original.call(connection);
        PlayerLogin login = files.openLogin(this.nameAndId);
        this.vanadium$login = login;
        if (this.vanadium$closed) {
            // The connection ended meanwhile.
            login.close();
        }
    }

    @WrapMethod(method = "tick")
    private boolean vanadium$awaitFiles(Operation<Boolean> original) {
        PlayerLogin login = this.vanadium$login;
        Runnable start = this.vanadium$start;
        if (login != null && start != null) {
            if (!login.isReady()) {
                return false;
            }
            this.vanadium$start = null;
            start.run();
        }
        return original.call();
    }

    @WrapMethod(method = "spawnPlayer")
    private ServerPlayer vanadium$releaseFiles(Connection connection, CommonListenerCookie cookie,
            Operation<ServerPlayer> original) {
        try {
            return original.call(connection, cookie);
        } finally {
            this.vanadium$closeLogin();
        }
    }

    @Inject(method = "close", at = @At("HEAD"))
    private void vanadium$giveUp(CallbackInfo ci) {
        this.vanadium$closed = true;
        this.vanadium$closeLogin();
    }

    @Unique
    private void vanadium$closeLogin() {
        PlayerLogin login = this.vanadium$login;
        if (login != null) {
            login.close();
        }
    }
}
