package com.synsenetwork.vanadium.spatial;

import net.minecraft.core.SectionPos;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.util.Continuation;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.Visibility;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a {@link SectionCrowd} finds whom vanilla's own {@link EntitySection} finds, which no mixin changes here. */
final class SectionCrowdTest {
    /** Negative on X and Y. */
    private static final SectionPos SECTION = SectionPos.of(-1, -4, 2);

    private static final EntityTypeTest<EntityAccess, Other> OTHERS = EntityTypeTest.forClass(Other.class);

    /** One of another class. */
    private static final class Other extends BoxedEntity {
        private Other(int id, AABB box) {
            super(id, box);
        }
    }

    /** The same entities in a section of vanilla's and in a crowd. */
    private static final class Section {
        private final EntitySection<EntityAccess> vanilla = new EntitySection<>(EntityAccess.class, Visibility.TICKING);
        private final ClassInstanceMultiMap<EntityAccess> list = new ClassInstanceMultiMap<>(EntityAccess.class);
        private final SectionCrowd<EntityAccess> crowd = new SectionCrowd<>(this.list);
        private final List<BoxedEntity> entities = new ArrayList<>();
        private int nextId;

        private BoxedEntity add(AABB box) {
            // Every third, so that there are enough for a query by class.
            BoxedEntity entity = this.nextId % 3 == 0 ? new Other(this.nextId, box) : new BoxedEntity(this.nextId, box);
            this.nextId++;
            this.entities.add(entity);
            this.list(entity);
            return entity;
        }

        private void list(EntityAccess entity) {
            this.vanilla.add(entity);
            this.list.add(entity);
            this.crowd.added(entity);
        }

        private void remove(BoxedEntity entity) {
            this.entities.remove(entity);
            this.vanilla.remove(entity);
            this.list.remove(entity);
            this.crowd.removed(entity);
        }

        /** Returns whether the grid answered. */
        private boolean checkQuery(AABB box) {
            List<EntityAccess> expected = new ArrayList<>();
            this.vanilla.getEntities(box, AbortableIterationConsumer.forConsumer(expected::add));
            List<EntityAccess> expectedOthers = new ArrayList<>();
            this.vanilla.getEntities(OTHERS, box, AbortableIterationConsumer.forConsumer(expectedOthers::add));

            List<EntityAccess> others = new ArrayList<>();
            if (this.crowd.query(OTHERS, box, AbortableIterationConsumer.forConsumer(others::add)) != null) {
                assertEquals(expectedOthers, others);
            }
            List<EntityAccess> found = new ArrayList<>();
            if (this.crowd.query(box, AbortableIterationConsumer.forConsumer(found::add)) == null) {
                return false;
            }
            assertEquals(expected, found);
            return true;
        }
    }

    /** In blocks from the section's lowest corner. */
    private static AABB box(double x, double y, double z, double width, double height) {
        return new AABB(x - width / 2, y, z - width / 2, x + width / 2, y + height, z + width / 2)
                .move(SECTION.minBlockX(), SECTION.minBlockY(), SECTION.minBlockZ());
    }

    /** Mostly like animals, but one in eight is as large as a ghast or larger, and some lie outside of the section. */
    private static AABB randomBox(SplittableRandom random) {
        double width = random.nextInt(8) == 0 ? random.nextDouble(4, 20) : random.nextDouble(0.1, 1.5);
        return box(random.nextDouble(-3, 19), random.nextDouble(-5, 17), random.nextDouble(-3, 19), width,
                random.nextDouble(0.1, 3));
    }

    /** As many as it takes for a grid, 2.5 blocks from each other. */
    private static Section crowded() {
        Section section = new Section();
        for (int i = 0; i < SectionCrowd.CROWDED; i++) {
            section.add(box(1 + i % 6 * 2.5, 0, 1 + i / 6 * 2.5, 0.9, 0.9));
        }
        assertTrue(section.crowd.hasGrid());
        return section;
    }

    @Test
    void typeTestsOnlySeeTheirBaseClass() {
        Section section = crowded();
        EntityTypeTest<EntityAccess, Other> restricted = new EntityTypeTest<>() {
            @Override
            public Other tryCast(EntityAccess entity) {
                return Other.class.cast(entity);
            }

            @Override
            public Class<Other> getBaseClass() {
                return Other.class;
            }
        };
        AABB area = box(2, 0, 2, 6, 2);
        List<Other> expected = new ArrayList<>();
        List<Other> found = new ArrayList<>();
        section.vanilla.getEntities(restricted, area, AbortableIterationConsumer.forConsumer(expected::add));
        assertNotNull(section.crowd.query(restricted, area, AbortableIterationConsumer.forConsumer(found::add)));
        assertFalse(expected.isEmpty());
        assertEquals(expected, found);
    }

