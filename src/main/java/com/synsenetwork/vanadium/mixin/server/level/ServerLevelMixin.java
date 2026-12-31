package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.datafixers.DataFixer;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.chunk.WorldBorderCacheAccess;
import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.navigation.BlockChanges;
import com.synsenetwork.vanadium.navigation.BlockChangesAccess;
import com.synsenetwork.vanadium.network.PlayerConnectionAccess;
import com.synsenetwork.vanadium.tick.Attempt;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tracking.EntityTrackerAccess;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvent;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ReputationEventHandler;
import net.minecraft.world.entity.ai.village.ReputationEventType;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.CustomSpawner;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.entity.ChunkStatusUpdateListener;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.storage.LevelStorageSource;
import org.jspecify.annotations.Nullable;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collections;
import java.util.Iterator;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;

/**
 * Holds what the stages keep per level (block changes, players' positions), and makes the level's own collections,
 * border and block events fit for parallel ticks.
 */
@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin implements BlockChangesAccess, PlayerPositionsAccess {
    @Shadow
    @Final
    @Mutable
    Set<Mob> navigatingMobs;

    @Shadow
    @Final
    private ObjectLinkedOpenHashSet<BlockEventData> blockEvents;

    @Shadow
    @Final
    private ServerChunkCache chunkSource;

    @Unique
    private volatile @Nullable WorldBorder vanadium$worldBorder;

    @Unique
    private BlockChanges vanadium$blockChanges;

    @Unique
    private @Nullable PlayerPositions vanadium$playerPositions;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$initialize(CallbackInfo ci) {
        this.vanadium$blockChanges = new BlockChanges();
        // Mobs enter and leave it on any worker; only a disabled Vanadium still reads it.
        this.navigatingMobs = ConcurrentHashMap.newKeySet();
        ((WorldBorderCacheAccess) this.chunkSource.getDataStorage())
                .vanadium$setWorldBorderInvalidator(() -> this.vanadium$worldBorder = null);
    }

    /**
     * Caches the initialized {@link WorldBorder} directly on the level so entity moves and spawn checks avoid
     * {@code SavedDataStorage.computeIfAbsent} on every call. Invalidated whenever {@code SavedDataStorage.set}
     * replaces {@code WorldBorder.TYPE}.
     */
    @WrapMethod(method = "getWorldBorder")
    private WorldBorder vanadium$getWorldBorder(Operation<WorldBorder> original) {
        WorldBorder cached = this.vanadium$worldBorder;
        if (cached != null) {
            return cached;
        }

        WorldBorder border = original.call();
        this.vanadium$worldBorder = border;
        return border;
    }

    @Override
    public BlockChanges vanadium$blockChanges() {
        return this.vanadium$blockChanges;
    }

    @Override
    public @Nullable PlayerPositions vanadium$playerPositions() {
        return this.vanadium$playerPositions;
    }

    @Override
    public void vanadium$setPlayerPositions(@Nullable PlayerPositions positions) {
        this.vanadium$playerPositions = positions;
    }

    /**
     * Vanilla asks every mob here whether the changed block is near its path; {@link BlockChanges} has the mobs look
     * instead.
     */
    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE",
            target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"))
    private Iterator<Mob> vanadium$noteBlockChange(Set<Mob> mobs, BlockPos pos) {
        if (!Vanadium.config().enabled) {
            return mobs.iterator();
        }

        this.vanadium$blockChanges.note(pos);
        return Collections.emptyIterator();
    }

    @Redirect(method = "<init>", at = @At(value = "NEW",
            target = "(Lnet/minecraft/server/level/ServerLevel;"
                    + "Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;"
                    + "Lcom/mojang/datafixers/DataFixer;"
                    + "Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;"
                    + "Ljava/util/concurrent/Executor;Lnet/minecraft/world/level/chunk/ChunkGenerator;"
                    + "IIZLnet/minecraft/world/level/entity/ChunkStatusUpdateListener;)"
                    + "Lnet/minecraft/server/level/ServerChunkCache;"))
    private ServerChunkCache vanadium$createChunkCache(ServerLevel world, LevelStorageSource.LevelStorageAccess session,
                                              DataFixer dataFixer, StructureTemplateManager structureTemplateManager,
                                              Executor workerExecutor, ChunkGenerator chunkGenerator, int viewDistance,
                                              int simulationDistance, boolean dsync,
                                              ChunkStatusUpdateListener chunkStatusChangeListener) {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "a level needs a running server");
        return new ParallelChunkCache(world, session, dataFixer, structureTemplateManager, workerExecutor,
                chunkGenerator, viewDistance, simulationDistance, dsync, chunkStatusChangeListener,
                vanadium.arrivals(), vanadium.asyncLocate());
    }

    @Inject(method = "tickNonPassenger", at = @At("HEAD"), cancellable = true)
    private void vanadium$awaitChunks(Entity entity, CallbackInfo ci) {
        if (entity instanceof ServerPlayer player && player.connection instanceof PlayerConnectionAccess connection
                && connection.vanadium$heldInput().lacksChunks()) {
            ci.cancel();
        }
    }

    /** Who gets off its vehicle, or is pulled off, in the middle of this tick is no longer its vehicle's. */
    @WrapMethod(method = "tickPassenger")
    private void vanadium$tickPassenger(Entity vehicle, Entity entity, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            original.call(vehicle, entity);
            return;
        }
        if (!vanadium.interactions().beginPassenger(vehicle, entity)) {
            return;
        }

        try {
            original.call(vehicle, entity);
        } finally {
            vanadium.interactions().endPassenger(vehicle, entity);
        }
    }

    /**
     * The rest of a player's tick, which vanilla runs from the server's connection list
     * ({@code ServerGamePacketListenerImplMixin}).
     */
    @Inject(method = "tickNonPassenger", at = @At("RETURN"))
    private void vanadium$tickPlayers(Entity entity, CallbackInfo ci) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null && vanadium.interactions().isActive()) {
            vanadium$tickPlayersOf(entity, vanadium.interactions());
        }
    }

    @Unique
    private static void vanadium$tickPlayersOf(Entity entity, Interactions interactions) {
        if (entity instanceof ServerPlayer player && player.connection instanceof PlayerConnectionAccess connection) {
            connection.vanadium$tickInWave();
        }
        for (Entity passenger : entity.getPassengers()) {
            if (!interactions.beginPassenger(entity, passenger)) {
                continue;
            }

            try {
                vanadium$tickPlayersOf(passenger, interactions);
            } finally {
                interactions.endPassenger(entity, passenger);
            }
        }
    }

    /** The clients get a new entity when the tick ends. Until then they would not play its sounds. */
    @Inject(method = "playSeededSound(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/world/entity/Entity;"
            + "Lnet/minecraft/core/Holder;Lnet/minecraft/sounds/SoundSource;FFJ)V",
            at = @At("HEAD"), cancellable = true)
    private void vanadium$playWhereItIs(@Nullable Entity except, Entity sourceEntity, Holder<SoundEvent> sound,
                                        SoundSource source, float volume, float pitch, long seed, CallbackInfo ci) {
        if (!((EntityTrackerAccess) this.chunkSource.chunkMap).vanadium$tracker().isNew(sourceEntity)) {
            return;
        }

        ((ServerLevel) (Object) this).playSeededSound(except, sourceEntity.getX(), sourceEntity.getY(),
                sourceEntity.getZ(), sound, source, volume, pitch, seed);
        ci.cancel();
    }

    /** Who sees a villager being killed remembers it, and may be in the middle of telling others what it remembers. */
    @WrapMethod(method = "onReputationEvent")
    private void vanadium$rememberAfterWave(ReputationEventType type, Entity source, ReputationEventHandler target,
                                            Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(type, source, target));
    }

    /** Phantoms, patrols, cats, sieges and traders look for a place up to 96 blocks from a player. */
    @WrapOperation(method = "tickCustomSpawners", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/CustomSpawner;tick(Lnet/minecraft/server/level/ServerLevel;Z)V"))
    private void vanadium$spawnWithoutWaiting(CustomSpawner spawner, ServerLevel level, boolean spawnEnemies,
                                              Operation<Void> original) {
        if (Vanadium.config().enabled) {
            Attempt.tick(it -> original.call(it, level, spawnEnemies), spawner);
        } else {
            original.call(spawner, level, spawnEnemies);
        }
    }

    /** An event whose chunk has been unloaded since stays queued until it is back. */
    @WrapOperation(method = "runBlockEvents", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;shouldTickBlocksAt(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean vanadium$awaitChunkOfEvent(ServerLevel level, BlockPos pos, Operation<Boolean> original) {
        return original.call(level, pos) && level.isLoaded(pos);
    }

    @WrapMethod(method = "blockEvent")
    private void vanadium$queueBlockEvent(BlockPos pos, Block block, int type, int data, Operation<Void> original) {
        synchronized (this.blockEvents) {
            original.call(pos, block, type, data);
        }
    }

    @WrapMethod(method = "clearBlockEvents")
    private void vanadium$clearBlockEvents(BoundingBox area, Operation<Void> original) {
        synchronized (this.blockEvents) {
            original.call(area);
        }
    }

    @WrapMethod(method = "runBlockEvents")
    private void vanadium$runBlockEvents(Operation<Void> original) {
        // One serial consumer; callbacks can reentrantly enqueue into the same ordered set.
        synchronized (this.blockEvents) {
            original.call();
        }
    }

    @Redirect(method = "sendBlockUpdated", at = @At(value = "FIELD",
            target = "Lnet/minecraft/server/level/ServerLevel;isUpdatingNavigations:Z", opcode = Opcodes.PUTFIELD))
    private void vanadium$skipUpdatingFlag(ServerLevel instance, boolean value) {

    }

    /**
     * Overrides the interface's default method, so it keeps its name. Biome reads (mob AI, weather, spawning) ask for
     * {@code BIOMES} status, which vanilla serves through the chunk-load path. For a loaded full chunk vanilla returns
     * its {@code ImposterProtoChunk}, which delegates biome reads to the full chunk, so the lock-free full-chunk
     * lookup gives the same answer.
     */
    public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
        ServerChunkCache source = ((ServerLevel) (Object) this).getChunkSource();
        int chunkX = QuartPos.toSection(quartX);
        int chunkZ = QuartPos.toSection(quartZ);
        LevelChunk loaded = source.getChunkNow(chunkX, chunkZ);
        if (loaded != null) {
            return loaded.getNoiseBiome(quartX, quartY, quartZ);
        }

        ChunkAccess chunk = source.getChunk(chunkX, chunkZ, ChunkStatus.BIOMES, false);
        return chunk != null ? chunk.getNoiseBiome(quartX, quartY, quartZ)
                : ((ServerLevel) (Object) this).getUncachedNoiseBiome(quartX, quartY, quartZ);
    }
}
