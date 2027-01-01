package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That an item finds everything that it could merge with, wherever the borders of the cells are. */
@Timeout(60)
final class MergeCellsTest {
    private static final int DIMENSION = 3;

    /** Of an item, in blocks. */
    private static final double SIZE = 0.25;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.DIRT);
        bind(Items.COBBLESTONE);
    }

    private final ItemIdentities identities = new ItemIdentities();
    private final Publications publications = new Publications(1, 8, 16);
    private final MergeCells cells = new MergeCells(this.publications.slots(), DIMENSION);
    private long lastNumber;

    @SuppressWarnings("deprecation")
    static void bind(Item item) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
    }

    private MergeItem item(Item item, int count, @Nullable UUID owner, double x, double y, double z) {
        HeldStack stack = this.identities.hold(new ItemStack(item, count));
        return new MergeItem(new UUID(0, this.lastNumber), stack, owner,
                new AABB(x - SIZE / 2, y, z - SIZE / 2, x + SIZE / 2, y + SIZE, z + SIZE / 2), false);
    }

    private MergeItem dirt(int count, double x, double y, double z) {
        return this.item(Items.DIRT, count, null, x, y, z);
    }

    private Slot<MergeItem> add(MergeItem item) {
        Slot<MergeItem> slot = this.publications.slots().slot(
                new SlotKey<>(DIMENSION, MergeItem.KIND, ++this.lastNumber));
        this.change(slot, null, item);
        return slot;
    }

    /** As the host does it. */
    private void change(Slot<MergeItem> slot, @Nullable MergeItem before, @Nullable MergeItem after) {
        Plan plan = this.publications.newPlan();
        if (before == null) {
            plan.create(plan.require(slot), after);
        } else if (after == null) {
            plan.retire(plan.require(slot));
        } else {
            plan.update(plan.require(slot), after);
        }
        this.cells.stage(plan, slot, before, after);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(0).publish(plan));
        if (before != null) {
            this.cells.forgetEmpty(slot, before);
        }
    }

    private Set<Slot<MergeItem>> found(MergeItem asker) {
        Set<Slot<MergeItem>> found = new HashSet<>();
        for (MergeCell members : this.cells.around(asker, MergeGate.OPEN)) {
            for (int i = 0; i < members.size(); i++) {
                assertTrue(found.add(members.item(i)), "an item is found twice");
            }
        }
        return found;
    }

    /** At 0, at borders of cells, sections and regions on both sides of it, and near the border of the world. */
    @Test
    void neighboursAcrossEveryBorderAreFound() {
        for (int border : new int[] {0, -1, 1, -2, 2, -16, 16, -512, 512, -29_999_984, 29_999_984}) {
            for (double offset : new double[] {-0.7, -0.4, 0.4, 0.7}) {
                Slot<MergeItem> alongX = this.add(this.dirt(1, border + offset, border % 64, border));
                Slot<MergeItem> alongZ = this.add(this.dirt(1, border, border % 64, border + offset));
                Slot<MergeItem> above = this.add(this.dirt(1, border, border % 64 + 0.2, border));
                Slot<MergeItem> below = this.add(this.dirt(1, border, border % 64 - 0.2, border));
                Set<Slot<MergeItem>> found = this.found(this.dirt(1, border, border % 64, border));
                assertTrue(found.containsAll(List.of(alongX, alongZ, above, below)),
                        () -> offset + " from " + border);
            }
        }
    }

    @Test
    void everythingInReachIsFound() {
        Random random = new Random(7);
        List<Slot<MergeItem>> slots = new ArrayList<>();
        for (int i = 0; i < 600; i++) {
            slots.add(this.add(this.dirt(1 + random.nextInt(63), random.nextDouble(-5, 5), random.nextDouble(-2, 2),
                    random.nextDouble(-5, 5))));
        }

        int reached = 0;
        for (Slot<MergeItem> slot : slots) {
            MergeItem asker = slot.observe().value();
            Set<Slot<MergeItem>> found = this.found(asker);
            for (Slot<MergeItem> other : slots) {
                MergeItem item = other.observe().value();
                if (other != slot && asker.takes(item) && MergeItem.reaches(asker.box(), item.box())) {
                    reached++;
                    assertTrue(found.contains(other), () -> asker + " does not find " + item);
                }
            }
        }
        assertTrue(reached > 100, "the items are too far apart to say anything");
    }

    /** In a pile that has settled nearly all stacks are large, so none of them has to look at all others. */
    @Test
    void whatCannotBeOneStackIsNotLookedAt() {
        Slot<MergeItem> small = this.add(this.dirt(32, 0, 0, 0));
        Slot<MergeItem> large = this.add(this.dirt(33, 0, 0, 0));
        this.add(this.item(Items.COBBLESTONE, 1, null, 0, 0, 0));
        assertEquals(Set.of(small), this.found(this.dirt(33, 0, 0, 0)));
        assertEquals(Set.of(small, large), this.found(this.dirt(32, 0, 0, 0)));
    }

    /** The owner's hash must not reach the bits for the size and the shard. */
    @Test
    void ownersAreKeptApartWithoutLosingAnybody() {
        for (int i = 0; i < 64; i++) {
            UUID owner = new UUID(0, i * 0x0101_0101L);
            MergeItem owned = this.item(Items.DIRT, 1 + i % 63, owner, -0.1, 0, -0.1);
            Slot<MergeItem> slot = this.add(owned);
            assertTrue(this.found(this.item(Items.DIRT, 1, owner, 0, 0, 0)).contains(slot));
            assertFalse(owned.takes(this.dirt(1, 0, 0, 0)));
        }
    }

    @Test
    void movingAndLeavingKeepsTheCellsInStepAndLeavesNothing() {
        MergeItem first = this.dirt(1, -0.5, 0, -0.5);
        MergeItem moved = this.dirt(1, -2.5, 0, -0.5);
        MergeItem grown = this.dirt(40, -2.5, 0, -0.5);
        Slot<MergeItem> slot = this.add(first);
        this.change(slot, first, moved);
        assertEquals(Set.of(), this.found(this.dirt(1, 0.5, 0, 0.5)));
        assertEquals(Set.of(slot), this.found(moved));

        this.change(slot, moved, grown);
        assertEquals(Set.of(slot), this.found(moved));
        assertEquals(Set.of(), this.found(grown));

        this.change(slot, grown, null);
        assertEquals(Set.of(), this.found(moved));
    }
}