    @Test
    void findsWhomVanillaFindsInTheSameOrder() {
        for (int seed = 0; seed < 20; seed++) {
            SplittableRandom random = new SplittableRandom(seed);
            Section section = new Section();
            // More than one word of slots, and back to a section without a grid.
            int answered = 0;
            for (int step = 0; step < 3000; step++) {
                boolean isGrowing = step < 1500;
                int action = random.nextInt(10);
                if (section.entities.isEmpty() || action < (isGrowing ? 3 : 2)) {
                    section.add(randomBox(random));
                } else if (action < (isGrowing ? 4 : 5)) {
                    section.remove(section.entities.get(random.nextInt(section.entities.size())));
                } else {
                    BoxedEntity moved = section.entities.get(random.nextInt(section.entities.size()));
                    moved.setBoundingBox(randomBox(random));
                }
                answered += section.checkQuery(randomBox(random)) ? 1 : 0;
            }
            assertTrue(answered > 1000, "the grid answered only " + answered + " queries");
        }
    }

    @Test
    void hasAGridOnlyWhileCrowded() {
        Section section = new Section();
        while (section.entities.size() < SectionCrowd.CROWDED) {
            assertFalse(section.crowd.hasGrid());
            section.add(box(8, 0, 8, 0.9, 0.9));
        }
        assertTrue(section.crowd.hasGrid());

        while (section.entities.size() > SectionCrowd.SPARSE) {
            section.remove(section.entities.getLast());
        }
        assertTrue(section.crowd.hasGrid());
        section.remove(section.entities.getFirst());
        assertFalse(section.crowd.hasGrid());
        for (BoxedEntity entity : section.entities) {
            assertNull(entity.vanadium$crowdMember(), "an entity still reports to a grid that is gone");
        }
    }

    @Test
    void keepsWhoLeftOutOfTheGrid() {
        Section section = crowded();
        BoxedEntity gone = section.entities.get(3);
        section.remove(gone);
        assertNull(gone.vanadium$crowdMember());

        // It may go on moving, here as a member of the next section.
        gone.setBoundingBox(box(8, 0, 8, 0.9, 0.9));
        assertTrue(section.checkQuery(box(8, 0, 8, 2, 2)));
    }

    @Test
    void followsABoxThatOnlyGrows() {
        Section section = crowded();
        AABB far = box(14, 12, 14, 1, 1);
        assertTrue(section.checkQuery(far));

        section.entities.getFirst().setBoundingBox(box(1, 0, 1, 30, 15));
        List<EntityAccess> found = new ArrayList<>();
        assertNotNull(section.crowd.query(far, AbortableIterationConsumer.forConsumer(found::add)));
        assertEquals(List.of(section.entities.getFirst()), found);
    }

    @Test
    void answersForBoxesWithoutAPlace() {
        Section section = crowded();
        for (double value : new double[]{Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY, 3.0e7}) {
            section.entities.getLast().setBoundingBox(new AABB(value, 0, 0, value, 1, 1));
            section.checkQuery(box(8, 0, 8, 3, 3));
            section.checkQuery(new AABB(value, 0, 0, value, 1, 1));
        }
    }

    @Test
    void leavesLargeQueriesAndRareClassesToVanilla() {
        Section section = crowded();
        assertNull(section.crowd.query(box(8, 0, 8, 16, 16), _ -> Continuation.CONTINUE));

        while (section.list.find(Other.class).size() > 2) {
            section.remove(section.entities.stream().filter(Other.class::isInstance).findFirst().orElseThrow());
        }
        assertTrue(section.crowd.hasGrid());
        assertNull(section.crowd.query(OTHERS, box(8, 0, 8, 1, 1), _ -> Continuation.CONTINUE));
    }

    @Test
    void stopsWhenTheConsumerHasEnough() {
        Section section = new Section();
        for (int i = 0; i < SectionCrowd.CROWDED; i++) {
            section.add(box(8, 0, 8, 0.9, 0.9));
        }

        List<EntityAccess> found = new ArrayList<>();
        Continuation result = section.crowd.query(box(8, 0, 8, 1, 1), entity -> {
            found.add(entity);
            return found.size() == 2 ? Continuation.ABORT : Continuation.CONTINUE;
        });
        assertEquals(Continuation.ABORT, result);
        assertEquals(section.entities.subList(0, 2), found);
    }

