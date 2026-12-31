package com.synsenetwork.vanadium.entity;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.Visibility;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.function.Predicate;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ColumnScanTest {
    /** What a column costs in a split besides its entities. */
    private static final int COLUMN_COST = 2;

    /** Every entity, numbered in the order they were made. */
    private final Map<EntityAccess, Integer> ids = new IdentityHashMap<>();

    private EntityAccess entity() {
        EntityAccess entity = (EntityAccess) Proxy.newProxyInstance(EntityAccess.class.getClassLoader(),
                new Class<?>[]{EntityAccess.class}, (self, method, args) -> switch (method.getName()) {
                    case "hashCode" -> System.identityHashCode(self);
                    case "equals" -> self == args[0];
                    case "getId" -> 0;
                    default -> method.getReturnType() == boolean.class ? false : null;
                });
        this.ids.put(entity, this.ids.size());
        return entity;
    }

    /** An index with accessible sections of very different sizes, plus empty and hidden ones that scans skip. */
    private EntitySectionIndex<EntityAccess> index(SplittableRandom random) {
        EntitySectionIndex<EntityAccess> index = new EntitySectionIndex<>();
        for (int i = 0; i < 300; i++) {
            long key = SectionPos.asLong(random.nextInt(-12, 12), random.nextInt(-4, 20), random.nextInt(-12, 12));
            Visibility visibility = visibility(random);
            EntitySection<EntityAccess> section =
                    index.getOrCreate(key, _ -> new EntitySection<>(EntityAccess.class, visibility));
            int count = switch (random.nextInt(10)) {
                case 0 -> 0;
                case 1 -> random.nextInt(200, 600); // A dense section larger than a job.
                default -> random.nextInt(1, 12);
            };
            for (int j = 0; j < count; j++) {
                section.add(this.entity());
            }
        }
        return index;
    }

    private static Visibility visibility(SplittableRandom random) {
        if (random.nextInt(8) == 0) {
            return Visibility.HIDDEN;
        }
        return random.nextBoolean() ? Visibility.TRACKED : Visibility.TICKING;
    }

    /**
     * What a whole-level scan visits: each accessible, non-empty section's entity stream, in the index's slot order.
     */
    private List<Integer> reference(EntitySectionIndex<EntityAccess> index) {
        List<Integer> visited = new ArrayList<>();
        for (int slot = 0; slot < index.columnSlotCount(); slot++) {
            for (EntitySection<EntityAccess> section : index.columnSlots()[slot].sections) {
                if (!section.isEmpty() && section.getStatus().isAccessible()) {
                    section.getEntities().forEachOrdered(entity -> visited.add(this.ids.get(entity)));
                }
            }
        }
        return visited;
    }

    private List<Integer> idsOf(Iterable<EntityAccess> entities) {
        List<Integer> visited = new ArrayList<>();
        for (EntityAccess entity : entities) {
            visited.add(this.ids.get(entity));
        }
        return visited;
    }

    @Test
    void fullIterationMatchesSections() {
        EntitySectionIndex<EntityAccess> index = this.index(new SplittableRandom(7));
        List<Integer> expected = this.reference(index);
        ColumnScan<EntityAccess> scan = index.accessibleEntities();
        assertEquals(expected, this.idsOf(scan));
        assertEquals(expected, this.idsOf(scan.range(0, scan.size(), null)));
        Iterator<EntityAccess> iterator = index.accessibleEntities().iterator();
        for (int i = 0; i < expected.size(); i++) {
            iterator.next(); // next() without hasNext() still advances.
        }
        assertFalse(iterator.hasNext());
        assertThrows(NoSuchElementException.class, iterator::next);

        // Hidden and empty sections are not scanned; the count matches only accessible entities.
        LongSet columns = index.chunksWithSections();
        int accessible = 0;
        for (long chunk : columns) {
            for (EntitySection<EntityAccess> section : index.sectionsInChunk(chunk)) {
                if (!section.isEmpty() && section.getStatus().isAccessible()) {
                    accessible += section.size();
                }
            }
        }
        assertEquals(accessible, expected.size());
        // Every column is in exactly one slot.
        assertEquals(columns.size(), index.accessibleEntities().size());
    }

    @Test
    void consecutiveRangesConcatenateToTheFullOrder() {
        SplittableRandom random = new SplittableRandom(11);
        EntitySectionIndex<EntityAccess> index = this.index(random);
        ColumnScan<EntityAccess> columns = index.accessibleEntities();
        List<Integer> expected = this.reference(index);
        List<Integer> expectedEven = expected.stream().filter(id -> id % 2 == 0).toList();
        for (int parts : new int[]{1, 2, 3, 7, 16, 25, 97, columns.size() + 3}) {
            int[] bounds = columns.split(parts, COLUMN_COST);
            assertEquals(expected, this.idsBetween(columns, bounds, null), "parts=" + parts);
            assertEquals(expectedEven, this.idsBetween(columns, bounds, entity -> this.ids.get(entity) % 2 == 0),
                    "filtered parts=" + parts);
        }
        for (int i = 0; i < 200; i++) {
            IntStream cuts = random.ints(random.nextInt(0, 12), 0, columns.size() + 1);
            int[] bounds = IntStream.concat(IntStream.of(0, columns.size()), cuts).sorted().toArray();
            assertEquals(expected, this.idsBetween(columns, bounds, null), "cuts " + Arrays.toString(bounds));
        }
        assertEquals(List.of(), this.idsOf(columns.range(5, 5, null)));
        assertEquals(List.of(), this.idsOf(columns.range(columns.size(), columns.size(), null)));
        ColumnScan<EntityAccess> nothing = new EntitySectionIndex<EntityAccess>().accessibleEntities();
        assertEquals(List.of(), this.idsOf(nothing));
        assertEquals(0, nothing.size());
    }

    /** What the ranges from each bound to the next visit, one range after the other. */
    private List<Integer> idsBetween(ColumnScan<EntityAccess> columns, int[] bounds,
                                     @Nullable Predicate<EntityAccess> filter) {
        List<Integer> visited = new ArrayList<>();
        for (int i = 1; i < bounds.length; i++) {
            visited.addAll(this.idsOf(columns.range(bounds[i - 1], bounds[i], filter)));
        }
        return visited;
    }

    @Test
    void scansRecordColumnWeightsForBalancedSplits() {
        EntitySectionIndex<EntityAccess> index = this.index(new SplittableRandom(5));
        List<Integer> expected = this.reference(index);
        ColumnScan<EntityAccess> first = index.accessibleEntities();
        assertEquals(0, first.weight(), "no scan has run yet");
        // A split before any scan still covers every column.
        int[] unweighted = first.split(8, COLUMN_COST);
        assertEquals(first.size(), unweighted[unweighted.length - 1]);

        this.idsOf(first.range(0, first.size() / 2, null));
        this.idsOf(first.range(first.size() / 2, first.size(), null));
        ColumnScan<EntityAccess> columns = index.accessibleEntities();
        assertEquals(expected.size(), columns.weight(), "two half scans saw every entity once");

        long[] costs = new long[columns.size()];
        for (int i = 0; i < costs.length; i++) {
            costs[i] = this.idsOf(columns.range(i, i + 1, null)).size() + COLUMN_COST;
        }
        long total = Arrays.stream(costs).sum();
        long heaviest = Arrays.stream(costs).max().orElseThrow();
        for (int parts : new int[]{2, 3, 8, 37}) {
            int[] bounds = columns.split(parts, COLUMN_COST);
            int ranges = bounds.length - 1;
            assertEquals(0, bounds[0]);
            assertEquals(columns.size(), bounds[ranges]);
            assertTrue(ranges >= 1 && ranges <= parts, "parts=" + parts + ": " + ranges + " ranges");
            for (int i = 0; i < ranges; i++) {
                assertTrue(bounds[i] < bounds[i + 1], "parts=" + parts + ": empty range at " + i);
                // Balanced up to one column: no range exceeds an equal share by more than the heaviest column.
                long share = Arrays.stream(costs, bounds[i], bounds[i + 1]).sum();
                assertTrue(share <= total / ranges + heaviest,
                        "parts=" + parts + ": range " + i + " costs " + share + " of " + total);
            }
        }
    }

    @Test
    void slotsFollowCreationAndRemoval() {
        SplittableRandom random = new SplittableRandom(3);
        EntitySectionIndex<EntityAccess> index = new EntitySectionIndex<>();
        LongSet live = new LongOpenHashSet();
        for (int step = 0; step < 5000; step++) {
            long key = SectionPos.asLong(random.nextInt(-6, 6), random.nextInt(-2, 3), random.nextInt(-6, 6));
            if (live.contains(key) && random.nextInt(3) == 0) {
                index.remove(key);
                live.remove(key);
            } else {
                index.getOrCreate(key, _ -> {
                    EntitySection<EntityAccess> section = new EntitySection<>(EntityAccess.class, Visibility.TRACKED);
                    section.add(this.entity());
                    return section;
                });
                live.add(key);
            }
            if (step % 250 != 0) {
                continue;
            }

            LongSet chunks = new LongOpenHashSet();
            Set<Integer> entities = new HashSet<>();
            for (long sectionKey : live) {
                chunks.add(ChunkPos.pack(SectionPos.x(sectionKey), SectionPos.z(sectionKey)));
                entities.add(this.ids.get(index.get(sectionKey).getEntities().findFirst().orElseThrow()));
            }
            ColumnScan<EntityAccess> columns = index.accessibleEntities();
            assertEquals(chunks.size(), columns.size(), "one slot per column");
            // Every live section's entity, each once.
            List<Integer> scanned = this.idsOf(columns.range(0, columns.size(), null));
            assertEquals(scanned.size(), new HashSet<>(scanned).size());
            assertEquals(entities, new HashSet<>(scanned));
        }
    }
}
