package com.synsenetwork.vanadium.mixin.world.level.levelgen;

import com.synsenetwork.vanadium.generation.FirstPublished;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.levelgen.PositionalRandomFactory;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.objectweb.asm.Opcodes;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Redirect;

import java.util.Map;

/**
 * Every chunk looks up its noises and random factories here, and in vanilla may wait for a thread that makes another.
 * What is made, and from which seed, stays vanilla's. The maps are replaced where vanilla assigns them, because its
 * constructor looks up noises before it returns.
 */
@Mixin(RandomState.class)
public abstract class RandomStateMixin {
    @Shadow
    @Final
    @Mutable
    private Map<ResourceKey<NormalNoise>, Noise> noiseInstances;

    @Shadow
    @Final
    @Mutable
    private Map<Identifier, PositionalRandomFactory> positionalRandoms;

    @Redirect(method = "<init>", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/RandomState;noiseInstances:Ljava/util/Map;",
            opcode = Opcodes.PUTFIELD))
    private void vanadium$shareNoises(RandomState state, Map<ResourceKey<NormalNoise>, Noise> vanilla) {
        this.noiseInstances = new FirstPublished<>();
    }

    @Redirect(method = "<init>", at = @At(value = "FIELD",
            target = "Lnet/minecraft/world/level/levelgen/RandomState;positionalRandoms:Ljava/util/Map;",
            opcode = Opcodes.PUTFIELD))
    private void vanadium$shareRandomFactories(RandomState state, Map<Identifier, PositionalRandomFactory> vanilla) {
        this.positionalRandoms = new FirstPublished<>();
    }
}
