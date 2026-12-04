package com.synsenetwork.vanadium.mixin.server.level;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.datafixers.DataFixer;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.chunk.WorldBorderCacheAccess;
import com.synsenetwork.vanadium.navigation.NavigationAccess;
import com.synsenetwork.vanadium.navigation.NavigationIndex;
import com.synsenetwork.vanadium.stage.DimensionTickAccess;
import com.synsenetwork.vanadium.stage.EntityStage;
import com.synsenetwork.vanadium.stage.EntityTickAccess;
import com.synsenetwork.vanadium.stage.ScheduledTickStage;
import com.synsenetwork.vanadium.tick.Stage;
import it.unimi.dsi.fastutil.objects.ObjectLinkedOpenHashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.SleepStatus;
import net.minecraft.util.debug.DebugSubscriptions;
import net.minecraft.util.debug.LevelDebugSynchronizers;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.TickRateManager;
import net.minecraft.world.clock.ClockTimeMarkers;
import net.minecraft.world.clock.WorldClock;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.raid.Raids;
import net.minecraft.world.level.BlockEventData;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.border.WorldBorder;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.dimension.end.EnderDragonFight;
import net.minecraft.world.level.entity.ChunkStatusUpdateListener;
import net.minecraft.world.level.entity.EntityTickList;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.ticks.LevelTicks;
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

@Mixin(ServerLevel.class)
public abstract class ServerLevelMixin implements NavigationAccess, EntityTickAccess, DimensionTickAccess {

    @Shadow
    @Final
    @Mutable
    Set<Mob> navigatingMobs;

    @Shadow
    @Final
    private ObjectLinkedOpenHashSet<BlockEventData> blockEvents;

    @Shadow
    @Final
    private EntityTickList entityTickList;

    @Shadow
    private boolean handlingTick;

    @Shadow
    @Final
    private SleepStatus sleepStatus;

    @Shadow
    @Final
    private List<ServerPlayer> players;

    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    @Final
    private LevelTicks<Block> blockTicks;

    @Shadow
    @Final
    private LevelTicks<Fluid> fluidTicks;

    @Shadow
    @Final
    protected Raids raids;

    @Shadow
    @Final
    private ServerChunkCache chunkSource;

    @Shadow
    private int emptyTime;

    @Shadow
    private EnderDragonFight dragonFight;

    @Shadow
    @Final
    private PersistentEntitySectionManager<Entity> entityManager;

    @Shadow
    @Final
    private LevelDebugSynchronizers debugSynchronizers;

    @Shadow
    private void advanceWeatherCycle() {
        throw new AssertionError();
    }

    @Shadow
    private void wakeUpAllPlayers() {
        throw new AssertionError();
    }

    @Shadow
    public abstract void resetWeatherCycle();

    @Shadow
    protected abstract void tickTime();

    @Shadow
    private void tickBlock(BlockPos pos, Block block) {
        throw new AssertionError();
    }

    @Shadow
    private void tickFluid(BlockPos pos, Fluid fluid) {
        throw new AssertionError();
    }

    @Shadow
    private void runBlockEvents() {
        throw new AssertionError();
    }

    @Shadow
    public abstract void resetEmptyTime();

    @Shadow
    public abstract void tickNonPassenger(Entity entity);

    @Unique
    private volatile @Nullable WorldBorder vanadium$worldBorder;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void initializeNavigations(CallbackInfo ci) {
        navigatingMobs = new NavigationIndex();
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
        if (cached != null) return cached;
        WorldBorder border = original.call();
        this.vanadium$worldBorder = border;
        return border;
    }

    @Override
    public NavigationIndex vanadium$navigations() {
        return (NavigationIndex) navigatingMobs;
    }

    @WrapMethod(method = "sendBlockUpdated")
    private void guardNavigationCandidateScratch(BlockPos pos, BlockState oldState, BlockState newState, int flags,
                                                 Operation<Void> original) {
        boolean ownsScan = Vanadium.config.enabled && NavigationIndex.enterCandidateScan();
        try {
            original.call(pos, oldState, newState, flags);
        } finally {
            if (ownsScan) NavigationIndex.exitCandidateScan();
        }
    }

    @Redirect(method = "sendBlockUpdated", at = @At(value = "INVOKE", target = "Ljava/util/Set;iterator()Ljava/util/Iterator;"))
    private Iterator<Mob> navigationCandidates(Set<Mob> mobs, BlockPos pos) {
        return Vanadium.config.enabled ? vanadium$navigations().candidateIterator(pos) : mobs.iterator();
    }

