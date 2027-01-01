package com.synsenetwork.vanadium.generation;

import com.mojang.serialization.MapCodec;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.Interval;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.NoiseGeneratorSettings;
import net.minecraft.world.level.levelgen.NoiseRouter;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityBuffer;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctionCompiler;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunctions;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityVolume;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.densityfunction.generator.ConstantFunction;
import net.minecraft.world.level.levelgen.densityfunction.op.BinaryFunction;
import net.minecraft.world.level.levelgen.synth.Noise;
import net.minecraft.world.level.levelgen.synth.NormalNoise;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.lang.reflect.RecordComponent;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Minecraft's classes are as vanilla has them here. Whether the mixins lead to this class is for the live suite. */
@Timeout(120)
final class DensityCompilerTest {
    private static final Duration LIMIT = Duration.ofSeconds(90);
    private static final long SEED = 4711;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** What a function does while it is compiled, before it has its sampler. */
    private static final class Steps implements DensityFunction.CompileContext {
        /** By the noise. The others do nothing. */
        private final Map<Holder<NormalNoise>, Runnable> steps;

        Steps(Map<Holder<NormalNoise>, Runnable> steps) {
            this.steps = steps;
        }

        @Override
        public Noise createNoiseSampler(Holder<NormalNoise> parameters) {
            this.steps.getOrDefault(parameters, () -> { }).run();
            return parameters.value().create(new LegacyRandomSource(SEED));
        }

        @Override
        public RandomSource createRandom(Identifier seed) {
            throw new AssertionError("no function here asks for it");
        }

        @Override
        @SuppressWarnings("deprecation")
        public RandomSource createEndIslandRandom() {
            throw new AssertionError("no function here asks for it");
        }
    }

    /** The input of a cache. Runs something once when a map asks for its hash after it was compiled. */
    private static final class HashedInput implements DensityFunction {
        private final Runnable atHash;
        private boolean compiled;

        HashedInput(Runnable atHash) {
            this.atHash = atHash;
        }

        @Override
        public int hashCode() {
            if (this.compiled) {
                this.compiled = false;
                this.atHash.run();
            }
            return 1;
        }

        @Override
        public boolean equals(Object other) {
            return this == other;
        }

        @Override
        public DensitySampler compileSampler(DensityFunction.CompileContext context) {
            this.compiled = true;
            return new ConstantFunction.Sampler(1);
        }

        @Override
        public DensityFunction rewriteChildren(DfRewriteRule rule) {
            return this;
        }

        @Override
        public Interval range() {
            return Interval.ofExact(1);
        }

        @Override
        public @DensityFunction.Axes int domainAxes() {
            return DensityFunction.ALL_AXES;
        }

        @Override
        public MapCodec<HashedInput> codec() {
            throw new UnsupportedOperationException();
        }
    }

    private static Holder<NormalNoise> noise(int octave) {
        return Holder.direct(NormalNoise.builder().setBaseOctave(octave).build());
    }

    private static DensityFunction cached(Holder<NormalNoise> noise) {
        return DensityFunctions.cache(DensityFunctions.noise(noise));
    }

    private static CachingDensitySampler cache(DensitySampler sampler) {
        return assertInstanceOf(CachingDensitySampler.class, sampler);
    }

    /** Both are within the compiler when they meet, which a lock around it would never let happen. */
    @Test
    void differentCachesCompiledTogetherHaveDifferentNumbers() {
        CyclicBarrier compiling = new CyclicBarrier(2);
        DensityCompiler compiler = new DensityCompiler(new Steps(Map.of(
                noise(-1), () -> Threads.await(compiling), noise(-2), () -> Threads.await(compiling))));

        int[] ids = new int[2];
        Threads.runTogether(2, LIMIT, index -> ids[index] = cache(compiler.sampler(cached(noise(-1 - index)))).id());
        assertEquals(Set.of(0, 1), Set.of(ids[0], ids[1]));
    }

