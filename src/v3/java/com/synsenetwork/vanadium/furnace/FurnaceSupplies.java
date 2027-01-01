package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.ItemIdentity;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
import org.jspecify.annotations.Nullable;

/**
 * What the data packs say about the ingredient and the fuel of one furnace. Server thread; the turns only get
 * {@code recipe} and {@code fuel}.
 *
 * @param version   the {@link FurnaceHost#version} that it is from
 * @param input     the ingredient, or null if there was none
 * @param recipe    null if it can't be cooked
 * @param recipeKey of {@code recipe}, and null if that is
 * @param fuel      null if the slot was empty
 */
record FurnaceSupplies(int version, @Nullable ItemIdentity input, @Nullable FurnaceRecipe recipe,
                       @Nullable ResourceKey<Recipe<?>> recipeKey, @Nullable FurnaceFuel fuel) {
    /** Whether nothing has to be looked up for these contents. */
    boolean covers(int version, FurnaceContents contents) {
        if (this.version != version || contents.input() != null && contents.input().item() != this.input) {
            return false;
        }
        if (contents.fuel() == null) {
            return true;
        }
        // Vanilla drops what several leave, one by one, beside the furnace.
        return this.fuel != null && contents.fuel().item() == this.fuel.item()
                && (this.fuel.leftover() == null || contents.fuel().count() == 1);
    }

    /** A furnace with these contents, which they {@linkplain #covers cover}. */
    FurnaceState begin(long slot, FurnaceContents contents, FurnaceTimers timers) {
        return new FurnaceState(slot, contents, timers, contents.input() == null ? null : this.recipe,
                contents.fuel() == null ? null : this.fuel, 0);
    }
}
