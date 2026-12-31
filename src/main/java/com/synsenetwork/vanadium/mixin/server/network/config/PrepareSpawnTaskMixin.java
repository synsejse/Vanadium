package com.synsenetwork.vanadium.mixin.server.network.config;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.server.players.NameAndId;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Preloads player `.dat`, `stats/*.json` and `advancements/*.json` off the server thread during the
 * configuration phase so `PrepareSpawnTask.start`, `Ready.spawn` and `placeNewPlayer` do no disk I/O.
 */
@Mixin(PrepareSpawnTask.class)
public abstract class PrepareSpawnTaskMixin {
    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    @Final
    private NameAndId nameAndId;

    @Shadow
    public abstract void start(Consumer<Packet<?>> sender);

    @Unique
    private CompletableFuture<Void> vanadium$preloadFuture;

    @Unique
    private AtomicBoolean vanadium$preloadCancelled;

    @Unique
    private Consumer<Packet<?>> vanadium$pendingSender;

    @Unique
    private boolean vanadium$preloaded;

    @WrapMethod(method = "start")
    private void vanadium$startAsyncPreload(Consumer<Packet<?>> sender, Operation<Void> original) {
        if (this.vanadium$preloaded || !AsyncPlayerIo.isEnabled()) {
            this.vanadium$preloaded = false;
            original.call(sender);
            return;
        }

        this.vanadium$pendingSender = sender;
        AtomicBoolean cancelled = new AtomicBoolean(false);
        this.vanadium$preloadCancelled = cancelled;
        this.vanadium$preloadFuture = AsyncPlayerIo.preloadPlayer(this.server, this.nameAndId, cancelled);
    }

    @WrapMethod(method = "tick")
    private boolean vanadium$tickAsyncPreload(Operation<Boolean> original) {
        CompletableFuture<Void> future = this.vanadium$preloadFuture;
        if (future != null) {
            if (!future.isDone()) {
                return false;
            }

            this.vanadium$preloadFuture = null;
            this.vanadium$preloadCancelled = null;
            Consumer<Packet<?>> sender = this.vanadium$pendingSender;
            this.vanadium$pendingSender = null;
            future.join();
            this.vanadium$preloaded = true;
            this.start(sender);
        }
        return original.call();
    }

    @WrapMethod(method = "spawnPlayer")
    private ServerPlayer vanadium$evictAfterSpawn(Connection connection, CommonListenerCookie cookie,
            Operation<ServerPlayer> original) {
        try {
            return original.call(connection, cookie);
        } finally {
            AsyncPlayerIo.evictPreloaded(this.server, this.nameAndId.id());
        }
    }

    @WrapMethod(method = "close")
    private void vanadium$cancelPreloadOnClose(Operation<Void> original) {
        CompletableFuture<Void> future = this.vanadium$preloadFuture;
        AtomicBoolean cancelled = this.vanadium$preloadCancelled;
        this.vanadium$preloadFuture = null;
        this.vanadium$preloadCancelled = null;
        this.vanadium$pendingSender = null;
        this.vanadium$preloaded = false;
        if (cancelled != null) {
            cancelled.set(true);
        }
        if (future != null) {
            future.cancel(false);
        }
        AsyncPlayerIo.evictPreloaded(this.server, this.nameAndId.id());
        original.call();
    }
}
