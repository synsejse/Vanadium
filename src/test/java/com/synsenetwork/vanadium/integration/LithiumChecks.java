package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.chunk.ParallelChunkCache;
import com.synsenetwork.vanadium.collections.ConcurrentIntObjectMap;
import com.synsenetwork.vanadium.collections.SectionColumns;
import com.synsenetwork.vanadium.concurrent.PerThreadRandValue;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.caffeinemc.mods.lithium.common.entity.EntityClassGroup;
import net.caffeinemc.mods.lithium.common.entity.movement.CollisionEntityClassGroups;
import net.caffeinemc.mods.lithium.common.util.deduplication.LithiumInterner;
import net.caffeinemc.mods.lithium.common.world.GameEventDispatcherStorage;
import net.caffeinemc.mods.lithium.common.world.LithiumData;
import net.caffeinemc.mods.lithium.common.world.WorldHelper;
import net.caffeinemc.mods.lithium.common.world.chunk.ClassGroupFilterableList;
import net.caffeinemc.mods.lithium.common.world.listeners.WorldBorderPositionListenerMulti;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.gameevent.BlockPositionSource;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.level.gameevent.GameEventListener;
import net.minecraft.world.level.gameevent.GameEventListenerRegistry;
import net.minecraft.world.level.gameevent.PositionSource;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CyclicBarrier;
import java.util.stream.LongStream;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Lithium's optimizations stay enabled on state that Vanadium's parallel stages share. */
final class LithiumChecks {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** What vanilla's {@code getBlockRandomPos} adds to the {@code randValue}, after multiplying it by 3. */
    private static final int RAND_VALUE_ADDEND = 1013904223;

    private static final Field POI_STORAGE = Reflection.field(SectionStorage.class, "storage");

    private static final Field LISTENER_SECTIONS =
            Reflection.field(LevelChunk.class, "gameEventListenerRegistrySections");

    /** Lithium's, merged into the level. */
    private static final Method RANDOM_TICK_INDEX =
            Reflection.method(ServerLevel.class, "getRandomBlockIndexForRandomTick");

    /** A listener at the world's origin that does nothing with what it hears. */
    private static final class IdleListener implements GameEventListener {
        @Override
        public PositionSource getListenerSource() {
            return new BlockPositionSource(BlockPos.ZERO);
        }

        @Override
        public int getListenerRadius() {
            return 1;
        }

        @Override
        public boolean handleGameEvent(ServerLevel level, Holder<GameEvent> event, GameEvent.Context context,
                                       Vec3 position) {
            return false;
        }
    }

    private final ServerLevel level;
    private final PoiManager poi;

    LithiumChecks(ServerLevel level) {
        this.level = level;
        this.poi = level.getPoiManager();
    }

    void run() {
        this.checkPoiStorage();
        this.checkLoadedPoi();
        this.checkGameEventStorage();
        this.checkChunkTracking();
        this.checkPerThreadRandValue();
        this.checkClassGroups();
        this.checkListenerSections();
        checkSynchronized(LithiumInterner.class, "getCanonical");
        checkSynchronized(WorldBorderPositionListenerMulti.class, "add");
        System.out.println("LITHIUM_CHECKS_PASSED");
    }

    private void checkPoiStorage() {
        Object storage = Reflection.get(POI_STORAGE, this.poi);
        check(storage instanceof SectionColumns<?>, "POI storage was not made concurrent: " + storage.getClass());
        // Vanilla also raced here: a second loader of a column could read it before its sections were stored.
        Threads.runTogether(8, LIMIT, index -> {
            for (int round = 0; round < 4; round++) {
                BlockPos center = new BlockPos(60_000 + round * 96 + index % 2 * 8, 64, 60_000);
                this.poi.getInRange(_ -> true, center, 48, PoiManager.Occupancy.ANY).count();
            }
        });
    }

    /** Threads that ask for the same columns while they load find all that is in them, or wait. */
    private void checkLoadedPoi() {
        PoiEvictionChecks.C2meUnload c2me = PoiEvictionChecks.C2meUnload.require(this.poi);
        Holder<PoiType> librarian = this.level.registryAccess().lookupOrThrow(Registries.POINT_OF_INTEREST_TYPE)
                .getOrThrow(PoiTypes.LIBRARIAN);
        List<BlockPos> centers = new ArrayList<>();
        for (int i = 0; i < 64; i++) {
            centers.add(new BlockPos(80_008 + i % 8 * 16, 0, 80_008 + i / 8 * 16));
        }
        List<Integer> heights = List.of(this.level.getMinY(), 0, this.level.getMaxY());
        for (BlockPos center : centers) {
            for (int y : heights) {
                this.poi.add(center.atY(y), librarian);
            }
        }

        for (int i = 0; i < 20; i++) {
            int round = i;
            for (BlockPos center : centers) {
                c2me.unload(ChunkPos.containing(center));
            }
            CyclicBarrier start = new CyclicBarrier(6);
            Threads.runTogether(6, LIMIT, _ -> {
                for (BlockPos center : centers) {
                    Threads.await(start);
                    long found = this.poi.getInSquare(type -> type.is(PoiTypes.LIBRARIAN), center, 7,
                            PoiManager.Occupancy.ANY).count();
                    check(found == heights.size(), "round " + round + ": only " + found + " of " + heights.size()
                            + " points of interest at " + center);
                }
            });
        }

        for (BlockPos center : centers) {
            for (int y : heights) {
                this.poi.remove(center.atY(y));
            }
        }
    }

