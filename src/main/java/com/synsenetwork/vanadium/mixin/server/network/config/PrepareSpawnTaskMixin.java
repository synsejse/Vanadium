package com.synsenetwork.vanadium.mixin.server.network.config;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.PlayerPreload;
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

import java.util.function.Consumer;

/**
 * Reads a player's files ahead during the configuration phase, in the background. {@code PrepareSpawnTask.start},
 * {@code Ready.spawn} and {@code placeNewPlayer} would read them from the disk while everybody waits.
 */
@Mixin(PrepareSpawnTask.class)
public abstract class PrepareSpawnTaskMixin {
    @Shadow
    @Final
    private NameAndId nameAndId;

    /** Null unless the files are being read. */
    @Unique
    private @Nullable PlayerPreload vanadium$preload;

    @WrapMethod(method = "start")
    private void vanadium$preloadFirst(Consumer<Packet<?>> sender, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.asyncPlayerIo().isEnabled()) {
            original.call(sender);
            return;
        }

        this.vanadium$preload = new PlayerPreload(vanadium.asyncPlayerIo().preload(this.nameAndId),
                () -> original.call(sender));
    }

    @WrapMethod(method = "tick")
    private boolean vanadium$awaitPreload(Operation<Boolean> original) {
        PlayerPreload preload = this.vanadium$preload;
        if (preload != null) {
            if (!preload.files().isDone()) {
                return false;
            }

            this.vanadium$preload = null;
            preload.start().run();
        }
        return original.call();
    }

    @WrapMethod(method = "spawnPlayer")
    private ServerPlayer vanadium$evictAfterSpawn(Connection connection, CommonListenerCookie cookie,
                                                  Operation<ServerPlayer> original) {
        try {
            return original.call(connection, cookie);
        } finally {
            this.vanadium$evictPreloaded();
        }
    }

    @WrapMethod(method = "close")
    private void vanadium$cancelPreload(Operation<Void> original) {
        PlayerPreload preload = this.vanadium$preload;
        if (preload != null) {
            this.vanadium$preload = null;
            preload.files().cancel(false);
        }
        this.vanadium$evictPreloaded();
        original.call();
    }

    @Unique
    private void vanadium$evictPreloaded() {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.asyncPlayerIo().evictPreloaded(this.nameAndId.id());
        }
    }
}
