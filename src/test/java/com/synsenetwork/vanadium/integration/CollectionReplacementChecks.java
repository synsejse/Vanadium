package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongByteMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongLongMap;
import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import com.synsenetwork.vanadium.concurrent.PerThreadRandomSource;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.stage.BlockEntityStage;
import com.synsenetwork.vanadium.stage.ChunkStageAccess;
import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.entity.EntityLookup;
import net.minecraft.world.ticks.LevelTicks;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Every vanilla collection Vanadium replaces must hold the replacement at runtime. Mixin can drop {@code @Shadow} field
 * initializers when a mixin also adds initialized fields, which no compile-time check would notice. Every level also
 * needs its own stage owners, which the same {@code <init>} RETURN hooks install.
 */
final class CollectionReplacementChecks {
    /**
     * {@code SimulationChunkTracker}'s default level: vanilla's 33, which C2ME's no-tick view distance raises by one.
     */
    private static final byte SIMULATION_DEFAULT_LEVEL = 34;

    /**
     * {@code DistanceManager.naturalSpawnChunkCounter}'s default level ({@code maxDistance + 2} for
     * {@code maxDistance = 8}).
     */
    private static final byte NATURAL_SPAWN_DEFAULT_LEVEL = 10;

    /** {@code PoiManager.DistanceTracker}'s default level (vanilla's). */
    private static final byte POI_DEFAULT_LEVEL = 7;

    private static final Field STAGE_LEVEL = Reflection.field(BlockEntityStage.class, "level");

    private final ServerLevel level;
    private final List<String> failures = new ArrayList<>();

    CollectionReplacementChecks(ServerLevel level) {
        this.level = level;
    }

    void run() {
        ServerChunkCache source = this.level.getChunkSource();
        Object chunkMap = source.chunkMap;
        Object distanceManager = value(chunkMap, "distanceManager");
        Object entityTicks = value(this.level, "entityTickList");
        this.expect(source, "chunkHoldersToBroadcast", ConcurrentHashMap.KeySetView.class);
        this.expect(chunkMap, "entityMap", ConcurrentIntObjectMap.class);
        this.expectLevels(value(distanceManager, "simulationChunkTracker"), "chunks", SIMULATION_DEFAULT_LEVEL);
        this.expectLevels(value(distanceManager, "naturalSpawnChunkCounter"), "chunks", NATURAL_SPAWN_DEFAULT_LEVEL);
        this.expectLevels(value(this.level.getPoiManager(), "distanceTracker"), "levels", POI_DEFAULT_LEVEL);
        this.expect(entityTicks, "active", ConcurrentIntObjectMap.class);
        this.expect(source.getDataStorage(), "cache", ConcurrentHashMap.class);
        this.expect(new EntityLookup<Entity>(), "byUuid", ConcurrentHashMap.class);
        this.expect(new ClassInstanceMultiMap<>(Entity.class), "byClass", ConcurrentHashMap.class);
        this.expect(new ClassInstanceMultiMap<>(Entity.class), "allInstances", CopyOnWriteArrayList.class);
        this.checkPoiSection();

        for (ServerLevel each : this.level.getServer().getAllLevels()) {
            this.checkStageOwners(each);
        }
        check(this.failures.isEmpty(),
                "Vanilla collections were not replaced:\n" + String.join("\n", this.failures));
    }

