package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.ItemStackTemplate;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CookingFuel;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.BlastingRecipe;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.item.crafting.SmeltingRecipe;
import net.minecraft.world.item.crafting.SmokingRecipe;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchBlock;
import net.minecraft.world.level.storage.loot.providers.number.floats.ContextFloatProvider;
import net.minecraft.world.level.storage.loot.providers.number.floats.ResolvableFloat;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConditionalValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProvider;
import net.minecraft.world.level.storage.loot.providers.number.ints.Quotient;
import net.minecraft.world.level.storage.loot.providers.number.ints.ResolvableInt;
import org.jspecify.annotations.Nullable;

/**
 * The live level's side of its furnaces. Copies what the data packs say about an item only where that stays true until
 * they are loaded again: vanilla's three kinds of recipes, which ignore everything but the kind of ingredient, and
 * fuels of vanilla whose numbers depend on nothing but the block. Server thread.
 */
final class LiveFurnaces implements FurnaceHost {
    private final ServerLevel level;
    private final ItemIdentities identities;

    /** Loading the data packs again makes another one, and changes items' components and tags in the same step. */
    private @Nullable RecipeManager recipes;
    private int version;

    LiveFurnaces(ServerLevel level, ItemIdentities identities) {
        this.level = level;
        this.identities = identities;
    }

    @Override
    public int version() {
        RecipeManager current = this.level.recipeAccess();
        if (current != this.recipes) {
            this.recipes = current;
            this.version++;
        }
        return this.version;
    }

    @Override
    public @Nullable FurnaceSupplies find(FurnaceAccess live, FurnaceContents contents) {
        LiveFurnaceAccess furnace = (LiveFurnaceAccess) live;
        HeldStack input = contents.input();
        FurnaceRecipe recipe = null;
        ResourceKey<Recipe<?>> recipeKey = null;
        if (input != null) {
            ItemStack stack = input.toItemStack();
            RecipeHolder<? extends AbstractCookingRecipe> holder = furnace.vanadium$findRecipe(this.level, stack);
            if (holder != null) {
                recipe = this.copy(holder.value(), stack, (AbstractFurnaceBlockEntity) live);
                if (recipe == null) {
                    return null;
                }
                recipeKey = holder.id();
            }
        }

        FurnaceFuel fuel = null;
        if (contents.fuel() != null) {
            fuel = this.findFuel(furnace, contents.fuel());
            if (fuel == null) {
                return null;
            }
        }
        return new FurnaceSupplies(this.version(), input == null ? null : input.item(), recipe, recipeKey, fuel);
    }

    /** Null for a mod's recipe, whose result can depend on anything, and for one that vanilla doesn't cook. */
    private @Nullable FurnaceRecipe copy(AbstractCookingRecipe recipe, ItemStack input,
                                         AbstractFurnaceBlockEntity furnace) {
        Class<? extends AbstractCookingRecipe> type = recipe.getClass();
        if (type != SmeltingRecipe.class && type != SmokingRecipe.class && type != BlastingRecipe.class
                || recipe.cookingTime() < 0) {
            return null;
        }

        ItemStack result = recipe.assemble(new SingleRecipeInput(input));
        HeldStack held = this.identities.hold(result);
        boolean fillsBucket = input.is(Items.WET_SPONGE);
        // A data pack could make water burn. A filled bucket is taken for one that doesn't.
        if (held == null || fillsBucket && new ItemStack(Items.WATER_BUCKET).has(DataComponents.COOKING_FUEL)) {
            return null;
        }
        return new FurnaceRecipe(held, recipe.cookingTime(),
                Math.min(furnace.getMaxStackSize(), result.getMaxStackSize()), fillsBucket);
    }

    /** Null if only vanilla can tell how it burns or what it leaves. */
    private @Nullable FurnaceFuel findFuel(LiveFurnaceAccess furnace, HeldStack held) {
        ItemStack stack = held.toItemStack();
        CookingFuel burning = stack.get(DataComponents.COOKING_FUEL);
        if (burning == null) {
            return inert(held.item(), this.fillBucket(stack));
        }
        // A mod's item can leave something that depends on the stack.
        if (!BuiltInRegistries.ITEM.getKey(stack.getItem()).getNamespace().equals(Identifier.DEFAULT_NAMESPACE)
                || !this.isFixed(burning.burnTime()) || !this.isFixed(burning.speedMultiplier())) {
            return null;
        }

        int burnTime = furnace.vanadium$burnTime(this.level, stack);
        float speed = furnace.vanadium$fuelSpeed(this.level, stack);
        if (burnTime < 0 || Float.isNaN(speed)) {
            return null;
        }

        FurnaceFuel leftover = null;
        ItemStackTemplate remainder = stack.getItem().getCraftingRemainder();
        if (remainder != null) {
            ItemStack left = remainder.create();
            // With more than one of the fuel vanilla drops what each leaves beside the furnace.
            if (held.count() > 1 || left.getCount() != 1 || left.has(DataComponents.COOKING_FUEL)) {
                return null;
            }
            leftover = inert(this.identityOf(left), this.fillBucket(left));
        }
        return new FurnaceFuel(held.item(), burnTime, speed, leftover, this.fillBucket(stack));
    }

