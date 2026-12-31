package com.synsenetwork.vanadium.mixin.server.network;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.network.JoiningConnectionAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.network.ServerConfigurationPacketListenerImpl;
import net.minecraft.server.network.config.PrepareSpawnTask;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.stream.Stream;

/**
 * A join takes several milliseconds of the server thread, and vanilla handles all that have arrived at once, each after
 * waiting until the entities around the player are read from disk. Here that wait is the joining player's alone, and
 * joins take turns in the server's spare time, at least one per tick.
 */
@Mixin(ServerConfigurationPacketListenerImpl.class)
public abstract class ServerConfigurationPacketListenerImplMixin implements JoiningConnectionAccess {
    /** How far around the player's chunk {@code PrepareSpawnTask.Ready} waits for entities. */
    @Unique
    private static final int VANADIUM$ENTITY_RADIUS = 3;

    @Shadow
    @Nullable
    private PrepareSpawnTask prepareSpawnTask;

    /** Handles the client's last packet of this phase, once it has come. */
    @Unique
    @Nullable
    private Runnable vanadium$join;

    @Unique
    private boolean vanadium$joinQueued;

    @Override
    public void vanadium$joinWhenReady(Runnable join) {
        this.vanadium$join = join;
        this.vanadium$joinIfReady();
    }

    /** After that packet the client expects the game's packets: it would misread a keep-alive and never answer it. */
    @WrapWithCondition(method = "tick", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/network/ServerConfigurationPacketListenerImpl;keepConnectionAlive()V"))
    private boolean vanadium$isConfiguring(ServerConfigurationPacketListenerImpl self) {
        return this.vanadium$join == null;
    }

    @Inject(method = "tick", at = @At("TAIL"))
    private void vanadium$keepWaiting(CallbackInfo ci) {
        this.vanadium$joinIfReady();
    }

    @Unique
    private void vanadium$joinIfReady() {
        Runnable join = this.vanadium$join;
        VanadiumServer vanadium = VanadiumServer.instance();
        if (join == null || vanadium == null || this.vanadium$joinQueued || !this.vanadium$hasEntities()) {
            return;
        }

        this.vanadium$joinQueued = true;
        vanadium.spareTime().addUrgent(() -> {
            join.run();
            return false;
        });
    }

    @Unique
    private boolean vanadium$hasEntities() {
        // Without a prepared place vanilla reports the error.
        if (this.prepareSpawnTask == null || !(this.prepareSpawnTask.state instanceof PrepareSpawnTask.Ready ready)) {
            return true;
        }

        // Ticks do this, but there are none while nobody is online: such a server pauses, and a world for one starts
        // paused.
        ready.spawnLevel.entityManager.processPendingLoads();
        ChunkPos center = ChunkPos.containing(BlockPos.containing(ready.spawnPosition));
        try (Stream<ChunkPos> chunks = ChunkPos.rangeClosed(center, VANADIUM$ENTITY_RADIUS)) {
            return chunks.allMatch(chunk -> ready.spawnLevel.areEntitiesLoaded(chunk.pack()));
        }
    }
}
