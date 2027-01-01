package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

/** With sections in slots of their own, as {@code ColumnDirectory} has them. This thread is the server's. */
final class CurrentTerrainTest {
    private static final Kind<TerrainSection> SECTION = Kind.inMemory(1, "section");

    private final Publications publications = new Publications(1, 4, 16);

    /** How often a section was looked up instead of remembered. */
    private int lookups;
    private final CurrentTerrain terrain = new CurrentTerrain(this.publications, this::view);

    private TerrainView view(Plan plan) {
        return (sectionX, sectionY, sectionZ) -> {
            this.lookups++;
            return plan.require(this.slot(sectionX, sectionY, sectionZ)).value();
        };
    }

    private Slot<TerrainSection> slot(int sectionX, int sectionY, int sectionZ) {
        return this.publications.slots().slot(
                new SlotKey<>(0, SECTION, SectionPos.asLong(sectionX, sectionY, sectionZ)));
    }

    /** @param section null to take away what is there */
    private void publish(Slot<TerrainSection> slot, @Nullable TerrainSection section) {
        Plan plan = this.publications.newPlan();
        Image<TerrainSection> image = plan.require(slot);
        if (section == null) {
            plan.retire(image);
        } else if (image.isPresent()) {
            plan.update(image, section);
        } else {
            plan.create(image, section);
        }
        assertEquals(PublishResult.APPLIED, this.publications.publisher(0).publish(plan));
    }

    @Test
    void anUnchangedSectionIsLookedUpOnce() {
        TerrainSection section = TerrainSection.air(-1, 0, -1);
        this.publish(this.slot(-1, 0, -1), section);
        TerrainSection other = TerrainSection.air(0, 0, 0);
        this.publish(this.slot(0, 0, 0), other);
        for (int i = 0; i < 5; i++) {
            assertSame(section, this.terrain.section(-1, 0, -1));
            assertSame(other, this.terrain.section(0, 0, 0));
        }
        assertEquals(2, this.lookups);
    }

    @Test
    void anEditCountsAtOnceAndOnlyForItsSection() {
        TerrainSection before = TerrainSection.air(-1, 0, -1);
        TerrainSection other = TerrainSection.air(0, 0, 0);
        this.publish(this.slot(-1, 0, -1), before);
        this.publish(this.slot(0, 0, 0), other);
        assertSame(before, this.terrain.section(-1, 0, -1));
        assertSame(other, this.terrain.section(0, 0, 0));

        TerrainSection after = before.withBlock(-1, 0, -1, FlatTerrain.STONE);
        assertNotSame(before, after);
        this.publish(this.slot(-1, 0, -1), after);
        assertSame(after, this.terrain.section(-1, 0, -1));
        assertSame(other, this.terrain.section(0, 0, 0));
        assertEquals(3, this.lookups);
    }

    /** A chunk that goes leaves a slot without a value, which is then forgotten. A later one is another slot. */
    @Test
    void aSectionGoesAndComesBack() {
        assertNull(this.terrain.section(3, 0, 3));
        TerrainSection first = TerrainSection.air(3, 0, 3);
        this.publish(this.slot(3, 0, 3), first);
        assertSame(first, this.terrain.section(3, 0, 3));

        Slot<TerrainSection> slot = this.slot(3, 0, 3);
        this.publish(slot, null);
        assertNull(this.terrain.section(3, 0, 3));
        this.publications.slots().forget(slot);
        assertNull(this.terrain.section(3, 0, 3));

        TerrainSection second = TerrainSection.air(3, 0, 3);
        this.publish(this.slot(3, 0, 3), second);
        assertSame(second, this.terrain.section(3, 0, 3));
    }

    /** What watched one section watches another after that. */
    @Test
    void nothingIsRememberedAfterClear() {
        TerrainSection first = TerrainSection.air(0, 0, 0);
        TerrainSection second = TerrainSection.air(1, 0, 0);
        this.publish(this.slot(0, 0, 0), first);
        this.publish(this.slot(1, 0, 0), second);
        assertSame(first, this.terrain.section(0, 0, 0));
        this.terrain.clear();

        assertSame(second, this.terrain.section(1, 0, 0));
        assertSame(first, this.terrain.section(0, 0, 0));
        assertEquals(3, this.lookups);
    }
}