    /**
     * Two threads compile different functions that contain the same cache. Both miss it. Were it to have two numbers,
     * or its number go to another cache as well, a chunk's context would mix up their values.
     */
    @Test
    void aNestedCacheMissedByTwoFunctionsIsShared() {
        CyclicBarrier compiling = new CyclicBarrier(2);
        Holder<NormalNoise> shared = noise(-1);
        DensityCompiler compiler = new DensityCompiler(new Steps(Map.of(shared, () -> Threads.await(compiling))));

        CachingDensitySampler[] outer = new CachingDensitySampler[2];
        Threads.runTogether(2, LIMIT, index -> outer[index] = cache(compiler.sampler(
                DensityFunctions.cache(cached(shared).add(cached(noise(-2 - index)))))));

        BinaryFunction.AddSampler first = assertInstanceOf(BinaryFunction.AddSampler.class, outer[0].input());
        BinaryFunction.AddSampler second = assertInstanceOf(BinaryFunction.AddSampler.class, outer[1].input());
        assertSame(first.left(), second.left());
        assertEquals(Set.of(0, 1, 2, 3, 4), Set.of(cache(first.left()).id(), cache(first.right()).id(),
                cache(second.right()).id(), outer[0].id(), outer[1].id()));
    }

    @Test
    void theSameFunctionCompiledTwiceHasOneSampler() {
        CyclicBarrier compiling = new CyclicBarrier(2);
        DensityCompiler compiler = new DensityCompiler(new Steps(Map.of(noise(-1), () -> Threads.await(compiling))));

        DensitySampler[] samplers = new DensitySampler[2];
        Threads.runTogether(2, LIMIT, index -> samplers[index] = compiler.sampler(cached(noise(-1))));
        assertSame(samplers[0], samplers[1]);
        assertSame(samplers[0], compiler.sampler(cached(noise(-1))));
    }

    /** Another cache is published after this one has looked for a free number and before it takes it. */
    @Test
    void aNumberTakenMeanwhileIsNotUsedAgain() {
        AtomicReference<DensityCompiler> compiler = new AtomicReference<>();
        AtomicReference<CachingDensitySampler> other = new AtomicReference<>();
        DensityFunction input = new HashedInput(() -> other.set(cache(compiler.get().sampler(cached(noise(-1))))));
        compiler.set(new DensityCompiler(new Steps(Map.of())));

        CachingDensitySampler late = cache(compiler.get().sampler(DensityFunctions.cache(input)));
        assertEquals(0, other.get().id());
        assertEquals(1, late.id());
    }

    /** One compiles for as long as the others take for a function that is there and one that isn't. */
    @Test
    void nobodyWaitsForACompilation() {
        AtomicReference<DensityCompiler> compiler = new AtomicReference<>();
        compiler.set(new DensityCompiler(new Steps(Map.of(noise(-1), () -> Threads.runTogether(2, LIMIT, index ->
                compiler.get().sampler(cached(noise(-2 - index))))))));
        DensitySampler known = compiler.get().sampler(cached(noise(-2)));

        compiler.get().sampler(cached(noise(-1)));
        assertSame(known, compiler.get().sampler(cached(noise(-2))));
    }

    @Test
    void aFunctionThatFailsIsCompiledAgain() {
        AtomicReference<Runnable> step = new AtomicReference<>(() -> {
            throw new IllegalStateException("no noise");
        });
        DensityCompiler compiler = new DensityCompiler(new Steps(Map.of(noise(-1), () -> step.get().run())));
        DensityFunction function = DensityFunctions.cache(cached(noise(-2)).add(cached(noise(-1))));
        assertThrows(IllegalStateException.class, () -> compiler.sampler(function));

        step.set(() -> { });
        assertEquals(2, cache(compiler.sampler(function)).id());
    }

