package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import net.minecraft.SharedConstants;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Items for the furnace tests, whose fuels and recipes take a few ticks. */
final class FurnaceFixture {
    static final int MAX_STACK = 64;

    /** In ticks. */
    static final int IRON_TIME = 10;
    static final int COAL_TIME = 25;
    static final int LAVA_TIME = 300;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        bind(Items.RAW_IRON, MAX_STACK);
        bind(Items.RAW_GOLD, MAX_STACK);
        bind(Items.IRON_INGOT, MAX_STACK);
        bind(Items.WET_SPONGE, MAX_STACK);
        bind(Items.SPONGE, MAX_STACK);
        bind(Items.COAL, MAX_STACK);
        bind(Items.LAVA_BUCKET, 1);
        bind(Items.BUCKET, 16);
        bind(Items.WATER_BUCKET, 1);
    }

    final ItemIdentities identities = new ItemIdentities();
    final HeldStack rawIron = this.stack(Items.RAW_IRON, 1);
    final HeldStack rawGold = this.stack(Items.RAW_GOLD, 1);
    final HeldStack ingot = this.stack(Items.IRON_INGOT, 1);
    final HeldStack wetSponge = this.stack(Items.WET_SPONGE, 1);
    final HeldStack sponge = this.stack(Items.SPONGE, 1);

    final FurnaceFuel coal = new FurnaceFuel(this.stack(Items.COAL, 1).item(), COAL_TIME, 1.0F, null, null);
    final FurnaceFuel waterBucket = new FurnaceFuel(this.stack(Items.WATER_BUCKET, 1).item(), 0, 1.0F, null, null);
    final FurnaceFuel bucket = new FurnaceFuel(this.stack(Items.BUCKET, 1).item(), 0, 1.0F, null, this.waterBucket);
    final FurnaceFuel lava = new FurnaceFuel(this.stack(Items.LAVA_BUCKET, 1).item(), LAVA_TIME, 1.0F, this.bucket,
            null);

    final FurnaceRecipe iron = new FurnaceRecipe(this.ingot, IRON_TIME, MAX_STACK, false);
    final FurnaceRecipe drying = new FurnaceRecipe(this.sponge, IRON_TIME, MAX_STACK, true);

    /** A server binds them when it loads its data packs. */
    @SuppressWarnings("deprecation")
    private static void bind(Item item, int maxStackSize) {
        item.builtInRegistryHolder().bindComponents(
                DataComponentMap.builder().set(DataComponents.MAX_STACK_SIZE, maxStackSize).build());
    }

    HeldStack stack(Item item, int count) {
        return this.identities.hold(new ItemStack(item, count));
    }
}
