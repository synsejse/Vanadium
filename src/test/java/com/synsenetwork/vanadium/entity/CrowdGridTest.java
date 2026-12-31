package com.synsenetwork.vanadium.entity;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class CrowdGridTest {
    /** Blocks x -16..-1, y 48..63, z 32..47: negative on X. */
    private static final long KEY = SectionPos.asLong(-1, 3, 2);

    /** An entity whose box writes follow {@code EntityMixin.vanadium$moveInCells}. */
    private static class Fake implements EntityAccess, CrowdAccess {
        private AABB box;
        private volatile CrowdGrid.@Nullable Member<?> crowd;

        private Fake(AABB box) {
            this.box = box;
        }

        void move(AABB next) {
            CrowdGrid.Member<?> member = this.crowd;
            if (member == null || !member.beginMove(next)) {
                this.box = next;
                return;
            }

            try {
                this.box = next;
            } finally {
                member.endMove();
            }
        }

        @Override
        public CrowdGrid.@Nullable Member<?> vanadium$crowd() {
            return this.crowd;
        }

        @Override
        public void vanadium$setCrowd(CrowdGrid.@Nullable Member<?> member) {
            this.crowd = member;
        }

        @Override
        public AABB getBoundingBox() {
            return this.box;
        }

        @Override
        public int getId() {
            return 0;
        }

        @Override
        public UUID getUUID() {
            return new UUID(0, 0);
        }

        @Override
        public BlockPos blockPosition() {
            return BlockPos.containing(this.box.getCenter());
        }

        @Override
        public void setLevelCallback(EntityInLevelCallback callback) {
        }

        @Override
        public Stream<? extends EntityAccess> getSelfAndPassengers() {
            return Stream.of(this);
        }

        @Override
        public Stream<? extends EntityAccess> getPassengersAndSelf() {
            return Stream.of(this);
        }

        @Override
        public void setRemoved(Entity.RemovalReason reason) {
        }

        @Override
        public boolean isRemoved() {
            return false;
        }

        @Override
        public boolean shouldBeSaved() {
            return false;
        }

        @Override
        public boolean isAlwaysTicking() {
            return false;
        }
    }

    /** One of another type. */
    private static final class Other extends Fake {
        private Other(AABB box) {
            super(box);
        }
    }

    /** One that leaves its section and comes back. */
    private static final class Churner extends Fake {
        /** Bumped after every removal and before every add, by the entity's writer: odd while it is certainly gone. */
        private final AtomicInteger changes = new AtomicInteger();

        private Churner(AABB box) {
            super(box);
        }

        private void leaveOrReturn(Section section) {
            if (this.isRemoved()) {
                this.changes.incrementAndGet();
                section.add(this);
            } else {
                section.remove(this);
                this.changes.incrementAndGet();
            }
        }

        @Override
        public boolean isRemoved() {
            return this.changes.get() % 2 == 1;
        }
    }

    /** A section list plus its grid, updated as {@code EntitySectionMixin} does (copy-on-write list, as Vanadium's). */
    private static final class Section {
        private final CopyOnWriteArrayList<EntityAccess> list = new CopyOnWriteArrayList<>();
        private final CrowdGrid<EntityAccess> grid;

        /** Writes without their owner's lock. */
        private volatile long unprotected;

        private Section(long key) {
            this.grid = new CrowdGrid<>(key, () -> this.unprotected);
        }

        private void add(EntityAccess entity) {
            synchronized (this.grid) {
                this.list.add(entity);
                this.grid.addLocked(entity);
            }
        }

        private void addAll(List<? extends EntityAccess> entities) {
            for (EntityAccess entity : entities) {
                this.add(entity);
            }
        }

        private void remove(EntityAccess entity) {
            synchronized (this.grid) {
                this.list.remove(entity);
                this.grid.removeLocked(entity);
            }
        }

        /** What vanilla's scan of the list finds. */
        private List<EntityAccess> scan(AABB box) {
            return this.list.stream().filter(entity -> entity.getBoundingBox().intersects(box)).toList();
        }

        /** What the grid finds, or null when it can't answer. */
        private @Nullable List<EntityAccess> queryGrid(AABB box) {
            List<EntityAccess> found = new ArrayList<>();
            Continuation result = this.grid.query(box, AbortableIterationConsumer.forConsumer(found::add));
            return result == null ? null : found;
        }

        /** As {@link #queryGrid}, for the {@link Other}s only. */
        private @Nullable List<EntityAccess> queryGridForOthers(AABB box) {
            List<EntityAccess> found = new ArrayList<>();
            EntityTypeTest<EntityAccess, Other> type = EntityTypeTest.forClass(Other.class);
            Continuation result = this.grid.query(type, box, AbortableIterationConsumer.forConsumer(found::add));
            return result == null ? null : found;
        }

        /**
         * What the mixin does: adds what the grid finds or, when the read overlapped a write, vanilla's scan. Returns
         * whether the grid answered.
         */
        private boolean query(AABB box, List<EntityAccess> found) {
            if (this.grid.query(box, AbortableIterationConsumer.forConsumer(found::add)) != null) {
                return true;
            }

            found.addAll(this.scan(box));
            return false;
        }
    }

    /** A storage of one section, which is indexed as {@code EntitySectionMixin} does it. */
    private static final class Storage {
        private final CrowdGrids<EntityAccess> crowds = new CrowdGrids<>();

        private final EntitySection<EntityAccess> section =
                new EntitySection<>(EntityAccess.class, Visibility.TICKING);

        private final CrowdSlot<EntityAccess> slot = new CrowdSlot<>(this.section, KEY, this.crowds);

        /** Writes without their owner's lock. */
        private long unprotected;

        private void add(Fake entity) {
            CrowdGrid<EntityAccess> grid = this.slot.grid();
            if (grid == null) {
                this.section.add(entity);
                this.slot.offer();
                return;
            }

            synchronized (grid) {
                this.section.add(entity);
                grid.addLocked(entity);
            }
        }

        private void remove(Fake entity) {
            CrowdGrid<EntityAccess> grid = this.slot.grid();
            if (grid == null) {
                this.section.remove(entity);
                return;
            }

            synchronized (grid) {
                this.section.remove(entity);
                grid.removeLocked(entity);
                this.slot.removedLocked(grid);
            }
        }

        private void refresh() {
            this.crowds.refresh(() -> this.unprotected, key -> key == KEY ? this.section : null);
        }
    }

    /** Two sections whose entities writers move, take out and put back while readers query. */
    private static final class Traffic {
        private static final int WRITERS = 3;
        private static final int READERS = 3;
        private static final int ROUNDS = 40;

        /** Queries of each reader after a round, while nobody writes. */
        private static final int QUIET_QUERIES = 20;

        private static final AABB QUERY = new AABB(-6, 50, 36, -2, 52, 40);
        private static final AABB ONE_CELL = new AABB(-5.9, 50.2, 36.2, -4.1, 51.8, 37.8);
        private static final AABB TWO_CELLS = new AABB(-5.9, 50.2, 36.2, -2.1, 51.8, 37.8);

        /** A churner that was gone before a query, and its {@link Churner#changes} then, an odd number. */
        private record Gone(Churner churner, int changes) {
        }

        private final Section a = new Section(KEY);

        /** East of {@link #a}: blocks x 0..15. */
        private final Section b = new Section(SectionPos.asLong(0, 3, 2));

        /** These stand in the {@link #QUERY} box. */
        private final List<Fake> anchors = new ArrayList<>();

        /** These slide across cell boundaries, always intersecting the box. */
        private final List<Fake> jitterers = new ArrayList<>();

        /**
         * These hop between the first and the last cells the query visits, staying in the box: a reader that did not
         * validate could read the first cell before a hop and the last one after it.
         */
        private final List<Fake> jumpers = new ArrayList<>();

        /** All of the above. */
        private final List<Fake> staying = new ArrayList<>();

        /** These leave {@link #a} and come back; half of them always to a place in the box. */
        private final List<Churner> churners = new ArrayList<>();

        /** Those that wander through the box and between {@link #a} and {@link #b}, then the {@link #churners}. */
        private final List<Fake> wandering = new ArrayList<>();

        /** Those of the crossing ones that are in {@link #a}. */
        private final Set<Fake> crossersInA = ConcurrentHashMap.newKeySet();

        private final CyclicBarrier barrier = new CyclicBarrier(WRITERS + READERS);
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        /** Queries that a grid answered. */
        private final AtomicInteger viaGrid = new AtomicInteger();

        private Traffic(SplittableRandom random) {
            for (int i = 0; i < 10; i++) {
                this.anchors.add(new Fake(new AABB(-5.8 + i * 0.3, 50.5, 37, -5.5 + i * 0.3, 51.5, 37.6)));
            }
            for (int i = 0; i < 16; i++) {
                double z = 36.2 + i * 0.22;
                this.jitterers.add(new Fake(new AABB(-6.6, 50, z, -5.9, 51.9, z + 0.6)));
            }
            for (int i = 0; i < 12; i++) {
                this.jumpers.add(new Fake(far(i)));
            }
            this.staying.addAll(this.anchors);
            this.staying.addAll(this.jitterers);
            this.staying.addAll(this.jumpers);

            for (int i = 0; i < 24; i++) {
                this.wandering.add(new Fake(randomBox(random)));
            }
            this.crossersInA.addAll(this.wandering);
            for (int i = 0; i < 10; i++) {
                this.churners.add(new Churner(near(i)));
                this.churners.add(new Churner(randomBox(random)));
            }
            this.wandering.addAll(this.churners);

            this.a.addAll(this.staying);
            this.a.addAll(this.wandering);
        }

        /** Where a jumper is in the first cells that the query visits. */
        private static AABB near(int jumper) {
            return new AABB(-5.9, 50.2, 36.1 + jumper * 0.1, -5.5, 51, 36.4 + jumper * 0.1);
        }

        /** Where it is in the last ones. */
        private static AABB far(int jumper) {
            return new AABB(-2.5, 51.1, 39.6 - jumper * 0.1, -2.1, 51.9, 39.9 - jumper * 0.1);
        }

        private void run() {
            List<Thread> threads = new ArrayList<>();
            for (int i = 0; i < WRITERS + READERS; i++) {
                int index = i;
                threads.add(new TickThread("crowd-grid-test") {
                    @Override
                    public void run() {
                        Traffic.this.participate(index);
                    }
                });
            }
            for (Thread thread : threads) {
                thread.start();
            }
            for (Thread thread : threads) {
                Threads.join(thread, Duration.ofSeconds(120));
            }
            if (this.failure.get() != null) {
                throw new AssertionError("concurrent query failed", this.failure.get());
            }
        }

        /** The first threads write, the others read. When one fails, nobody waits for it any more. */
        private void participate(int thread) {
            try {
                if (thread < WRITERS) {
                    this.write(thread);
                } else {
                    this.read();
                }
            } catch (Throwable t) {
                this.failure.compareAndSet(null, t);
                this.barrier.reset();
            }
        }

        /** Each entity has one writer. */
        private void write(int writer) throws Exception {
            SplittableRandom random = new SplittableRandom(writer);
            List<Fake> own = new ArrayList<>();
            for (int i = writer; i < this.wandering.size(); i += WRITERS) {
                own.add(this.wandering.get(i));
            }

            for (int round = 0; round < ROUNDS; round++) {
                this.barrier.await(30, TimeUnit.SECONDS);
                for (int step = 0; step < 400; step++) {
                    for (int i = writer; i < this.jitterers.size(); i += WRITERS) {
                        slide(this.jitterers.get(i), random.nextDouble(-0.5, 0.5));
                    }
                    for (int i = writer; i < this.jumpers.size(); i += WRITERS) {
                        Fake jumper = this.jumpers.get(i);
                        jumper.move(jumper.getBoundingBox().minX < -4 ? far(i) : near(i));
                    }
                    Fake entity = own.get(random.nextInt(own.size()));
                    if (entity instanceof Churner churner) {
                        churner.leaveOrReturn(this.a);
                    } else {
                        this.cross(entity, random);
                    }
                }
                this.barrier.await(30, TimeUnit.SECONDS); // Quiet phase: readers only.
                this.barrier.await(30, TimeUnit.SECONDS);
            }
        }

        /** Crosses the cells at x = -6, -4 and -2. */
        private static void slide(Fake entity, double distance) {
            AABB box = entity.getBoundingBox();
            double x = Math.clamp(box.minX + distance, -6.6, -2.1);
            entity.move(new AABB(x, box.minY, box.minZ, x + 0.7, box.maxY, box.maxZ));
        }

        /** Leaves the section as the move callback does (old section first), then writes the box. */
        private void cross(Fake entity, SplittableRandom random) {
            boolean leaves = this.crossersInA.remove(entity);
            if (leaves) {
                this.a.remove(entity);
                this.b.add(entity);
            } else {
                this.b.remove(entity);
                this.a.add(entity);
                this.crossersInA.add(entity);
            }
            entity.move(entity.getBoundingBox().move(leaves ? 16 : -16, 0, 0));
            entity.move(randomBox(random).move(leaves ? 16 : 0, 0, 0));
        }

        private void read() throws Exception {
            List<Fake> inOneCell = this.anchors.stream().filter(entity -> entity.getBoundingBox().intersects(ONE_CELL))
                    .toList();
            for (int round = 0; round < ROUNDS; round++) {
                this.barrier.await(30, TimeUnit.SECONDS);
                for (int step = 0; step < 2000; step++) {
                    this.checkBox(this.a, QUERY, this.staying);
                    if (step % 4 == 0) {
                        assertTrue(this.checkBox(this.a, ONE_CELL, inOneCell), "wait-free single-cell query fell back");
                        this.checkBox(this.a, TWO_CELLS, this.anchors);
                    }
                    this.checkBox(this.b, QUERY, List.of());
                }
                this.barrier.await(30, TimeUnit.SECONDS);
                for (int i = 0; i < QUIET_QUERIES; i++) {
                    this.checkBox(this.a, QUERY, this.staying);
                }
                this.barrier.await(30, TimeUnit.SECONDS);
            }
        }

        /** Returns whether the section's grid answered. */
        private boolean checkBox(Section section, AABB box, List<Fake> required) {
            // Removed before the query started, and not touched until it ended: must not come back.
            List<Gone> gone = new ArrayList<>();
            for (Churner churner : this.churners) {
                int changes = churner.changes.get();
                if (changes % 2 == 1) {
                    gone.add(new Gone(churner, changes));
                }
            }

            List<EntityAccess> found = new ArrayList<>();
            boolean usedGrid = section.query(box, found);
            if (usedGrid) {
                this.viaGrid.incrementAndGet();
            }
            Set<EntityAccess> seen = Collections.newSetFromMap(new IdentityHashMap<>());
            for (EntityAccess entity : found) {
                assertTrue(seen.add(entity), () -> "returned twice: " + entity.getBoundingBox());
            }
            for (Fake entity : required) {
                assertTrue(seen.contains(entity), () -> "missed " + entity.getBoundingBox());
            }
            for (Gone before : gone) {
                assertTrue(!seen.contains(before.churner) || before.churner.changes.get() != before.changes,
                        "returned an entity removed before the query");
            }
            return usedGrid;
        }
    }

    private static AABB randomBox(SplittableRandom random) {
        return randomBox(random, 4);
    }

    /** A box that stands in the {@link #KEY} section or up to {@code spread} blocks outside it. */
    private static AABB randomBox(SplittableRandom random, double spread) {
        double x = random.nextDouble(-16 - spread, spread);
        double y = random.nextDouble(48 - spread, 64 + spread);
        double z = random.nextDouble(32 - spread, 48 + spread);
        double width = random.nextDouble(0, 1.6);
        double height = random.nextDouble(0, 2.8);
        return new AABB(x - width / 2, y, z - width / 2, x + width / 2, y + height, z + width / 2);
    }

    @Test
    void queriesMatchTheFullScanInListOrder() {
        SplittableRandom random = new SplittableRandom(11);
        Section section = new Section(KEY);
        List<Fake> entities = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            entities.add(new Fake(randomBox(random)));
        }
        section.addAll(entities);
        for (int step = 0; step < 3000; step++) {
            Fake entity = entities.get(random.nextInt(entities.size()));
            if (random.nextInt(10) == 0) {
                section.remove(entity);
                section.add(entity); // Back at the end of the list, as a section change and return would put it.
            } else if (random.nextInt(4) == 0) {
                entity.move(randomBox(random));
            } else {
                entity.move(entity.box.move(random.nextDouble(-0.6, 0.6), random.nextDouble(-0.3, 0.3),
                        random.nextDouble(-0.6, 0.6)));
            }

            AABB query = switch (step % 4) {
                case 0 -> randomBox(random, 6);
                case 1 -> entity.box; // A push: the mover's own box.
                case 2 -> randomBox(random).inflate(random.nextDouble(0, 3));
                default -> new AABB(-40, 0, 0, 40, 100, 80); // Covers everything: falls back.
            };
            List<EntityAccess> viaGrid = section.queryGrid(query);
            if (step % 4 != 3) {
                assertNotNull(viaGrid, "single-threaded query fell back");
            }
            if (viaGrid != null) {
                assertEquals(section.scan(query), viaGrid, "query " + query + " at step " + step);
            }
        }
    }

    @Test
    void cellsFollowBoxesOutsideTheSection() {
        Section section = new Section(KEY);
        // Positions inside the section, boxes reaching up to two blocks past each face.
        Fake west = new Fake(new AABB(-17.9, 50, 40, -15.5, 51, 41));
        Fake east = new Fake(new AABB(-1.5, 50, 40, 1.9, 51, 41));
        Fake top = new Fake(new AABB(-8, 62, 40, -7, 65.5, 41));
        Fake bottom = new Fake(new AABB(-8, 46, 33, -7, 48.5, 34));
        section.addAll(List.of(west, east, top, bottom));
        assertEquals(List.of(west), section.queryGrid(new AABB(-18, 50, 40, -17, 51, 41)));
        assertEquals(List.of(east), section.queryGrid(new AABB(1, 50.5, 40.5, 3, 50.6, 40.6)));
        assertEquals(List.of(top), section.queryGrid(new AABB(-8, 65, 40, -7.5, 70, 41)));
        assertEquals(List.of(bottom), section.queryGrid(new AABB(-8, 40, 33, -7.5, 47, 33.5)));
        assertEquals(List.of(), section.queryGrid(new AABB(-18, 50, 42, -17, 51, 43)));
        assertEquals(List.of(), section.queryGrid(new AABB(Double.NaN, 50, 40, Double.NaN, 51, 41)));
    }

    @Test
    void typedQueriesAndAbortMatchVanilla() {
        SplittableRandom random = new SplittableRandom(5);
        Section section = new Section(KEY);
        List<Fake> entities = new ArrayList<>();
        for (int i = 0; i < 80; i++) {
            entities.add(i % 3 == 0 ? new Other(randomBox(random)) : new Fake(randomBox(random)));
        }
        section.addAll(entities);
        for (int i = 0; i < 500; i++) {
            AABB query = randomBox(random).inflate(random.nextDouble(0, 4));
            List<EntityAccess> others = section.queryGridForOthers(query);
            if (others != null) {
                assertEquals(entities.stream().filter(entity -> entity instanceof Other && entity.box.intersects(query))
                        .toList(), others);
            }

            List<EntityAccess> all = section.scan(query);
            if (all.size() < 2) {
                continue;
            }

            List<EntityAccess> prefix = new ArrayList<>();
            Continuation aborted = section.grid.query(query, entity -> {
                prefix.add(entity);
                return Continuation.abortIf(prefix.size() == 2);
            });
            if (aborted != null) {
                assertEquals(Continuation.ABORT, aborted);
                assertEquals(all.subList(0, 2), prefix);
            }
        }
    }

    @Test
    void nestedQueriesKeepTheirOwnCandidates() {
        Section section = new Section(KEY);
        for (int row = 0; row < 5; row++) {
            for (int column = 0; column < 8; column++) {
                section.add(new Fake(new AABB(-15.5 + column * 1.9, 50, 33 + row * 2.5,
                        -15 + column * 1.9, 52, 34.2 + row * 2.5)));
            }
        }
        AABB wide = new AABB(-16, 50, 32, -6, 52, 40);
        List<EntityAccess> outer = new ArrayList<>();
        section.grid.query(wide, entity -> {
            outer.add(entity);
            assertEquals(section.scan(entity.getBoundingBox()), section.queryGrid(entity.getBoundingBox()));
            return Continuation.CONTINUE;
        });
        assertEquals(section.scan(wide), outer);
    }

    @Test
    void openMovesRemainConsistentAndUnprotectedWritesFallBack() {
        Section section = new Section(KEY);
        Fake entity = new Fake(new AABB(-15.5, 50, 33, -15, 51, 33.5));
        section.add(entity);
        AABB before = new AABB(-16, 49, 32, -14, 52, 34);
        AABB after = new AABB(-4, 49, 44, -2, 52, 46);
        AABB afterOneCell = new AABB(-3.8, 50, 44.2, -2.2, 51.5, 45.8);
        assertEquals(List.of(entity), section.queryGrid(before));
        assertEquals(List.of(), section.queryGrid(after));

        CrowdGrid.Member<?> member = entity.vanadium$crowd();
        AABB target = new AABB(-3.5, 50, 45, -3, 51, 45.5);
        // beginMove only adds the target cells without opening seq: queries see exact live boxes throughout.
        assertTrue(member.beginMove(target));
        assertEquals(List.of(entity), section.queryGrid(before));
        assertEquals(List.of(), section.queryGrid(after));
        entity.box = target;
        assertEquals(List.of(entity), section.queryGrid(after));
        assertEquals(List.of(), section.queryGrid(before));
        member.endMove();
        assertEquals(List.of(entity), section.queryGrid(after));
        assertEquals(List.of(), section.queryGrid(before));

        section.unprotected = 1;
        assertNull(section.queryGrid(afterOneCell), "single-cell query validated past unprotected write");
        assertNull(section.queryGrid(after), "multi-cell query validated past unprotected write");
    }

    @Test
    void oneTwoAndLargeMultiCellQueriesMatchFullScanInListOrder() {
        SplittableRandom random = new SplittableRandom(31);
        Section section = new Section(KEY);
        for (int i = 0; i < 90; i++) {
            AABB box = randomBox(random, 1);
            section.add(i % 3 == 0 ? new Other(box) : new Fake(box));
        }
        // Add an entity explicitly straddling cell boundaries along X, Y and Z to verify 2-cell dedupe.
        section.add(new Other(new AABB(-14.3, 51.5, 33.7, -13.7, 52.5, 34.3)));

        List<AABB> queries = List.of(
                // Single cell.
                new AABB(-15.8, 48.2, 32.2, -14.2, 51.8, 33.8),
                // Two cells along X, Z, and Y (each straddling one boundary).
                new AABB(-15.5, 49, 32.5, -13.5, 51, 33.5),
                new AABB(-15.5, 49, 33.5, -14.5, 51, 34.5),
                new AABB(-15.5, 51.2, 32.5, -14.5, 52.8, 33.5),
                // Two cells where one cell is outside all entities (empty cell shortcut).
                new AABB(-15.8, 61, 32.2, -13.2, 63, 33.8),
                // Many cells (4×4×4 = 64 <= MAX_QUERY_CELLS, >32 candidates) exercising Scratch mergeSort + dedupe.
                new AABB(-15.5, 48.5, 32.5, -8.5, 63, 39.5));

        for (AABB query : queries) {
            List<EntityAccess> expected = section.scan(query);
            assertEquals(expected, section.queryGrid(query), "untyped query " + query);
            assertEquals(expected.stream().filter(Other.class::isInstance).toList(), section.queryGridForOthers(query),
                    "typed query " + query);
        }
    }

    @Test
    void duplicateOrUntrackableMembersDropTheGrid() {
        Section section = new Section(KEY);
        Fake entity = new Fake(new AABB(-15.5, 50, 33, -15, 51, 33.5));
        section.add(entity);
        section.add(entity);
        assertTrue(section.grid.isDead());
        assertNull(entity.vanadium$crowd());
        assertNull(section.queryGrid(entity.box));
    }

    @Test
    void crowdGridsBuildAndDropAtTheThreshold() {
        int threshold = CrowdGrids.THRESHOLD;
        Storage storage = new Storage();
        List<Fake> entities = new ArrayList<>();
        for (int i = 0; i < threshold; i++) {
            int x = i % 8;
            int z = i / 8;
            entities.add(new Fake(new AABB(-15.5 + x, 50, 33 + z, -15 + x, 51, 33.5 + z)));
        }
        Fake first = entities.getFirst();
        Fake last = entities.getLast();
        for (Fake entity : entities) {
            storage.add(entity);
        }
        storage.refresh();
        assertNull(storage.slot.grid(), "an unarmed storage queued a section");
        storage.remove(last);
        storage.add(last); // Armed now: reaching the threshold queues it.
        storage.refresh();
        CrowdGrid<EntityAccess> grid = storage.slot.grid();
        assertNotNull(grid);
        for (Fake entity : entities) {
            assertSame(grid, entity.vanadium$crowd().grid);
        }
        assertEquals(1, storage.crowds.indexedCount());

        // An unprotected write: the grid stops validating and is rebuilt at the next refresh.
        storage.unprotected = 3;
        assertNull(grid.query(first.box, _ -> Continuation.CONTINUE));
        storage.refresh();
        CrowdGrid<EntityAccess> rebuilt = storage.slot.grid();
        assertNotNull(rebuilt);
        assertTrue(grid.isDead() && rebuilt != grid && !rebuilt.isOutdated());
        assertNotNull(rebuilt.query(first.box, _ -> Continuation.CONTINUE));

        // Shrinking below half drops it at once; growing back queues it again.
        List<Fake> removed = entities.subList(0, threshold - threshold / 2 + 1);
        for (Fake entity : removed) {
            storage.remove(entity);
        }
        assertNull(storage.slot.grid());
        assertTrue(rebuilt.isDead());
        for (Fake entity : entities) {
            assertNull(entity.vanadium$crowd());
        }
        for (Fake entity : removed) {
            storage.add(entity);
        }
        storage.refresh();
        assertNotNull(storage.slot.grid());

        // Disabled: dropped; a section that left the storage is dropped too.
        storage.crowds.clear();
        assertNull(storage.slot.grid());
        assertEquals(0, storage.crowds.indexedCount());
        storage.remove(first);
        storage.add(first);
        storage.refresh(); // Not armed while disabled, so nothing was queued.
        assertNull(storage.slot.grid());
        storage.remove(first);
        storage.add(first);
        storage.crowds.refresh(() -> storage.unprotected, _ -> null);
        assertNull(storage.slot.grid());
    }

    /**
     * Writers move, re-section and remove entities while readers query, with no pauses inside a round. Every entity
     * whose box intersects the query box throughout comes back exactly once; none comes back twice; one removed before
     * the query started never comes back. Quiet phases between rounds make sure the grid itself (not only the fallback)
     * answered queries.
     */
    @Test
    void concurrentReadersSeeEveryEntityThatStaysInTheBox() {
        SplittableRandom random = new SplittableRandom(99);
        Traffic traffic = new Traffic(random);
        traffic.run();
        assertTrue(traffic.viaGrid.get() >= Traffic.ROUNDS * Traffic.READERS * Traffic.QUIET_QUERIES,
                "the grid answered only " + traffic.viaGrid.get() + " queries");

        // Afterwards the grids agree with their lists exactly.
        for (Section section : List.of(traffic.a, traffic.b)) {
            for (int i = 0; i < 300; i++) {
                AABB box = randomBox(random, 6).move(section == traffic.b ? 16 : 0, 0, 0)
                        .inflate(random.nextDouble(0, 2));
                assertEquals(section.scan(box), section.queryGrid(box));
            }
            for (EntityAccess entity : section.list) {
                assertSame(section.grid, ((Fake) entity).vanadium$crowd().grid);
            }
        }
        for (Churner churner : traffic.churners) {
            if (churner.isRemoved()) {
                assertNull(churner.vanadium$crowd());
            }
        }
        assertFalse(traffic.a.grid.isDead() || traffic.b.grid.isDead());
    }
}