    @Redirect(method = "<init>", at = @At(value = "NEW", target = "(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/world/level/storage/LevelStorageSource$LevelStorageAccess;Lcom/mojang/datafixers/DataFixer;Lnet/minecraft/world/level/levelgen/structure/templatesystem/StructureTemplateManager;Ljava/util/concurrent/Executor;Lnet/minecraft/world/level/chunk/ChunkGenerator;IIZLnet/minecraft/world/level/entity/ChunkStatusUpdateListener;)Lnet/minecraft/server/level/ServerChunkCache;"))
    private ServerChunkCache createChunkCache(ServerLevel world, LevelStorageSource.LevelStorageAccess session, DataFixer dataFixer, StructureTemplateManager structureTemplateManager, Executor workerExecutor, ChunkGenerator chunkGenerator, int viewDistance, int simulationDistance, boolean dsync, ChunkStatusUpdateListener chunkStatusChangeListener) {
        return new ParallelChunkCache(world, session, dataFixer, structureTemplateManager, workerExecutor, chunkGenerator, viewDistance, simulationDistance, dsync, chunkStatusChangeListener);
    }

    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/ticks/LevelTicks;tick(JILjava/util/function/BiConsumer;)V"))
    private <T> void dispatchScheduledTicks(LevelTicks<T> ticks, long time, int maxTicks, BiConsumer<BlockPos, T> ticker) {
        ScheduledTickStage.dispatch(ticks, time, maxTicks, ticker);
    }

