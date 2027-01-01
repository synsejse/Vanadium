package com.synsenetwork.vanadium.mixin.world.entity.monster;

import com.synsenetwork.vanadium.mob.CreeperFuseAccess;
import net.minecraft.world.entity.monster.Creeper;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Vanilla counts the fuse in {@code Creeper.tick}, which a creeper with turns of its own doesn't get. A short fall
 * burns some of the fuse, too, and has to come back without giving the creeper to vanilla after each step down.
 */
@Mixin(Creeper.class)
public abstract class CreeperFuseMixin implements CreeperFuseAccess {
    @Shadow
    private int oldSwell;

    @Shadow
    private int swell;

    @Shadow
    private int maxSwell;

    @Shadow
    public abstract int getSwellDir();

    @Shadow
    public abstract boolean isIgnited();

    /** A command can set a fuse of no length, with which vanilla's creeper explodes without being lit. */
    @Override
    public boolean vanadium$isFuseOut() {
        return !this.isIgnited() && this.getSwellDir() <= 0 && this.maxSwell > 0 && this.swell < this.maxSwell;
    }

    @Override
    public void vanadium$coolFuse() {
        this.oldSwell = this.swell;
        this.swell = Math.max(0, this.swell + this.getSwellDir());
    }
}