    /** Sets inside the per-type map are created on first use, by the section's add. */
    private void checkPoiSection() {
        PoiSection section = new PoiSection(() -> {
        });
        section.add(new BlockPos(1, 2, 3), BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.HOME));
        this.expect(section, "byType", ConcurrentHashMap.class);
        List<?> sets = List.copyOf(((Map<?, ?>) value(section, "byType")).values());
        check(sets.size() == 1 && sets.getFirst() instanceof ConcurrentHashMap.KeySetView<?, ?>,
                "a section with one point of interest has the sets " + sets);
    }

    /** The level's stages are installed, and its own; its random numbers are per thread. */
    private void checkStageOwners(ServerLevel level) {
        String name = level.dimension().identifier().toString();
        if (!(level.getRandom() instanceof PerThreadRandomSource)) {
            this.failures.add(name + " draws random numbers from " + level.getRandom().getClass());
        }
        if (((ChunkStageAccess) level.getChunkSource()).vanadium$chunkStage() == null) {
            this.failures.add(name + " has no chunk stage");
        }
        this.checkTickingChunks(name, (ParallelChunkCache) level.getChunkSource());
        BlockEntityStage stage = Reflection.get(blockEntityStage(), level);
        if (stage == null) {
            this.failures.add(name + " has no block-entity stage");
        } else if (Reflection.get(STAGE_LEVEL, stage) != level) {
            this.failures.add(name + "'s block-entity stage belongs to another level");
        }
        this.checkScheduledTicks(name + " block ticks", level.getBlockTicks());
        this.checkScheduledTicks(name + " fluid ticks", level.getFluidTicks());
    }

    private void checkTickingChunks(String name, ParallelChunkCache cache) {
        for (long pos : cache.loadedChunkPositions()) {
            ChunkHolder holder = cache.getVisibleChunkIfPresent(pos);
            LevelChunk expected = holder == null ? null : holder.getTickingChunk();
            LevelChunk actual = cache.getTickingChunkNow(pos);
            if (actual != expected) {
                this.failures.add(name + " tickingChunks mismatch at " + pos + ": actual=" + actual
                        + " expected=" + expected);
                return;
            }
        }
    }

    private void checkScheduledTicks(String name, LevelTicks<?> ticks) {
        this.expect(name, ticks, "allContainers", ConcurrentLongObjectMap.class);
        this.expect(name, ticks, "nextTickForContainer", ConcurrentLongLongMap.class);
        long absent = ((Long2LongMap) value(ticks, "nextTickForContainer")).defaultReturnValue();
        if (absent != Long.MAX_VALUE) {
            this.failures.add(name + ": nextTickForContainer answers " + absent + " for absent keys, not "
                    + Long.MAX_VALUE);
        }
    }

    /**
     * The map of levels in the field is ours, and answers this level for absent keys. The constructor sets that default
     * on vanilla's map before the {@code <init>} RETURN install replaces it; a replacement that missed it would
     * answer 0.
     */
    private void expectLevels(Object owner, String field, byte absent) {
        this.expect(owner, field, ConcurrentLongByteMap.class);
        byte actual = ((Long2ByteMap) value(owner, field)).defaultReturnValue();
        if (actual != absent) {
            this.failures.add(owner.getClass().getSimpleName() + "." + field + " answers " + actual
                    + " for absent keys, not " + absent);
        }
    }

    private void expect(Object owner, String field, Class<?> type) {
        this.expect(owner.getClass().getSimpleName(), owner, field, type);
    }

    private void expect(String name, Object owner, String field, Class<?> type) {
        Object actual = value(owner, field);
        if (!type.isInstance(actual)) {
            this.failures.add(name + "." + field + " is a " + actual.getClass().getName());
        }
    }

    private static Object value(Object owner, String field) {
        for (Class<?> type = owner.getClass(); type != null; type = type.getSuperclass()) {
            for (Field declared : type.getDeclaredFields()) {
                if (declared.getName().equals(field)) {
                    return Reflection.get(Reflection.field(type, field), owner);
                }
            }
        }
        throw new AssertionError("no field " + field + " in " + owner.getClass());
    }

    /** Mixin may give the field another name. */
    private static Field blockEntityStage() {
        for (Field field : Level.class.getDeclaredFields()) {
            if (field.getType() == BlockEntityStage.class) {
                return Reflection.field(Level.class, field.getName());
            }
        }
        throw new AssertionError("Level has no field for its block-entity stage");
    }
}
