package com.synsenetwork.vanadium.collections;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LightChunk;
import net.minecraft.world.level.chunk.LightChunkGetter;
import net.minecraft.world.level.lighting.BlockLightSectionStorage;
import net.minecraft.world.level.lighting.DataLayerStorageMap;
import net.minecraft.world.level.lighting.LayerLightSectionStorage;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.level.lighting.SkyLightSectionStorage;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * Drives vanilla's block and sky light storages (unit tests apply no mixins) twice through one random script of the
 * light engine's storage calls: once as shipped, once with the section maps {@code DataLayerStorageMapMixin} installs.
 * After every batch both must publish the same visible sections, light values and (sky) top sections, and every earlier
 * snapshot must still read as it did when it was published.
 */
final class LightSnapshotParityTest {
    private static final int BATCHES = 300;

    /** The script's area, one section wider on every side. */
    private static final long[] SECTIONS =
            SectionPos.betweenClosedStream(-4, -5, -4, 3, 4, 3).mapToLong(SectionPos::asLong).toArray();

    private static final LightChunkGetter CHUNKS = new LightChunkGetter() {
        @Override
        public @Nullable LightChunk getChunkForLighting(int x, int z) {
            return null;
        }

        @Override
        public BlockGetter getLevel() {
            return fail("storages never read the level");
        }
    };

    private static final Class<?> LAYER = LayerLightSectionStorage.class;
    private static final Field MAP = Reflection.field(DataLayerStorageMap.class, "map");
    private static final Field UPDATING = Reflection.field(LAYER, "updatingSectionData");
    private static final Field VISIBLE = Reflection.field(LAYER, "visibleSectionData");

    private static final Method UPDATE_STATUS =
            Reflection.method(LAYER, "updateSectionStatus", long.class, boolean.class);

    private static final Method SET_LIGHT_ENABLED =
            Reflection.method(LAYER, "setLightEnabled", long.class, boolean.class);

    private static final Method RETAIN_DATA = Reflection.method(LAYER, "retainData", long.class, boolean.class);

    private static final Method QUEUE_SECTION_DATA =
            Reflection.method(LAYER, "queueSectionData", long.class, DataLayer.class);

    private static final Method STORING = Reflection.method(LAYER, "storingLightForSection", long.class);
    private static final Method SET_STORED_LEVEL = Reflection.method(LAYER, "setStoredLevel", long.class, int.class);

    private static final Method MARK_NEW_INCONSISTENCIES =
            Reflection.method(LAYER, "markNewInconsistencies", LightEngine.class);

    private static final Method SWAP_SECTION_MAP = Reflection.method(LAYER, "swapSectionMap");
    private static final Method DATA_LAYER_DATA = Reflection.method(LAYER, "getDataLayerData", long.class);
    private static final Method LIGHT_VALUE = Reflection.method(LAYER, "getLightValue", long.class);

    private static final Method TOP_SECTION =
            Reflection.method(SkyLightSectionStorage.class, "getTopSectionY", long.class);

    private static final Method GET_LAYER = Reflection.method(DataLayerStorageMap.class, "getLayer", long.class);

    /** What both storages made visible after one batch, and the fingerprint it had then. */
    private record Snapshot(Object vanilla, Object shared, Map<Long, Integer> published) {
    }

    @Test
    @Timeout(60)
    void blockLightMatchesVanilla() {
        parity(BlockLightSectionStorage.class, 11);
    }

    @Test
    @Timeout(60)
    void skyLightMatchesVanilla() {
        parity(SkyLightSectionStorage.class, 12);
    }