    /**
     * All of vanilla's functions, compiled by several threads in different orders, against vanilla's own compiler with
     * the same seed. Each thread samples them with one context, as a chunk does, so a number used twice would show.
     */
    @ParameterizedTest
    @ValueSource(strings = {"overworld", "nether", "end"})
    void samplesAreVanillas(String name) {
        HolderLookup.Provider registries = VanillaRegistries.createWorldLookup();
        NoiseGeneratorSettings settings = registries.lookupOrThrow(Registries.NOISE_SETTINGS).getOrThrow(
                ResourceKey.create(Registries.NOISE_SETTINGS, Identifier.withDefaultNamespace(name))).value();
        List<DensityFunction> functions = functions(registries, settings.noiseRouter());

        RandomState vanilla = RandomState.create(registries.lookupOrThrow(Registries.NOISE), SEED, settings);
        DensityFunctionCompiler reference = Reflection.get(
                Reflection.field(RandomState.class, "densityFunctionCompiler"), vanilla);
        DensityCompiler compiler = new DensityCompiler(Reflection.get(
                Reflection.field(DensityFunctionCompiler.class, "context"), reference));

        int threads = 4;
        float[][][] samples = new float[threads][functions.size()][];
        DensitySampler[][] samplers = new DensitySampler[threads][functions.size()];
        Threads.runTogether(threads, LIMIT, index -> {
            SamplerContext context = SamplerContext.builder().enableCaches().build();
            for (int i = 0; i < functions.size(); i++) {
                int next = (i + index * functions.size() / threads) % functions.size();
                samplers[index][next] = compiler.sampler(functions.get(next));
                samples[index][next] = sample(samplers[index][next], context);
            }
        });

        SamplerContext context = SamplerContext.builder().enableCaches().build();
        for (int i = 0; i < functions.size(); i++) {
            DensitySampler expected = reference.getSampler(functions.get(i));
            assertNotSame(expected, samplers[0][i]);
            float[] values = sample(expected, context);
            for (int thread = 0; thread < threads; thread++) {
                assertSame(samplers[0][i], samplers[thread][i]);
                assertArrayEquals(values, samples[thread][i], 0, functions.get(i)::toString);
            }
        }

        // No number is left unused, for which each chunk would hold an empty cell.
        int vanillaCaches = Reflection.get(Reflection.field(DensityFunctionCompiler.class, "nextCacheId"), reference);
        AtomicReference<Map<?, ?>> caches = Reflection.get(Reflection.field(DensityCompiler.class, "caches"), compiler);
        assertTrue(vanillaCaches > 0);
        assertEquals(vanillaCaches, caches.get().size());
    }

    private static List<DensityFunction> functions(HolderLookup.Provider registries, NoiseRouter router) {
        List<DensityFunction> functions = new ArrayList<>();
        for (RecordComponent component : NoiseRouter.class.getRecordComponents()) {
            if (component.getType() == DensityFunction.class) {
                functions.add(Reflection.call(component.getAccessor(), router));
            }
        }
        assertFalse(functions.isEmpty());

        registries.lookupOrThrow(Registries.DENSITY_FUNCTION).listElements()
                .forEach(holder -> functions.add(holder.value()));
        return functions;
    }

    /** A volume and single blocks within and outside it, on both sides of zero. */
    private static float[] sample(DensitySampler sampler, SamplerContext context) {
        DensityVolume volume = new DensityVolume(8, 16, 8, -4, -8, -4);
        DensityBuffer buffer = DensityBuffer.createUnpooled(volume.size());
        sampler.sampleVolume(context, buffer, volume);

        int points = 32;
        float[] samples = new float[volume.size() + points];
        for (int i = 0; i < volume.size(); i++) {
            samples[i] = buffer.get(i);
        }
        for (int i = 0; i < points; i++) {
            samples[volume.size() + i] = sampler.sampleValue(context, 37 * i - 500, 11 * i - 64, 300 - 23 * i);
        }
        return samples;
    }
}
