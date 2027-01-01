package com.synsenetwork.vanadium.inventory;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.SlotKey;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.AABB;

import java.util.Arrays;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Players, drops and containers in the published state of a server that isn't there. */
final class InventoryFixture {
    /** The number for what belongs to no dimension. */
    static final int NO_DIMENSION = -1;
    static final int DIMENSION = 0;

    /** Stands for the bodies and routes that the host has. */
    private static final Kind<AABB> BODY = Kind.inMemory(1, "test body");
    private static final Kind<String> ROUTE = Kind.inMemory(2, "test route");

    private static final int PLAYER_SLOTS = 43;
    private static final AABB AT_PLAYER = new AABB(0, 0, 0, 1, 2, 1);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // A server binds them when it loads its data packs.
        bind(Items.DIRT, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
        bind(Items.COBBLESTONE, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 64).build());
        bind(Items.DIAMOND_SWORD, DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, 1)
                .set(DataComponents.MAX_DAMAGE, 1561).set(DataComponents.DAMAGE, 0).build());
    }

    final ItemIdentities identities = new ItemIdentities();
    final Publications publications = new Publications(3, 8, 16);

    @SuppressWarnings("deprecation")
    private static void bind(Item item, DataComponentMap components) {
        item.builtInRegistryHolder().bindComponents(components);
    }

    HeldStack stack(Item item, int count) {
        return this.identities.hold(new ItemStack(item, count));
    }

    /** All slots full of cobblestone. */
    HeldSlots full(int size) {
        HeldStack[] stacks = new HeldStack[size];
        Arrays.fill(stacks, this.stack(Items.COBBLESTONE, 64));
        return new HeldSlots(stacks);
    }

    /** Puts something new at the key, in place of what is there. */
    <T> Image<T> create(SlotKey<T> key, T value) {
        Plan plan = this.publications.newPlan();
        plan.create(plan.require(this.publications.slots().slot(key)), value);
        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
        return this.observe(key);
    }

    void retire(SlotKey<?> key) {
        Plan plan = this.publications.newPlan();
        plan.retire(plan.require(this.publications.slots().slot(key)));
        assertEquals(PublishResult.APPLIED, this.publish(0, plan));
    }

    <T> Image<T> observe(SlotKey<T> key) {
        return this.publications.slots().slot(key).observe();
    }

    PublishResult publish(int worker, Plan plan) {
        return this.publications.publisher(worker).publish(plan);
    }

    static int count(HeldSlots slots, Item item) {
        int count = 0;
        for (int i = 0; i < slots.size(); i++) {
            HeldStack stack = slots.get(i);
            if (stack != null && stack.item().item() == item) {
                count += stack.count();
            }
        }
        return count;
    }

    /** A player who can be reborn with the same keys. */
    final class TestPlayer {
        final UUID id = UUID.randomUUID();
        final SlotKey<PlayerInventory> inventory = PlayerInventory.key(NO_DIMENSION, this.id);
        private final SlotKey<AABB> body = new SlotKey<>(DIMENSION, BODY, this.id.getMostSignificantBits(),
                this.id.getLeastSignificantBits());
        private final SlotKey<String> route = new SlotKey<>(NO_DIMENSION, ROUTE, this.id.getMostSignificantBits(),
                this.id.getLeastSignificantBits());

        TestPlayer(HeldSlots slots) {
            this.changeRoute();
            this.spawn(slots);
        }

        void spawn(HeldSlots slots) {
            InventoryFixture.this.create(this.body, AT_PLAYER);
            InventoryFixture.this.create(this.inventory, new PlayerInventory(slots, 0));
        }

        void changeRoute() {
            InventoryFixture.this.create(this.route, "route");
        }

        PickupInput touch(long sequence, TestDrop drop) {
            return new PickupInput(observe(this.body).life(), observe(this.route).life(), this.inventory,
                    observe(this.inventory).life(), sequence, drop.key, observe(drop.key).life());
        }

        /** Without the drop's body where that is gone, as the host does it. */
        StagedPickup stage(Plan plan, PickupInput input, TestDrop drop, long gameTime) {
            return this.stage(plan, input, drop, gameTime, false);
        }

        StagedPickup stage(Plan plan, PickupInput input, TestDrop drop, long gameTime, boolean infiniteMaterials) {
            PickupPlayer player = this.asPickupPlayer(infiniteMaterials);
            Image<AABB> dropBody = plan.require(publications.slots().slot(drop.body));
            DropTouch touch = dropBody.isPresent()
                    ? new DropTouch(dropBody, dropBody.value(), DropTouch.reachOf(observe(this.body).value())) : null;
            StagedPickup staged = Pickup.stage(publications.slots(), plan, input, player, touch, gameTime);
            if (staged.removesDrop()) {
                plan.retire(dropBody);
            }
            return staged;
        }

        PickupPlayer asPickupPlayer(boolean infiniteMaterials) {
            return new PickupPlayer(this.id, observe(this.body), observe(this.route), true, infiniteMaterials);
        }

        HeldSlots slots() {
            return observe(this.inventory).value().slots();
        }
    }

    TestPlayer player(HeldSlots slots) {
        return new TestPlayer(slots);
    }

    HeldSlots emptyPlayerSlots() {
        return HeldSlots.empty(PLAYER_SLOTS);
    }

    /** Full of cobblestone, except for so much dirt in the slot. */
    HeldSlots playerSlotsWithDirt(int slot, int count) {
        return this.full(PLAYER_SLOTS).with(slot, this.stack(Items.DIRT, count));
    }

    /** A drop at the players' feet, unless it says otherwise. */
    final class TestDrop {
        final SlotKey<DroppedStack> key;
        final SlotKey<AABB> body;

        TestDrop(DroppedStack dropped, AABB box) {
            UUID id = UUID.randomUUID();
            this.key = DroppedStack.key(DIMENSION, id);
            this.body = new SlotKey<>(DIMENSION, BODY, id.getMostSignificantBits(), id.getLeastSignificantBits());
            InventoryFixture.this.create(this.body, box);
            InventoryFixture.this.create(this.key, dropped);
        }

        /** By somebody who reaches as far as {@link #AT_PLAYER}. */
        DropTouch touch() {
            Image<AABB> image = observe(this.body);
            return new DropTouch(image, image.value(), AT_PLAYER);
        }

        /** How many are left. */
        int count() {
            DroppedStack dropped = observe(this.key).value();
            return dropped == null ? 0 : dropped.stack().count();
        }
    }

    TestDrop drop(HeldStack stack) {
        return this.drop(new DroppedStack(stack, 0, null), new AABB(0, 0, 0, 0.25, 0.25, 0.25));
    }

    TestDrop drop(DroppedStack dropped, AABB box) {
        return new TestDrop(dropped, box);
    }

    /** Creates a container and returns all of it. */
    ContainerFace container(int x, HeldSlots slots, long transferAt) {
        SlotKey<ContainerInventory> key = ContainerInventory.key(DIMENSION, new BlockPos(x, 0, 0));
        long life = this.create(key, new ContainerInventory(slots, transferAt)).life();
        return ContainerFace.whole(key, life, slots.size());
    }

    ContainerInventory contents(ContainerFace face) {
        return this.observe(face.key()).value();
    }
}
