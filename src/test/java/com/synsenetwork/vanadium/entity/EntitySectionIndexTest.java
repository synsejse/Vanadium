package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.longs.LongAVLTreeSet;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Threads.await;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class EntitySectionIndexTest {
    /** Section Ys of the columns that {@link #readersNeverSeeATornColumn} changes. */
    private static final int LOW = -3;
    private static final int HIGH = 4;

    /** A box in section coordinates, both ends included. */
    private record SectionBox(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        /**
         * A block box whose vanilla section box (two blocks wider and four lower than the box, see
         * {@link EntitySectionIndex}) is exactly this one: it spans the sections' centres.
         */
        private AABB blocks() {
            return new AABB(this.minX * 16 + 8, this.minY * 16 + 8, this.minZ * 16 + 8,
                    this.maxX * 16 + 8, this.maxY * 16 + 8, this.maxZ * 16 + 8);
        }

        private boolean contains(long key) {
            int x = SectionPos.x(key);
            int y = SectionPos.y(key);
            int z = SectionPos.z(key);
            return x >= this.minX && x <= this.maxX && y >= this.minY && y <= this.maxY
                    && z >= this.minZ && z <= this.maxZ;
        }
    }

    /** A section tagged with the Y and generation it was created for. */
    private static final class Tagged extends EntitySection<EntityAccess> {
        private final int y;
        private final int generation;

        private Tagged(int y, int generation) {
            super(EntityAccess.class, Visibility.TICKING);
            this.y = y;
            this.generation = generation;
        }
    }

    /** The type that queries by type ask for. */
    private interface Marked extends EntityAccess {
    }

    private final EntityAccess entity = entity(EntityAccess.class, new AABB(BlockPos.ZERO));
    private final EntitySectionIndex<EntityAccess> index = new EntitySectionIndex<>();

    /** Vanilla's {@code sectionIds}: the keys of all sections in {@link #index}. */
    private final LongAVLTreeSet sorted = new LongAVLTreeSet();
    private final Map<EntitySection<EntityAccess>, Long> keyOf = new IdentityHashMap<>();

    /** An entity with this box, which answers with false, 0 or null when it is asked for anything else. */
    private static EntityAccess entity(Class<? extends EntityAccess> type, AABB box) {
        return (EntityAccess) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type},
                (self, method, args) -> switch (method.getName()) {
                    case "getBoundingBox" -> box;
                    case "equals" -> self == args[0];
                    case "hashCode" -> System.identityHashCode(self);
                    case "toString" -> "entity " + box;
                    case "getId" -> 0;
                    default -> method.getReturnType() == boolean.class ? false : null;
                });
    }

    @Test
    void boxQueriesAndColumnsMatchVanillaOrder() {
        SplittableRandom random = new SplittableRandom(42);
        for (int i = 0; i < 600; i++) {
            this.add(SectionPos.asLong(random.nextInt(-6, 7), random.nextInt(-4, 20), random.nextInt(-6, 7)));
        }
        // Empty and inaccessible sections exist but are skipped by queries.
        long empty = SectionPos.asLong(0, 0, 0);
        this.index.remove(empty);
        this.index.getOrCreate(empty, _ -> newSection());
        this.sorted.add(empty);

        for (int i = 0; i < 400; i++) {
            int x = random.nextInt(-8, 8);
            int y = random.nextInt(-6, 22);
            int z = random.nextInt(-8, 8);
            SectionBox box = new SectionBox(x, y, z,
                    x + random.nextInt(0, 6), y + random.nextInt(0, 8), z + random.nextInt(0, 6));
            LongList expected = this.vanillaQuery(box);
            expected.rem(empty);
            assertEquals(expected, this.query(box), "box " + box);
        }
        this.assertLookupsMatch();
        this.assertChunksMatch();

        long[] keys = this.sorted.toLongArray();
        EntitySection<EntityAccess> old = this.index.get(keys[0]);
        for (int i = 0; i < keys.length; i += 3) {
            this.index.remove(keys[i]);
            this.sorted.remove(keys[i]);
        }
        this.index.remove(SectionPos.asLong(40, 0, 40)); // Absent column.
        this.index.remove(SectionPos.asLong(0, 100, 0)); // Absent Y in a present column.
        this.assertLookupsMatch();
        for (int i = 0; i < keys.length; i += 3) {
            assertNull(this.index.get(keys[i]));
        }
        this.assertChunksMatch();

        // Recreating a removed key builds a new section; the old one is gone from every view.
        EntitySection<EntityAccess> recreated = this.index.getOrCreate(keys[0], _ -> newSection());
        assertNotSame(old, recreated);
        assertSame(recreated, this.index.get(keys[0]));
        List<EntitySection<EntityAccess>> column = Arrays.asList(this.index.sectionsInChunk(
                ChunkPos.pack(SectionPos.x(keys[0]), SectionPos.z(keys[0]))));
        assertFalse(column.contains(old));
        assertTrue(column.contains(recreated));
    }

    /** Creates a section with an entity, if there is none with this key. */
    private void add(long key) {
        EntitySection<EntityAccess> section = this.index.getOrCreate(key, _ -> newSection());
        if (this.sorted.add(key)) {
            section.add(this.entity);
            this.keyOf.put(section, key);
        }
    }

    private static EntitySection<EntityAccess> newSection() {
        return new EntitySection<>(EntityAccess.class, Visibility.TICKING);
    }

    /** Vanilla's {@code forEachAccessibleNonEmptySection} key order, before the per-section checks. */
    private LongList vanillaQuery(SectionBox box) {
        LongList keys = new LongArrayList();
        for (int x = box.minX; x <= box.maxX; x++) {
            for (long key : this.sorted.subSet(SectionPos.asLong(x, 0, 0), SectionPos.asLong(x, -1, -1) + 1)) {
                if (box.contains(key)) {
                    keys.add(key);
                }
            }
        }
        return keys;
    }

    /** The keys of the sections that a query visits, in its order. */
    private LongList query(SectionBox box) {
        LongList keys = new LongArrayList();
        this.index.forEachAccessibleNonEmpty(box.blocks(), section -> {
            keys.add(this.keyOf.get(section).longValue());
            return Continuation.CONTINUE;
        });
        return keys;
    }

    /** Key lookups, per-chunk keys and per-chunk sections all agree with vanilla's sorted key set. */
    private void assertLookupsMatch() {
        for (int x = -6; x <= 6; x++) {
            for (int z = -6; z <= 6; z++) {
                long[] vanilla = this.vanillaColumn(x, z);
                assertArrayEquals(vanilla, this.index.sectionKeysInChunk(ChunkPos.pack(x, z)), "column " + x + "," + z);
                EntitySection<EntityAccess>[] sections = this.index.sectionsInChunk(ChunkPos.pack(x, z));
                assertEquals(vanilla.length, sections.length, "column " + x + "," + z + " sections");
                for (int i = 0; i < vanilla.length; i++) {
                    assertNotNull(this.index.get(vanilla[i]), "missing section " + vanilla[i]);
                    assertSame(this.index.get(vanilla[i]), sections[i], "column " + x + "," + z + " section " + i);
                }
            }
        }
        assertEquals(this.sorted.size(), this.index.size());
    }

    /** Vanilla's section keys in one chunk column. */
    private long[] vanillaColumn(int x, int z) {
        return this.sorted.subSet(SectionPos.asLong(x, 0, z), SectionPos.asLong(x, -1, z) + 1).toLongArray();
    }

    private void assertChunksMatch() {
        LongSet chunks = new LongOpenHashSet();
        for (long key : this.sorted) {
            chunks.add(ChunkPos.pack(SectionPos.x(key), SectionPos.z(key)));
        }
        assertEquals(chunks, this.index.chunksWithSections());
    }

    @Test
    void creationPublishesOnceAfterCreateReturns() throws Exception {
        long key = SectionPos.asLong(-3, -2, 5);
        CountDownLatch inCreate = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger creates = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(5);
        try {
            List<Future<EntitySection<EntityAccess>>> creators = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                creators.add(pool.submit(() -> this.index.getOrCreate(key, _ -> {
                    creates.incrementAndGet();
                    inCreate.countDown();
                    await(release, "create gate timed out");
                    return newSection();
                })));
            }
            await(inCreate);
            // While create runs, readers on other threads do not see the section yet.
            pool.submit(() -> {
                assertNull(this.index.get(key));
                assertEquals(0, this.index.sectionsInChunk(ChunkPos.pack(-3, 5)).length);
                assertEquals(0, this.index.size());
            }).get(10, TimeUnit.SECONDS);
            release.countDown();

            EntitySection<EntityAccess> created = creators.getFirst().get(10, TimeUnit.SECONDS);
            for (Future<EntitySection<EntityAccess>> creator : creators) {
                assertSame(created, creator.get(10, TimeUnit.SECONDS));
            }
            assertEquals(1, creates.get());
            assertSame(created, this.index.get(key));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void readersNeverSeeATornColumn() {
        // Columns on both sides of zero and far from it; each writer owns some columns and cycles them through
        // {} → {low} → {low, high} → {high} → {} with fresh sections every round.
        List<ChunkPos> columns = List.of(new ChunkPos(-2, -1), new ChunkPos(-1, 0), new ChunkPos(0, -1),
                new ChunkPos(0, 0), new ChunkPos(1, 1), new ChunkPos(-1, -1), new ChunkPos(15, 16),
                new ChunkPos(-16, -17), new ChunkPos(16, -16));
        int writers = 2;
        int readers = 3;
        AtomicInteger writing = new AtomicInteger(writers);
        AtomicInteger observations = new AtomicInteger();
        Threads.runTogether(writers + readers, Duration.ofSeconds(60), thread -> {
            if (thread < writers) {
                try {
                    for (int round = 0; round < 20_000; round++) {
                        this.cycle(columns, thread, writers, round);
                    }
                } finally {
                    writing.decrementAndGet();
                }
                return;
            }

            int reads = 0;
            while (writing.get() > 0 || reads == 0) {
                reads++;
                for (ChunkPos column : columns) {
                    this.checkReads(column.x(), column.z());
                }
            }
            observations.addAndGet(reads);
        });
        assertTrue(observations.get() >= readers);
        assertEquals(0, this.index.size());
        assertTrue(this.index.chunksWithSections().isEmpty());
    }

    /** One writer's round over the columns {@code first}, {@code first + step} and so on. */
    private void cycle(List<ChunkPos> columns, int first, int step, int round) {
        for (int y : new int[]{LOW, HIGH}) {
            for (int i = first; i < columns.size(); i += step) {
                this.create(keyIn(columns.get(i), y), y, round);
            }
        }
        for (int y : new int[]{LOW, HIGH}) {
            for (int i = first; i < columns.size(); i += step) {
                this.index.remove(keyIn(columns.get(i), y));
            }
        }
    }

    private static long keyIn(ChunkPos column, int y) {
        return SectionPos.asLong(column.x(), y, column.z());
    }

    private void create(long key, int y, int round) {
        EntitySection<EntityAccess> section = this.index.getOrCreate(key, _ -> {
            Tagged created = new Tagged(y, round);
            created.add(this.entity);
            return created;
        });
        assertTrue(section instanceof Tagged tagged && tagged.y == y && tagged.generation == round,
                "getOrCreate returned a stale section");
    }

    /** What each way to read a column shows of it while its writer works. */
    private void checkReads(int x, int z) {
        List<Tagged> seen = new ArrayList<>();
        this.index.forEachAccessibleNonEmpty(new SectionBox(x, LOW - 1, z, x, HIGH + 1, z).blocks(), section -> {
            seen.add((Tagged) section);
            return Continuation.CONTINUE;
        });
        checkColumn(seen, "query " + x + "," + z);

        seen.clear();
        for (EntitySection<EntityAccess> section : this.index.sectionsInChunk(ChunkPos.pack(x, z))) {
            seen.add((Tagged) section);
        }
        checkColumn(seen, "chunk " + x + "," + z);

        long[] keys = this.index.sectionKeysInChunk(ChunkPos.pack(x, z));
        for (long key : keys) {
            assertTrue(SectionPos.x(key) == x && SectionPos.z(key) == z, () -> "foreign key in " + x + "," + z);
        }
        List<Integer> ys = Arrays.stream(keys).mapToObj(SectionPos::y).toList();
        assertTrue(ys.size() < 2 || ys.equals(List.of(HIGH, LOW)), () -> "column " + x + "," + z + " keys " + ys);

        EntitySection<EntityAccess> single = this.index.get(SectionPos.asLong(x, LOW, z));
        assertTrue(single == null || ((Tagged) single).y == LOW,
                () -> "lookup of " + x + "," + LOW + "," + z + " returned Y " + ((Tagged) single).y);
    }

    /**
     * One column snapshot is a state some writer published: {}, {low}, {low, high} of one round, or {high}; in vanilla
     * order, non-negative {@link #HIGH} comes before negative {@link #LOW}.
     */
    private static void checkColumn(List<Tagged> seen, String where) {
        List<Integer> ys = seen.stream().map(section -> section.y).toList();
        assertTrue(ys.isEmpty() || ys.equals(List.of(LOW)) || ys.equals(List.of(HIGH))
                || ys.equals(List.of(HIGH, LOW)), () -> where + " saw Ys " + ys);
        assertTrue(seen.size() < 2 || seen.get(0).generation == seen.get(1).generation,
                () -> where + " mixed generations " + seen.stream().map(section -> section.generation).toList());
    }

    @Test
    void wideQueriesMatchVanillaOrderAsAreasEmptyAndRefill() {
        SplittableRandom random = new SplittableRandom(9);
        // Sparse keys over a wide area, plus dense strips of columns around X = ±16.
        for (int i = 0; i < 1_500; i++) {
            this.add(SectionPos.asLong(random.nextInt(-40, 41), random.nextInt(-4, 8), random.nextInt(-40, 41)));
        }
        for (int x : new int[]{-17, -16, -15, 15, 16, 17}) {
            for (int z = -40; z <= 40; z++) {
                this.add(SectionPos.asLong(x, 2, z));
            }
        }
        this.assertWideQueriesMatch(random);

        // Empty two 16×16-chunk areas entirely, then refill part of one.
        for (long key : this.sorted.toLongArray()) {
            int areaX = SectionPos.x(key) >> 4;
            int areaZ = SectionPos.z(key) >> 4;
            if (areaX == -1 && areaZ == -1 || areaX == 1 && areaZ == 0) {
                this.index.remove(key);
                this.sorted.remove(key);
            }
        }
        assertTrue(this.sorted.longStream()
                .noneMatch(key -> SectionPos.x(key) >> 4 == -1 && SectionPos.z(key) >> 4 == -1));
        this.assertWideQueriesMatch(random);
        for (int x = -16; x < 0; x += 3) {
            for (int z = -16; z < 0; z += 5) {
                this.add(SectionPos.asLong(x, -1, z));
            }
        }
        this.assertWideQueriesMatch(random);
    }

    private void assertWideQueriesMatch(SplittableRandom random) {
        for (int i = 0; i < 300; i++) {
            int x = random.nextInt(-44, 40);
            int y = random.nextInt(-6, 8);
            int z = random.nextInt(-44, 40);
            SectionBox box = new SectionBox(x, y, z,
                    x + random.nextInt(0, 40), y + random.nextInt(0, 6), z + random.nextInt(0, 40));
            assertEquals(this.vanillaQuery(box), this.query(box), "box " + box);
        }
        for (int x = -41; x <= 41; x++) {
            for (int z = -41; z <= 41; z++) {
                assertArrayEquals(this.vanillaColumn(x, z), this.index.sectionKeysInChunk(ChunkPos.pack(x, z)),
                        "column " + x + "," + z);
            }
        }
        assertEquals(this.sorted.size(), this.index.size());
        this.assertChunksMatch();
    }

    @Test
    void abortStopsTheQuery() {
        for (int x = 0; x < 4; x++) {
            this.add(SectionPos.asLong(x, 0, 0));
        }
        List<EntitySection<EntityAccess>> visited = new ArrayList<>();
        this.index.forEachAccessibleNonEmpty(new SectionBox(0, 0, 0, 3, 0, 0).blocks(), section -> {
            visited.add(section);
            return Continuation.abortIf(visited.size() == 2);
        });
        assertEquals(2, visited.size());
    }

    /**
     * {@code EntitySectionStorage.getEntities}, plain and typed: vanilla's per-section lambda over the same sections.
     */
    @Test
    void entityQueriesMatchVanillaSectionLambdas() {
        SplittableRandom random = new SplittableRandom(11);
        for (int i = 0; i < 400; i++) {
            double x = random.nextDouble(-70, 70);
            double y = random.nextDouble(-40, 120);
            double z = random.nextDouble(-70, 70);
            long key = SectionPos.asLong(BlockPos.containing(x, y, z));
            this.index.getOrCreate(key, _ -> newSection()).add(entity(
                    random.nextBoolean() ? Marked.class : EntityAccess.class,
                    new AABB(x, y, z, x + 0.6, y + 1.8, z + 0.6)));
            this.sorted.add(key);
        }
        // Inaccessible: skipped by both.
        long hidden = SectionPos.asLong(0, 0, 0);
        this.index.getOrCreate(hidden, _ -> new EntitySection<>(EntityAccess.class, Visibility.HIDDEN))
                .add(entity(Marked.class, new AABB(1, 1, 1, 2, 2, 2)));
        this.sorted.add(hidden);

        EntityTypeTest<EntityAccess, Marked> type = EntityTypeTest.forClass(Marked.class);
        for (int i = 0; i < 300; i++) {
            double x = random.nextDouble(-80, 80);
            double y = random.nextDouble(-50, 130);
            double z = random.nextDouble(-80, 80);
            AABB box = new AABB(x, y, z,
                    x + random.nextDouble(0, 24), y + random.nextDouble(0, 24), z + random.nextDouble(0, 24));
            List<EntitySection<EntityAccess>> sections = this.vanillaSections(box);
            List<EntityAccess> expected = new ArrayList<>();
            List<EntityAccess> expectedTyped = new ArrayList<>();
            for (EntitySection<EntityAccess> section : sections) {
                section.getEntities(box, AbortableIterationConsumer.forConsumer(expected::add));
                section.getEntities(type, box, AbortableIterationConsumer.forConsumer(expectedTyped::add));
            }
            List<EntityAccess> actual = new ArrayList<>();
            this.index.getEntities(box, null, AbortableIterationConsumer.forConsumer(actual::add));
            assertEquals(expected, actual, "box " + box);
            List<EntityAccess> actualTyped = new ArrayList<>();
            this.index.getEntities(box, type, AbortableIterationConsumer.forConsumer(actualTyped::add));
            assertEquals(expectedTyped, actualTyped, "typed box " + box);
            assertTrue(actualTyped.stream().allMatch(Marked.class::isInstance));
            List<EntitySection<EntityAccess>> visited = new ArrayList<>();
            this.index.forEachAccessibleNonEmpty(box, AbortableIterationConsumer.forConsumer(visited::add));
            assertEquals(sections, visited, "sections around " + box);

            // An abort from the entity consumer ends the whole query.
            if (expected.size() > 1) {
                int limit = random.nextInt(1, expected.size());
                List<EntityAccess> seen = new ArrayList<>();
                this.index.getEntities(box, null, entity -> {
                    seen.add(entity);
                    return Continuation.abortIf(seen.size() == limit);
                });
                assertEquals(expected.subList(0, limit), seen, "aborted box " + box);
            }
        }
    }

    /**
     * Vanilla's {@code forEachAccessibleNonEmptySection}: its section box around the query box, over its sorted keys.
     */
    private List<EntitySection<EntityAccess>> vanillaSections(AABB box) {
        SectionBox around = new SectionBox(
                SectionPos.posToSectionCoord(box.minX - 2), SectionPos.posToSectionCoord(box.minY - 4),
                SectionPos.posToSectionCoord(box.minZ - 2), SectionPos.posToSectionCoord(box.maxX + 2),
                SectionPos.posToSectionCoord(box.maxY), SectionPos.posToSectionCoord(box.maxZ + 2));
        List<EntitySection<EntityAccess>> sections = new ArrayList<>();
        for (long key : this.vanillaQuery(around)) {
            EntitySection<EntityAccess> section = this.index.get(key);
            assertNotNull(section, "section " + key + " is missing");
            if (!section.isEmpty() && section.getStatus().isAccessible()) {
                sections.add(section);
            }
        }
        return sections;
    }

    /**
     * {@code @e[distance=..100000]} asks for a box of 156 million chunk columns, of which a few hundred exist. Whoever
     * looks up each of them stops the server for seconds, and for the whole world for hours.
     */
    @Test
    void aBoxFarLargerThanWhatExistsVisitsThatInVanillaOrder() {
        SplittableRandom random = new SplittableRandom(5);
        int border = SectionPos.blockToSectionCoord(Level.MAX_LEVEL_SIZE);
        for (int spread : new int[]{4, 40, 4_000, border}) {
            for (int i = 0; i < 300; i++) {
                this.add(SectionPos.asLong(random.nextInt(-spread, spread), random.nextInt(-4, 20),
                        random.nextInt(-spread, spread)));
            }
        }
        List<SectionBox> boxes = List.of(
                new SectionBox(-border, -4, -border, border, 20, border),
                new SectionBox(-border, 0, -20, border, 6, 20),
                new SectionBox(-3_000, -4, 1, 0, 20, border),
                new SectionBox(-50, 3, -border, 60, 9, -1),
                new SectionBox(-16, -4, -16, 15, 20, 15),
                new SectionBox(-17, -4, -16, 15, 20, 15));
        assertTimeoutPreemptively(Duration.ofSeconds(20), () -> {
            for (SectionBox box : boxes) {
                LongList expected = new LongArrayList(this.sorted.longStream().filter(box::contains).toArray());
                assertEquals(expected, this.query(box), "box " + box);
                assertTrue(expected.size() > 1);

                LongList firstHalf = new LongArrayList();
                this.index.forEachAccessibleNonEmpty(box.blocks(), section -> {
                    firstHalf.add(this.keyOf.get(section).longValue());
                    return Continuation.abortIf(firstHalf.size() == expected.size() / 2);
                });
                assertEquals(expected.subList(0, expected.size() / 2), firstHalf, "aborted box " + box);
            }
        });
    }
}
