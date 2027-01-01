package com.synsenetwork.vanadium.column;

import com.synsenetwork.vanadium.column.PublishedColumns.PlacedBlock;
import com.synsenetwork.vanadium.publication.AllocatedBytes;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PublishedColumnsTest {
    private static final TerrainBlock STONE = new TerrainBlock(1, CollisionShape.FULL_BLOCK, ShapeDependence.NONE);
    private static final Kind<Integer> STEPS = Kind.inMemory(1, "steps");

    private final Publications publications = new Publications(2, 4, 16);
    private final PublishedColumns columns = new PublishedColumns(0, this.publications, this.publications.publisher(0));

    private void openWithSection(int sectionX, int sectionY, int sectionZ) {
        this.columns.open(sectionX, sectionZ);
        this.columns.install(TerrainSection.air(sectionX, sectionY, sectionZ));
    }

    /** A plan that has read one section, present or not. */
    private Plan reader(int sectionX, int sectionY, int sectionZ) {
        Plan plan = this.publications.newPlan();
        this.columns.read(plan, sectionX, sectionY, sectionZ);
        return plan;
    }

    private TerrainSection current(int sectionX, int sectionY, int sectionZ) {
        TerrainSection section =
                this.columns.read(this.publications.newPlan(), sectionX, sectionY, sectionZ);
        assertNotNull(section);
        return section;
    }

    @Test
    void whatWasMissingIsPartOfThePlan() {
        Plan beforeColumn = this.reader(-1, -4, -1);
        this.columns.open(-1, -1);
        assertFalse(beforeColumn.isCurrent());

        Plan beforeSection = this.reader(-1, -4, -1);
        Plan otherSection = this.reader(-1, -3, -1);
        this.columns.install(TerrainSection.air(-1, -4, -1));
        assertFalse(beforeSection.isCurrent());
        assertTrue(otherSection.isCurrent());
        assertEquals(-4, this.current(-1, -4, -1).sectionY());
    }

    @Test
    void aChangeFailsOnlyThePlansThatReadItsSection() {
        this.openWithSection(-1, 0, 0);
        this.columns.install(TerrainSection.air(-1, 1, 0));
        TerrainSection untouched = this.current(-1, 1, 0);
        Plan reader = this.reader(-1, 0, 0);
        Plan other = this.reader(-1, 1, 0);

        this.columns.replace(List.of(new PlacedBlock(-1, 15, 0, STONE)));
        assertFalse(reader.isCurrent());
        assertTrue(other.isCurrent());
        assertEquals(STONE, this.current(-1, 0, 0).block(-1, 15, 0));
        assertSame(untouched, this.current(-1, 1, 0));
    }

    /** As after an update that changed neither the block nor its shape. */
    @Test
    void theSameBlockAgainChangesNothing() {
        this.openWithSection(0, 0, 0);
        this.columns.replace(List.of(new PlacedBlock(3, 4, 5, STONE)));
        Plan reader = this.reader(0, 0, 0);

        this.columns.replace(List.of(new PlacedBlock(3, 4, 5, STONE), new PlacedBlock(3, 5, 5, TerrainBlock.AIR)));
        assertTrue(reader.isCurrent());
    }

    /** A block in a section's corner, with its neighbours in three more sections, two of them in other chunks. */
    @Test
    void blocksOnBothSidesOfABorderChangeTogether() {
        this.openWithSection(0, 0, 0);
        this.openWithSection(-1, 0, 0);
        this.openWithSection(0, 0, -1);
        this.columns.install(TerrainSection.air(0, -1, 0));

        this.columns.replace(List.of(new PlacedBlock(0, 0, 0, STONE), new PlacedBlock(-1, 0, 0, STONE),
                new PlacedBlock(0, 0, -1, STONE), new PlacedBlock(0, -1, 0, STONE), new PlacedBlock(1, 0, 0, STONE)));
        assertEquals(STONE, this.current(0, 0, 0).block(0, 0, 0));
        assertEquals(STONE, this.current(0, 0, 0).block(1, 0, 0));
        assertEquals(STONE, this.current(-1, 0, 0).block(-1, 0, 0));
        assertEquals(STONE, this.current(0, 0, -1).block(0, 0, -1));
        assertEquals(STONE, this.current(0, -1, 0).block(0, -1, 0));
    }

    /** A turn that read terrain before the chunk went must not act on it, not even after the chunk is back. */
    @Test
    void nothingIsPublishedOnTerrainOfAnEarlierLife() {
        Slot<Integer> steps = this.publications.slots().slot(new SlotKey<>(0, STEPS, 0));
        Plan walk = this.publications.newPlan();
        this.openWithSection(-1, 0, -1);
        this.columns.read(walk, -1, 0, -1);
        walk.create(walk.require(steps), 1);

        this.columns.close(-1, -1);
        assertNull(this.columns.read(this.publications.newPlan(), -1, 0, -1));
        this.columns.open(-1, -1);
        assertNull(this.columns.read(this.publications.newPlan(), -1, 0, -1));
        this.columns.install(TerrainSection.air(-1, 0, -1));

        assertEquals(PublishResult.RETRY, this.publications.publisher(1).publish(walk));
        assertFalse(steps.observe().isPresent());

        walk.clear();
        assertNotNull(this.columns.read(walk, -1, 0, -1));
        walk.create(walk.require(steps), 1);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(1).publish(walk));
    }

    /** More sections than one plan could change. */
    @Test
    void closingAColumnTakesAllItsSectionsAlong() {
        this.columns.open(0, 0);
        this.openWithSection(1, 0, 0);
        for (int sectionY = -4; sectionY < 20; sectionY++) {
            this.columns.install(TerrainSection.air(0, sectionY, 0));
        }
        Plan neighbour = this.reader(1, 0, 0);

        this.columns.close(0, 0);
        this.columns.open(0, 0);
        for (int sectionY = -4; sectionY < 20; sectionY++) {
            assertFalse(this.columns.isCaptured(0, sectionY, 0));
            assertNull(this.columns.read(this.publications.newPlan(), 0, sectionY, 0));
        }
        assertTrue(neighbour.isCurrent());
    }

    /** The host forgets what readers asked for in vain, and they find the column all the same once it opens. */
    @Test
    void aForgottenColumnCanStillOpen() {
        Plan early = this.reader(5, 0, 5);
        this.columns.forgetAbsent(5, 5);
        assertFalse(early.isCurrent());

        this.openWithSection(5, 0, 5);
        Plan reader = this.reader(5, 0, 5);
        this.columns.forgetAbsent(5, 5);
        assertTrue(reader.isCurrent());
        assertNotNull(this.current(5, 0, 5));
    }

    /** Both sides of zero and of the packed fields' signs, in two dimensions with the same coordinates. */
    @Test
    void everyPositionAndDimensionHasItsOwnTerrain() {
        PublishedColumns other = new PublishedColumns(-1, this.publications, this.publications.publisher(0));
        int[] horizontal = {-1_875_000, -1, 0, 1_874_999};
        int[] vertical = {-128, -1, 0, 127};
        for (int sectionX : horizontal) {
            for (int sectionZ : horizontal) {
                this.columns.open(sectionX, sectionZ);
                other.open(sectionX, sectionZ);
                for (int sectionY : vertical) {
                    this.columns.install(TerrainSection.air(sectionX, sectionY, sectionZ));
                    other.install(TerrainSection.air(sectionX, sectionY, sectionZ));
                }
            }
        }

        for (int sectionX : horizontal) {
            for (int sectionZ : horizontal) {
                other.close(sectionX, sectionZ);
                for (int sectionY : vertical) {
                    TerrainSection section = this.current(sectionX, sectionY, sectionZ);
                    assertEquals(sectionX, section.sectionX());
                    assertEquals(sectionY, section.sectionY());
                    assertEquals(sectionZ, section.sectionZ());
                    assertNull(other.read(this.publications.newPlan(), sectionX, sectionY, sectionZ));
                }
            }
        }
    }

    /** As each step of a mob does, with a plan that it reuses. */
    @Test
    void readingCapturedTerrainAllocatesNothing() {
        for (int sectionX = -1; sectionX <= 0; sectionX++) {
            for (int sectionZ = -1; sectionZ <= 0; sectionZ++) {
                this.openWithSection(sectionX, -1, sectionZ);
                this.columns.install(TerrainSection.air(sectionX, 0, sectionZ));
            }
        }

        Plan walk = this.publications.newPlan();
        assertEquals(0, AllocatedBytes.least(() -> {
            walk.clear();
            for (int sectionX = -1; sectionX <= 0; sectionX++) {
                for (int sectionZ = -1; sectionZ <= 0; sectionZ++) {
                    assertNotNull(this.columns.read(walk, sectionX, -1, sectionZ));
                    assertNotNull(this.columns.read(walk, sectionX, 0, sectionZ));
                }
            }
        }));
    }

    @Test
    void sectionsNeedAnOpenColumnAndAreCapturedOnce() {
        assertThrows(IllegalStateException.class, () -> this.columns.install(TerrainSection.air(0, 0, 0)));
        assertThrows(IllegalStateException.class, () -> this.columns.close(0, 0));
        this.openWithSection(0, 0, 0);
        assertThrows(IllegalStateException.class, () -> this.columns.open(0, 0));
        assertThrows(IllegalStateException.class, () -> this.columns.install(TerrainSection.air(0, 0, 0)));
    }
}