    /** What a query finds if this is done to the section after each entity that it finds. */
    private static List<Integer> foundWhile(int entities, BiConsumer<Section, EntityAccess> change,
                                            boolean byVanilla) {
        Section section = new Section();
        for (int i = 0; i < entities; i++) {
            section.add(box(i % 2 == 0 ? 2 : 14, 0, 8, 0.9, 0.9));
        }

        List<Integer> found = new ArrayList<>();
        AbortableIterationConsumer<EntityAccess> consumer = entity -> {
            found.add(entity.getId());
            change.accept(section, entity);
            return Continuation.CONTINUE;
        };
        AABB box = box(2, 0, 8, 2, 2);
        @Nullable Continuation result = byVanilla ? section.vanilla.getEntities(OTHERS, box, consumer)
                : section.crowd.query(OTHERS, box, consumer);
        assertEquals(Continuation.CONTINUE, result);
        return found;
    }

    private static void checkWhile(int entities, BiConsumer<Section, EntityAccess> change) {
        List<Integer> expected = foundWhile(entities, change, true);
        assertFalse(expected.isEmpty());
        assertEquals(expected, foundWhile(entities, change, false));
    }

    @Test
    void seesMovesThatTheConsumerMakes() {
        // Of those still ahead, one leaves the box and two come into it, the last of them in the next word of slots.
        checkWhile(150, (section, entity) -> {
            for (int ahead : new int[]{6, 9, 69}) {
                int id = entity.getId() + ahead;
                if (id < section.entities.size()) {
                    section.entities.get(id).setBoundingBox(box(ahead % 2 == 0 ? 14 : 2, 0, 8, 0.9, 0.9));
                }
            }
        });
    }

    @Test
    void goesOnWhileTheConsumerAddsAndRemovesOthers() {
        // Vanilla's list of a class doesn't mind what happens to other classes. This frees slots before the current one
        // and then needs more than there are, which outside of a query would give everybody a new slot.
        checkWhile(150, (section, entity) -> {
            for (BoxedEntity other : List.copyOf(section.entities)) {
                if (!(other instanceof Other) && other.getId() < entity.getId()) {
                    section.remove(other);
                }
            }
            for (int i = 0; i < 30; i++) {
                section.list(new BoxedEntity(1000, box(2, 0, 8, 0.9, 0.9)));
            }
        });
        // So few are left that the section has no use for a grid, but the query still has to hear of moves.
        checkWhile(3 * (SectionCrowd.SPARSE - 1), (section, entity) -> {
            for (BoxedEntity other : List.copyOf(section.entities)) {
                if (!(other instanceof Other)) {
                    section.remove(other);
                } else if (other.getId() == entity.getId() + 3) {
                    other.setBoundingBox(box(2, 0, 8, 0.9, 0.9));
                }
            }
        });
    }

    @Test
    void survivesRemovalOfWhatItLooksFor() {
        Section section = new Section();
        for (int i = 0; i < SectionCrowd.CROWDED; i++) {
            section.add(box(8, 0, 8, 0.9, 0.9));
        }

        // Each one that is found takes the next one out. Vanilla's list throws here.
        List<EntityAccess> found = new ArrayList<>();
        section.crowd.query(box(8, 0, 8, 1, 1), entity -> {
            found.add(entity);
            int next = section.entities.indexOf(entity) + 1;
            if (next < section.entities.size()) {
                section.remove(section.entities.get(next));
            }
            return Continuation.CONTINUE;
        });
        assertEquals(section.entities, found);
        assertEquals(SectionCrowd.CROWDED / 2, found.size());
    }

    @Test
    void answersAQueryWithinAQuery() {
        Section section = crowded();
        List<EntityAccess> found = new ArrayList<>();
        section.crowd.query(box(4, 0, 4, 5, 2), entity -> {
            found.add(entity);
            assertTrue(section.checkQuery(box(4, 0, 4, 3, 2)));
            return Continuation.CONTINUE;
        });
        List<EntityAccess> expected = new ArrayList<>();
        section.vanilla.getEntities(box(4, 0, 4, 5, 2), AbortableIterationConsumer.forConsumer(expected::add));
        assertEquals(expected, found);
    }

    @Test
    void leavesEntitiesItCannotFollowToVanilla() {
        Section twice = crowded();
        twice.list(twice.entities.getFirst());
        assertFalse(twice.crowd.hasGrid(), "an entity is listed twice");

        // In two sections at once, where it can only tell one grid about its moves.
        Section first = crowded();
        Section second = crowded();
        second.list(first.entities.getFirst());
        assertFalse(second.crowd.hasGrid(), "an entity reports to another section");
        assertTrue(first.crowd.hasGrid());
        first.entities.getFirst().setBoundingBox(box(14, 9, 14, 1, 1));
        assertTrue(first.checkQuery(box(14, 9, 14, 2, 2)));
    }
}
