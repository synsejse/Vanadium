package com.synsenetwork.vanadium.mixin;

import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;

/**
 * Vanilla draws the positions of random ticks from a number in the level, {@code randValue}, and moves it on with each.
 * Every parallel chunk tick would do so, losing steps and drawing the same positions in several chunks. Nobody relies
 * on that sequence, so each thread takes its own random numbers.
 *
 * <p>This is a marker: {@code VanadiumMixinPlugin} rewrites every access in these classes, including Lithium's
 * random-tick code, after every mixin has been applied.
 */
@Mixin(value = {Level.class, ServerLevel.class}, priority = 2000)
public abstract class RandValueMixin {
}