    private static void parity(Class<? extends LayerLightSectionStorage<?>> type, long seed) {
        Object vanilla = Reflection.create(Reflection.constructor(type, LightChunkGetter.class), CHUNKS);
        Object shared = Reflection.create(Reflection.constructor(type, LightChunkGetter.class), CHUNKS);
        for (Field sectionData : List.of(UPDATING, VISIBLE)) {
            Object sections = Reflection.get(sectionData, shared);
            Long2ObjectOpenHashMap<DataLayer> map = Reflection.get(MAP, sections);
            CopyOnWriteLongObjectOpenHashMap<DataLayer> replacement = new CopyOnWriteLongObjectOpenHashMap<>();
            replacement.putAll(map);
            Reflection.set(MAP, sections, replacement);
        }

        SplittableRandom random = new SplittableRandom(seed);
        List<Snapshot> snapshots = new ArrayList<>();
        for (int batch = 0; batch < BATCHES; batch++) {
            int calls = random.nextInt(1, 40);
            for (int i = 0; i < calls; i++) {
                callStorages(random, vanilla, shared);
            }
            both(vanilla, shared, MARK_NEW_INCONSISTENCIES, (Object) null);
            both(vanilla, shared, SWAP_SECTION_MAP);

            Object visible = Reflection.get(VISIBLE, shared);
            assertInstanceOf(CopyOnWriteLongObjectOpenHashMap.class, Reflection.<Object>get(MAP, visible),
                    "copy() built the snapshot from map.clone()");
            assertEquals(fingerprint(Reflection.get(VISIBLE, vanilla)), fingerprint(visible),
                    "visible sections after batch " + batch);
            assertSameLight(random, vanilla, shared);
            if (type == SkyLightSectionStorage.class) {
                for (long section : SECTIONS) {
                    both(vanilla, shared, TOP_SECTION, SectionPos.getZeroNode(section));
                }
            }
            if (batch % 10 == 0) {
                snapshots.add(new Snapshot(Reflection.get(VISIBLE, vanilla), visible, fingerprint(visible)));
            }
        }

        assertTrue(snapshots.size() > 10);
        for (Snapshot snapshot : snapshots) {
            assertEquals(snapshot.published(), fingerprint(snapshot.vanilla()),
                    "vanilla snapshot changed after publication");
            assertEquals(snapshot.published(), fingerprint(snapshot.shared()),
                    "shared snapshot changed after publication");
        }
    }

    /** One random call of the light engine's on both storages. */
    private static void callStorages(SplittableRandom random, Object vanilla, Object shared) {
        long section = SectionPos.asLong(random.nextInt(-3, 3), random.nextInt(-4, 4), random.nextInt(-3, 3));
        long column = SectionPos.getZeroNode(section);

        switch (random.nextInt(20)) {
            case 0, 1, 2, 3, 4, 5 -> both(vanilla, shared, UPDATE_STATUS, section, random.nextInt(3) == 0);
            case 6, 7 -> both(vanilla, shared, SET_LIGHT_ENABLED, column, random.nextBoolean());
            case 8 -> both(vanilla, shared, RETAIN_DATA, column, random.nextBoolean());
            case 9 -> {
                DataLayer layer = null;
                if (random.nextInt(3) != 0) {
                    byte[] bytes = new byte[DataLayer.SIZE];
                    random.nextBytes(bytes);
                    layer = new DataLayer(bytes);
                }
                // Each storage takes ownership of (and may later write) its own layer.
                Reflection.call(QUEUE_SECTION_DATA, vanilla, section, layer);
                Reflection.call(QUEUE_SECTION_DATA, shared, section, layer == null ? null : layer.copy());
            }
            default -> {
                boolean storing = Reflection.<Boolean>call(STORING, vanilla, section);
                assertEquals(storing, Reflection.<Boolean>call(STORING, shared, section),
                        "storing " + SectionPos.of(section));
                if (storing) {
                    both(vanilla, shared, SET_STORED_LEVEL, randomBlock(random, section), random.nextInt(16));
                }
            }
        }
    }

    private static void both(Object vanilla, Object shared, Method method, @Nullable Object... arguments) {
        Object expected = Reflection.call(method, vanilla, arguments);
        Object actual = Reflection.call(method, shared, arguments);
        assertEquals(expected, actual, method.getName());
    }

    private static long randomBlock(SplittableRandom random, long section) {
        return BlockPos.asLong(SectionPos.sectionToBlockCoord(SectionPos.x(section), random.nextInt(16)),
                SectionPos.sectionToBlockCoord(SectionPos.y(section), random.nextInt(16)),
                SectionPos.sectionToBlockCoord(SectionPos.z(section), random.nextInt(16)));
    }

    /** Content hash of every section a snapshot holds in the script's area; absent sections are left out. */
    private static Map<Long, Integer> fingerprint(Object sections) {
        Map<Long, Integer> result = new HashMap<>();
        for (long section : SECTIONS) {
            DataLayer layer = Reflection.call(GET_LAYER, sections, section);
            if (layer != null) {
                result.put(section, Arrays.hashCode(layer.copy().getData()));
            }
        }
        return result;
    }

    private static void assertSameLight(SplittableRandom random, Object vanilla, Object shared) {
        for (long section : SECTIONS) {
            assertArrayEquals(data(Reflection.call(DATA_LAYER_DATA, vanilla, section)),
                    data(Reflection.call(DATA_LAYER_DATA, shared, section)));
            for (int i = 0; i < 2; i++) {
                long block = randomBlock(random, section);
                int expected = Reflection.<Integer>call(LIGHT_VALUE, vanilla, block);
                int actual = Reflection.<Integer>call(LIGHT_VALUE, shared, block);
                assertEquals(expected, actual, () -> "light at " + BlockPos.of(block));
            }
        }
    }

    private static byte @Nullable [] data(@Nullable DataLayer layer) {
        return layer == null ? null : layer.copy().getData();
    }
}
