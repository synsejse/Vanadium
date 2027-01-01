package com.synsenetwork.vanadium.furnace;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;

/**
 * What {@link FurnaceMirrors} reads and changes in a live furnace. It goes past the furnace's own {@code setItem},
 * which takes a changed ingredient for a new one and begins to cook it anew. Server thread.
 */
public interface FurnaceAccess {
    /** Whether it has no fire, no progress, and either no ingredient or no fuel. Vanilla's tick does nothing then. */
    boolean vanadium$isCold();

    /** @param slot vanilla's number: the ingredient, the fuel and then the result */
    ItemStack vanadium$stack(int slot);

    void vanadium$setStack(int slot, ItemStack stack);

    FurnaceTimers vanadium$timers();

    void vanadium$setTimers(FurnaceTimers timers);

    /** Sets only {@link FurnaceTimers#lit} and {@link FurnaceTimers#cooked}, which change in every tick. */
    void vanadium$count(int lit, int cooked);

    /** For the experience that the next player to take results gets. */
    void vanadium$addRecipeUses(ResourceKey<Recipe<?>> recipe, int uses);

    /** Whether somebody may have changed it since {@link #vanadium$settle}, or nobody has looked yet. */
    boolean vanadium$isTouched();

    /** Notes that somebody has changed it. Everything that vanilla does to its slots ends up here. */
    void vanadium$touch();

    void vanadium$settle();

    /** Leaves it to vanilla until somebody touches it, or {@link FurnaceHost#version} is another one. */
    void vanadium$refuse(int version);

    /** The version that it was refused under; 0 if it wasn't, or has been touched since. */
    int vanadium$refusedVersion();
}