    /** The per-world dispatcher map stays consistent while threads add, read and remove chunks. */
    private void checkGameEventStorage() {
        GameEventDispatcherStorage storage = this.gameEventDispatchers();
        Threads.runTogether(4, LIMIT, index -> {
            for (int i = 0; i < 500; i++) {
                long key = ChunkPos.pack(70_000 + index * 1_000 + i, 70_000);
                Int2ObjectMap<GameEventListenerRegistry> dispatchers = new Int2ObjectOpenHashMap<>();
                storage.addChunk(key, dispatchers);
                check(storage.get(key) == dispatchers, "game event storage lost a chunk");
                storage.removeChunk(key);
                check(storage.get(key) == null, "game event storage kept a removed chunk");
            }
        });
    }

    /** Every published full chunk reached Lithium's load callbacks, whichever C2ME path loaded it. */
    private void checkChunkTracking() {
        long[] loaded = ((ParallelChunkCache) this.level.getChunkSource()).loadedChunkPositions();
        LongSet tracked = this.gameEventDispatchers().loadedChunks();
        check(loaded.length > 0, "no loaded chunks to compare");
        long[] missing = LongStream.of(loaded).filter(chunk -> !tracked.contains(chunk)).toArray();
        check(missing.length == 0, () -> "Lithium never saw " + missing.length + " of " + loaded.length
                + " loaded chunks, e.g. " + ChunkPos.unpack(missing[0]));
    }

    private GameEventDispatcherStorage gameEventDispatchers() {
        return ((LithiumData) this.level).lithium$getData().gameEventDispatchers();
    }

    /** Random-tick positions draw from the calling thread's LCG, in vanilla and in Lithium's shortcut. */
    private void checkPerThreadRandValue() {
        int before = PerThreadRandValue.get(this.level);
        Threads.runTogether(1, Duration.ofSeconds(10), _ -> {
            for (int i = 0; i < 1_000; i++) {
                this.level.getBlockRandomPos(0, 0, 0, 15);
            }
        });
        check(PerThreadRandValue.get(this.level) == before, "another thread advanced this thread's randValue");
        this.level.getBlockRandomPos(0, 0, 0, 15);
        int afterVanilla = PerThreadRandValue.get(this.level);
        check(afterVanilla == before * 3 + RAND_VALUE_ADDEND,
                "vanilla getBlockRandomPos does not use per-thread state");
        Reflection.call(RANDOM_TICK_INDEX, this.level);
        check(PerThreadRandValue.get(this.level) == afterVanilla * 3 + RAND_VALUE_ADDEND,
                "Lithium's random tick does not use per-thread state");
    }

    /** Lithium's collision, cramming and projectile shortcuts see Vanadium's class groups, safely. */
    private void checkClassGroups() {
        check(!WorldHelper.CUSTOM_TYPE_FILTERABLE_LIST_DISABLED, "Lithium does not see entity class groups");
        EntityClassGroup group = CollisionEntityClassGroups.BOAT_SHULKER_LIKE_COLLISION;
        ClassInstanceMultiMap<Entity> entities = new ClassInstanceMultiMap<>(Entity.class);
        ClassGroupFilterableList<?> groups = (ClassGroupFilterableList<?>) entities;
        Entity shulker = this.create(EntityTypes.SHULKER);
        entities.add(this.create(EntityTypes.PIG));
        entities.add(shulker);
        Collection<?> view = groups.lithium$getAllOfGroupType(group);
        check(List.copyOf(view).equals(List.of(shulker)), "class group built wrong: " + view);
        entities.remove(shulker);
        check(view.isEmpty() && groups.lithium$getAllOfGroupType(group) == view, "class group missed a removal");

        // One writer churns the group while readers iterate it; copy-on-write iteration never fails.
        Threads.runTogether(4, LIMIT, index -> {
            if (index == 0) {
                for (int i = 0; i < 2_000; i++) {
                    entities.add(shulker);
                    entities.remove(shulker);
                }
                return;
            }

            for (int i = 0; i < 20_000; i++) {
                for (Object entity : view) {
                    check(entity == shulker, () -> "class group held " + entity);
                }
            }
        });
        check(view.isEmpty() && entities.size() == 1, "class group churn left " + view.size() + " shulkers");
    }

    private Entity create(EntityType<?> type) {
        return Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
    }

    /** Lithium's dispatch reads per-chunk listener maps without the chunk's monitor; they are concurrent. */
    private void checkListenerSections() {
        LevelChunk chunk = this.level.getChunkAt(BlockPos.ZERO);
        chunk.getListenerRegistry(chunk.getMinSectionY());
        Object sections = Reflection.get(LISTENER_SECTIONS, chunk);
        check(sections instanceof ConcurrentIntObjectMap<?>, "chunk listener sections are " + sections.getClass());

        // An allay may just have got it from the chunk and register next.
        GameEventListenerRegistry registry = chunk.getListenerRegistry(chunk.getMaxSectionY());
        GameEventListener listener = new IdleListener();
        registry.register(listener);
        registry.unregister(listener);
        check(chunk.getListenerRegistry(chunk.getMaxSectionY()) == registry,
                "a section gave up its registry with its last listener");
    }

    private static void checkSynchronized(Class<?> type, String name) {
        for (Method method : type.getDeclaredMethods()) {
            check(!method.getName().equals(name) || Modifier.isSynchronized(method.getModifiers()),
                    type.getSimpleName() + "." + name + " is not synchronized");
        }
    }
}