    /** As vanilla takes an item without {@link CookingFuel}. */
    private static FurnaceFuel inert(ItemIdentity item, @Nullable FurnaceFuel filled) {
        return new FurnaceFuel(item, 0, 1.0F, null, filled);
    }

    private ItemIdentity identityOf(ItemStack stack) {
        HeldStack held = this.identities.hold(stack);
        if (held == null) {
            throw new IllegalArgumentException("an empty stack has no identity");
        }
        return held.item();
    }

    /** What a wet sponge makes of the stack, or null if it is no empty bucket. */
    private @Nullable FurnaceFuel fillBucket(ItemStack stack) {
        return stack.is(Items.BUCKET) ? inert(this.identityOf(new ItemStack(Items.WATER_BUCKET)), null) : null;
    }

    private HolderLookup.Provider lookup() {
        return this.level.getServer().reloadableRegistries().lookup();
    }

    private boolean isFixed(ResolvableInt number) {
        return switch (number) {
            case ResolvableInt.Constant _ -> true;
            case ResolvableInt.Reference reference ->
                    this.lookup().lookupOrThrow(Registries.CONTEXT_INT_PROVIDER).get(reference.key())
                            .map(provider -> isFixed(provider.value())).orElse(false);
        };
    }

    private boolean isFixed(ResolvableFloat number) {
        return switch (number) {
            case ResolvableFloat.Constant _ -> true;
            case ResolvableFloat.Reference reference ->
                    this.lookup().lookupOrThrow(Registries.CONTEXT_FLOAT_PROVIDER).get(reference.key())
                            .map(provider -> isFixed(provider.value())).orElse(false);
        };
    }

    /** Whether it is made of what vanilla's fuels are made of. Others can be random, or follow a score or the time. */
    private static boolean isFixed(ContextIntProvider provider) {
        return switch (provider) {
            case ConstantValue _ -> true;
            case ConditionalValue choice ->
                    isFixed(choice.condition()) && isFixed(choice.onTrue().value())
                            && isFixed(choice.onFalse().value());
            case Quotient quotient -> isFixed(quotient.left().value()) && isFixed(quotient.right().value());
            default -> false;
        };
    }

    /** The same. Its classes have the names of those for whole numbers, so they can't be imported as well. */
    private static boolean isFixed(ContextFloatProvider provider) {
        return switch (provider) {
            case net.minecraft.world.level.storage.loot.providers.number.floats.ConstantValue _ -> true;
            case net.minecraft.world.level.storage.loot.providers.number.floats.ConditionalValue choice ->
                    isFixed(choice.condition()) && isFixed(choice.onTrue().value())
                            && isFixed(choice.onFalse().value());
            default -> false;
        };
    }

    /** Only the kind of block: its properties change when the fire is lit, and its contents all the time. */
    private static boolean isFixed(Holder<LootItemCondition> condition) {
        return condition.value() instanceof MatchBlock match && match.predicate().properties().isEmpty()
                && !match.predicate().willMatchBlockEntity();
    }

    @Override
    public void showFire(FurnaceAccess live, boolean lit) {
        AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) live;
        this.level.setBlockAndUpdate(furnace.getBlockPos(),
                furnace.getBlockState().setValue(AbstractFurnaceBlock.LIT, lit));
    }

    /** What {@code setChanged} does, which would also touch the furnace. */
    @Override
    public void noteChange(FurnaceAccess live) {
        AbstractFurnaceBlockEntity furnace = (AbstractFurnaceBlockEntity) live;
        BlockPos pos = furnace.getBlockPos();
        BlockState state = furnace.getBlockState();
        this.level.blockEntityChanged(pos);
        this.level.updateNeighbourForOutputSignal(pos, state.getBlock());
    }
}
