package com.synsenetwork.vanadium.mixin.world.entity;

import com.synsenetwork.vanadium.orb.OrbAccess;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.player.Player;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/** Vanilla only ages an orb, chooses its player and merges it in its own tick, which turns stand in for. */
@Mixin(ExperienceOrb.class)
public abstract class OrbMotionMixin implements OrbAccess {
    @Shadow
    private int age;

    @Shadow
    private @Nullable Player followingPlayer;

    @Shadow
    private void scanForMerges() {
        throw new AssertionError();
    }

    @Override
    public int vanadium$age() {
        return this.age;
    }

    @Override
    public void vanadium$setAge(int age) {
        this.age = age;
    }

    @Override
    public @Nullable Player vanadium$followedPlayer() {
        return this.followingPlayer;
    }

    @Override
    public void vanadium$follow(@Nullable Player player) {
        this.followingPlayer = player;
    }

    @Override
    public void vanadium$scanForMerges() {
        this.scanForMerges();
    }
}