    @Inject(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"))
    private void beginEntityTicks(BooleanSupplier shouldKeepTicking, CallbackInfo ci) {
        Vanadium.scheduler.begin(Stage.ENTITY);
    }

    @Override
    public EntityStage vanadium$entityStage() {
        return ((EntityTickAccess) entityTickList).vanadium$entityStage();
    }

    /**
     * Runs vanilla's complete per-entity body (removal and frozen checks, despawn check, ticking-range
     * lookup, vehicle handling, tick) as persistent per-entity tasks in one flat wave. Serial-rule entities
     * run the body inline first, as before the wave. Changes to the tick list apply at the next dispatch.
     * A frozen game (not stepping) runs the body serially, as vanilla: it ticks only players and their vehicles.
     */
    @Redirect(method = "tick", at = @At(value = "INVOKE", target = "Lnet/minecraft/world/level/entity/EntityTickList;forEach(Ljava/util/function/Consumer;)V"))
    private void dispatchEntityTicks(EntityTickList list, Consumer<Entity> body) {
        ((EntityTickAccess) list).vanadium$entityStage().dispatch(body, ((ServerLevel) (Object) this).tickRateManager().runsNormally());
    }

    @WrapMethod(method = "blockEvent")
    private void queueBlockEvent(BlockPos pos, Block block, int type, int data, Operation<Void> original) {
        synchronized (blockEvents) {
            original.call(pos, block, type, data);
        }
    }

    @WrapMethod(method = "clearBlockEvents")
    private void clearBlockEvents(BoundingBox area, Operation<Void> original) {
        synchronized (blockEvents) {
            original.call(area);
        }
    }

    @WrapMethod(method = "runBlockEvents")
    private void runBlockEvents(Operation<Void> original) {
        // One serial consumer; callbacks can reentrantly enqueue into the same ordered set.
        synchronized (blockEvents) {
            original.call();
        }
    }

    @Redirect(method = "sendBlockUpdated", at = @At(value = "FIELD", target = "Lnet/minecraft/server/level/ServerLevel;isUpdatingNavigations:Z", opcode = Opcodes.PUTFIELD))
    private void skipSendBlockUpdatedCheck(ServerLevel instance, boolean value) {

    }

    /**
     * Biome reads (mob AI, weather, spawning) ask for {@code BIOMES} status, which vanilla serves through
     * the chunk-load path. For a loaded full chunk vanilla returns its
     * {@code ImposterProtoChunk}, which delegates biome reads to the full chunk, so the lock-free
     * full-chunk lookup gives the same answer.
     */
    public Holder<Biome> getNoiseBiome(int quartX, int quartY, int quartZ) {
        ServerChunkCache source = ((ServerLevel) (Object) this).getChunkSource();
        int chunkX = QuartPos.toSection(quartX);
        int chunkZ = QuartPos.toSection(quartZ);
        LevelChunk loaded = source.getChunkNow(chunkX, chunkZ);
        if (loaded != null) return loaded.getNoiseBiome(quartX, quartY, quartZ);
        ChunkAccess chunk = source.getChunk(chunkX, chunkZ, ChunkStatus.BIOMES, false);
        return chunk != null ? chunk.getNoiseBiome(quartX, quartY, quartZ)
                : ((ServerLevel) (Object) this).getUncachedNoiseBiome(quartX, quartY, quartZ);
    }

    @Override
    public boolean vanadium$isActiveForParallelTick() {
        return this.emptyTime < 300 || this.chunkSource.hasActiveTickets() || !this.players.isEmpty();
    }

    @Override
    public void vanadium$tickPreScheduled() {
        ServerLevel self = (ServerLevel) (Object) this;
        ProfilerFiller profiler = Profiler.get();
        this.handlingTick = true;
        self.environmentAttributes().invalidateTickCache();
        profiler.push("world border");
        self.getWorldBorder().tick();
        profiler.popPush("weather");
        this.advanceWeatherCycle();
        profiler.pop();
        int sleepPercentage = self.getGameRules().get(GameRules.PLAYERS_SLEEPING_PERCENTAGE);
        if (this.sleepStatus.areEnoughSleeping(sleepPercentage)
                && this.sleepStatus.areEnoughDeepSleeping(sleepPercentage, this.players)) {
            Optional<Holder<WorldClock>> clock = self.dimensionType().defaultClock();
            if (self.getGameRules().get(GameRules.ADVANCE_TIME) && clock.isPresent()) {
                this.server.clockManager().moveToTimeMarker(clock.get(), ClockTimeMarkers.WAKE_UP_FROM_SLEEP);
            }
            this.wakeUpAllPlayers();
            if (self.getGameRules().get(GameRules.ADVANCE_WEATHER) && self.isRaining()) {
                this.resetWeatherCycle();
            }
        }
        self.updateSkyBrightness();
        this.tickTime();
    }

    @Override
    public void vanadium$tickScheduledSerial() {
        ServerLevel self = (ServerLevel) (Object) this;
        if (self.isDebug()) return;
        long gameTime = self.getGameTime();
        this.blockTicks.tick(gameTime, 65536, this::tickBlock);
        this.fluidTicks.tick(gameTime, 65536, this::tickFluid);
    }

    @Override
    public boolean vanadium$tickChunksAndEvents(BooleanSupplier shouldKeepTicking) {
        ServerLevel self = (ServerLevel) (Object) this;
        ProfilerFiller profiler = Profiler.get();
        profiler.push("raid");
        this.raids.tick(self);
        profiler.popPush("chunkSource");
        this.chunkSource.tick(shouldKeepTicking, true);
        profiler.popPush("blockEvents");
        this.runBlockEvents();
        this.handlingTick = false;
        profiler.pop();
        if (this.chunkSource.hasActiveTickets()) {
            this.resetEmptyTime();
        }
        this.emptyTime++;
        boolean tickEntities = this.emptyTime < 300;
        if (tickEntities && this.dragonFight != null) {
            profiler.push("dragonFight");
            this.dragonFight.tick();
            profiler.pop();
        }
        return tickEntities;
    }

    @Override
    public Consumer<Entity> vanadium$entityTickConsumer() {
        ServerLevel self = (ServerLevel) (Object) this;
        TickRateManager tickRateManager = self.tickRateManager();
        ProfilerFiller profiler = Profiler.get();
        return entity -> {
            if (entity.isRemoved() || tickRateManager.isEntityFrozen(entity)) return;
            profiler.push("checkDespawn");
            entity.checkDespawn();
            profiler.pop();
            if (!(entity instanceof ServerPlayer)
                    && !this.chunkSource.chunkMap.getDistanceManager().inEntityTickingRange(entity.chunkPosition().pack())) {
                return;
            }
            Entity vehicle = entity.getVehicle();
            if (vehicle != null) {
                if (!vehicle.isRemoved() && vehicle.hasPassenger(entity)) return;
                entity.stopRiding();
            }
            profiler.push("tick");
            self.guardEntityTick(this::tickNonPassenger, entity);
            profiler.pop();
        };
    }

    @Override
    public void vanadium$tickPostBlockEntities() {
        ServerLevel self = (ServerLevel) (Object) this;
        ProfilerFiller profiler = Profiler.get();
        profiler.push("entityManagement");
        this.entityManager.tick();
        profiler.popPush("debugSynchronizers");
        if (this.debugSynchronizers.hasAnySubscriberFor(DebugSubscriptions.NEIGHBOR_UPDATES)) {
            self.neighborUpdater.setDebugListener(pos ->
                    this.debugSynchronizers.broadcastEventToTracking(pos, DebugSubscriptions.NEIGHBOR_UPDATES, pos));
        } else {
            self.neighborUpdater.setDebugListener(null);
        }
        this.debugSynchronizers.tick(this.server.debugSubscribers());
        profiler.pop();
        this.chunkSource.randomState().garbageCollect();
    }

    @Override
    public LevelTicks<Block> vanadium$blockTicks() {
        return this.blockTicks;
    }

    @Override
    public LevelTicks<Fluid> vanadium$fluidTicks() {
        return this.fluidTicks;
    }

    @Override
    public BiConsumer<BlockPos, Block> vanadium$blockTicker() {
        return this::tickBlock;
    }

    @Override
    public BiConsumer<BlockPos, Fluid> vanadium$fluidTicker() {
        return this::tickFluid;
    }
}
