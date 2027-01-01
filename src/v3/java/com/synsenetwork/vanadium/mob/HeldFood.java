package com.synsenetwork.vanadium.mob;

import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.jspecify.annotations.Nullable;

import java.util.function.ToIntFunction;

/**
 * Which species follow what a player holds in one hand. The item tags are only asked when another stack is in the hand
 * than before, because all animals around the player ask for the same one.
 *
 * <p>One per hand, for no longer than a tick: a reload can change the tags between two. Server thread.
 */
final class HeldFood {
    /** The species, each a bit. */
    static final int COW = 1;
    static final int PIG = 1 << 1;
    static final int SHEEP = 1 << 2;
    static final int CHICKEN = 1 << 3;

    private final ToIntFunction<ItemStack> followers;

    /** The stack that was asked about last, or null before the first. Its item never changes, only its count. */
    private @Nullable ItemStack stack;

    /** The species that follow it. */
    private int species;

    /** @param followers the species that follow a stack, added up: {@link #followersOf}, except in tests */
    HeldFood(ToIntFunction<ItemStack> followers) {
        this.followers = followers;
    }

    /** @param held what is in the hand at this moment */
    boolean attracts(int species, ItemStack held) {
        // Most hands are empty. A stack can also have been used up since the last call.
        if (held.isEmpty()) {
            return false;
        }
        if (held != this.stack) {
            this.stack = held;
            this.species = this.followers.applyAsInt(held);
        }
        return (this.species & species) != 0;
    }

    /** By the same tags as vanilla's {@code TemptGoal}s of these species. */
    static int followersOf(ItemStack held) {
        int species = held.is(ItemTags.COW_FOOD) ? COW : 0;
        if (held.is(ItemTags.PIG_FOOD) || held.is(Items.CARROT_ON_A_STICK)) {
            species |= PIG;
        }
        if (held.is(ItemTags.SHEEP_FOOD)) {
            species |= SHEEP;
        }
        if (held.is(ItemTags.CHICKEN_FOOD)) {
            species |= CHICKEN;
        }
        return species;
    }

    static int speciesOf(Animal animal) {
        return switch (animal) {
            case Cow _ -> COW;
            case Pig _ -> PIG;
            case Sheep _ -> SHEEP;
            case Chicken _ -> CHICKEN;
            default -> throw new IllegalArgumentException(animal + " is of no type that can have turns");
        };
    }
}
