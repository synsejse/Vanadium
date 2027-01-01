package com.synsenetwork.vanadium.machine;

import net.minecraft.world.SimpleContainer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;

/** Vanilla's hopper, as far as the mirrors know it. */
final class TestHopper extends SimpleContainer implements HopperAccess {
    private int cooldown;
    private long tickedGameTime;

    TestHopper(int dirt) {
        super(5);
        if (dirt > 0) {
            this.setItem(0, new ItemStack(Items.DIRT, dirt));
        }
    }

    @Override
    public int vanadium$cooldown() {
        return this.cooldown;
    }

    @Override
    public void vanadium$setCooldown(int ticks) {
        this.cooldown = ticks;
    }

    @Override
    public long vanadium$tickedGameTime() {
        return this.tickedGameTime;
    }

    @Override
    public void vanadium$setTickedGameTime(long gameTime) {
        this.tickedGameTime = gameTime;
    }
}
