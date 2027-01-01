package com.synsenetwork.vanadium.furnace;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import org.jspecify.annotations.Nullable;

/** What {@link FurnaceTurns} and {@link LiveFurnaces} need of a furnace in a live level. Server thread. */
public interface LiveFurnaceAccess extends FurnaceAccess {
    /** What vanilla would cook the stack by, which for two recipes of one ingredient is the one it used last. */
    @Nullable RecipeHolder<? extends AbstractCookingRecipe> vanadium$findRecipe(ServerLevel level, ItemStack input);

    /** In ticks. */
    int vanadium$burnTime(ServerLevel level, ItemStack fuel);

    float vanadium$fuelSpeed(ServerLevel level, ItemStack fuel);

    /** Whether the level doesn't tick it, because it would do nothing until it is touched. */
    boolean vanadium$isAsleep();

    void vanadium$setAsleep(boolean asleep);
}
