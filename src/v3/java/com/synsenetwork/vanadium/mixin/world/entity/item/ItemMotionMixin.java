package com.synsenetwork.vanadium.mixin.world.entity.item;

import com.synsenetwork.vanadium.drop.ItemMotionAccess;
import net.minecraft.world.entity.item.ItemEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Vanilla only counts an item's age and looks for others to merge with in its own tick, which turns stand in for. */
@Mixin(ItemEntity.class)
public abstract class ItemMotionMixin implements ItemMotionAccess {
    @Shadow
    private int age;

    @Shadow
    private void mergeWithNeighbours() {
        throw new AssertionError();
    }

    @Override
    public void vanadium$setAge(int age) {
        this.age = age;
    }

    @Override
    public void vanadium$mergeWithNeighbours() {
        this.mergeWithNeighbours();
    }
}
