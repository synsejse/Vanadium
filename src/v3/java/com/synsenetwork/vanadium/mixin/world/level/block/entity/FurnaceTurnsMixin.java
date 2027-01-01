package com.synsenetwork.vanadium.mixin.world.level.block.entity;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.furnace.FurnaceTimers;
import com.synsenetwork.vanadium.furnace.LiveFurnaceAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.objects.Reference2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.NonNullList;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.AbstractCookingRecipe;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.item.crafting.RecipeManager;
import net.minecraft.world.item.crafting.SingleRecipeInput;
import net.minecraft.world.level.block.entity.AbstractFurnaceBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Furnaces have turns of their own, which vanilla's tick would do again. A furnace that does nothing isn't ticked at
 * all, so it has to say when somebody changes it.
 */
@Mixin(AbstractFurnaceBlockEntity.class)
public abstract class FurnaceTurnsMixin extends BaseContainerBlockEntity implements LiveFurnaceAccess {
    @Shadow
    protected NonNullList<ItemStack> items;

    @Shadow
    private int litTimeRemaining;

    @Shadow
    private int litTotalTime;

    @Shadow
    private int cookingTimer;

    @Shadow
    private int cookingTotalTime;

    @Shadow
    private float speedMultiplier;

    @Shadow
    @Final
    private Reference2IntOpenHashMap<ResourceKey<Recipe<?>>> recipesUsed;

    @Shadow
    @Final
    private RecipeManager.CachedCheck<SingleRecipeInput, ? extends AbstractCookingRecipe> quickCheck;

    /** False also for a furnace that is new. */
    @Unique
    private boolean vanadium$settled;

    @Unique
    private boolean vanadium$asleep;

    @Unique
    private int vanadium$refusedVersion;

    protected FurnaceTurnsMixin(BlockEntityType<?> type, BlockPos worldPosition, BlockState blockState) {
        super(type, worldPosition, blockState);
    }

    @Shadow
    protected abstract int getBurnDuration(ServerLevel level, ItemStack fuelItem);

    @Shadow
    protected abstract float getSpeedMultiplier(ServerLevel level, ItemStack fuelItem);

    @WrapMethod(method = "serverTick")
    private static void vanadium$tickFurnace(ServerLevel level, BlockPos pos, BlockState state,
                                             AbstractFurnaceBlockEntity entity, Operation<Void> original) {
        WorldSimulation simulation = WorldSimulation.of(level);
        if (simulation == null || !simulation.furnaces().tick(pos, entity)) {
            original.call(level, pos, state, entity);
        }
    }

    /** Vanilla calls {@link #setChanged} only for another ingredient. */
    @WrapMethod(method = "setItem")
    private void vanadium$touchSetItem(int slot, ItemStack itemStack, Operation<Void> original) {
        original.call(slot, itemStack);
        this.vanadium$touch();
    }

    /** Vanilla's furnace inherits this one. Its own tick saves the chunk without it. */
    @Override
    public void setChanged() {
        super.setChanged();
        this.vanadium$touch();
    }

    /** Inherited, too, and says nothing to anyone. */
    @Override
    public ItemStack removeItemNoUpdate(int slot) {
        ItemStack removed = super.removeItemNoUpdate(slot);
        this.vanadium$touch();
        return removed;
    }

    @Override
    public void clearContent() {
        super.clearContent();
        this.vanadium$touch();
    }

    /** When the block is replaced or the chunk goes, before anything else can be at the place. */
    @Override
    public void setRemoved() {
        super.setRemoved();
        if (this.level instanceof ServerLevel serverLevel) {
            WorldSimulation simulation = WorldSimulation.of(serverLevel);
            if (simulation != null) {
                simulation.furnaces().remove((AbstractFurnaceBlockEntity) (Object) this);
            }
        }
    }

    @Override
    public boolean vanadium$isCold() {
        return this.litTimeRemaining == 0 && this.cookingTimer == 0
                && (this.items.get(0).isEmpty() || this.items.get(1).isEmpty());
    }

    @Override
    public ItemStack vanadium$stack(int slot) {
        return this.items.get(slot);
    }

    @Override
    public void vanadium$setStack(int slot, ItemStack stack) {
        this.items.set(slot, stack);
    }

    @Override
    public FurnaceTimers vanadium$timers() {
        return new FurnaceTimers(this.litTimeRemaining, this.litTotalTime, this.cookingTimer, this.cookingTotalTime,
                this.speedMultiplier);
    }

    @Override
    public void vanadium$setTimers(FurnaceTimers timers) {
        this.litTimeRemaining = timers.lit();
        this.litTotalTime = timers.litTotal();
        this.cookingTimer = timers.cooked();
        this.cookingTotalTime = timers.cookTotal();
        this.speedMultiplier = timers.speed();
    }

    @Override
    public void vanadium$count(int lit, int cooked) {
        this.litTimeRemaining = lit;
        this.cookingTimer = cooked;
    }

    @Override
    public void vanadium$addRecipeUses(ResourceKey<Recipe<?>> recipe, int uses) {
        this.recipesUsed.addTo(recipe, uses);
    }

    @Override
    public boolean vanadium$isTouched() {
        return !this.vanadium$settled;
    }

    @Override
    public void vanadium$touch() {
        this.vanadium$settled = false;
        this.vanadium$refusedVersion = 0;
        if (this.vanadium$asleep && this.level instanceof ServerLevel serverLevel) {
            WorldSimulation simulation = WorldSimulation.of(serverLevel);
            if (simulation != null) {
                simulation.furnaces().wake((AbstractFurnaceBlockEntity) (Object) this);
            }
        }
    }

    @Override
    public void vanadium$settle() {
        this.vanadium$settled = true;
    }

    @Override
    public void vanadium$refuse(int version) {
        this.vanadium$refusedVersion = version;
    }

    @Override
    public int vanadium$refusedVersion() {
        return this.vanadium$refusedVersion;
    }

    @Override
    public @Nullable RecipeHolder<? extends AbstractCookingRecipe> vanadium$findRecipe(ServerLevel level,
                                                                                       ItemStack input) {
        return this.quickCheck.getRecipeFor(new SingleRecipeInput(input), level).orElse(null);
    }

    @Override
    public int vanadium$burnTime(ServerLevel level, ItemStack fuel) {
        return this.getBurnDuration(level, fuel);
    }

    @Override
    public float vanadium$fuelSpeed(ServerLevel level, ItemStack fuel) {
        return this.getSpeedMultiplier(level, fuel);
    }

    @Override
    public boolean vanadium$isAsleep() {
        return this.vanadium$asleep;
    }

    @Override
    public void vanadium$setAsleep(boolean asleep) {
        this.vanadium$asleep = asleep;
    }
}
