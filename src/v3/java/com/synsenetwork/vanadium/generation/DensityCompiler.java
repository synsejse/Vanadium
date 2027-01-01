package com.synsenetwork.vanadium.generation;

import com.mojang.serialization.MapCodec;
import net.minecraft.util.Interval;
import net.minecraft.world.level.levelgen.densityfunction.CachingDensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DensityFunction;
import net.minecraft.world.level.levelgen.densityfunction.DensitySampler;
import net.minecraft.world.level.levelgen.densityfunction.DfRewriteRule;
import net.minecraft.world.level.levelgen.densityfunction.op.CacheFunction;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/**
 * Turns the density functions of one {@code RandomState} into samplers, as vanilla's compiler does, but without its
 * lock: threads that miss the same function compile it side by side. A sampler is immutable and follows from the
 * function and the seed alone, so it doesn't matter whose is kept.
 *
 * <p>Only the numbers of the caches depend on the order. A {@code SamplerContext} keeps the values of a cache under its
 * number, for all samplers that it is used with. So equal inputs share one number, and different ones never do,
 * whichever threads compile them.
 *
 * <p>Holds one sampler for each function that was asked for and one cache for each input, like vanilla: as many as the
 * world's settings and data packs define. Nothing is kept per thread. Any thread.
 */
public final class DensityCompiler {
    private final DensityFunction.CompileContext context;
    private final FirstPublished<DensityFunction, DensitySampler> samplers = new FirstPublished<>();
    private final Function<DensityFunction, DensitySampler> compile = this::compile;

    /**
     * By the input as it was before the optimizer. Each map is replaced as a whole and never changed, so its size is
     * the next free number, and only the thread that publishes the next map gets it.
     */
    private final AtomicReference<Map<DensityFunction, PreparedCache>> caches = new AtomicReference<>(Map.of());

    /** Vanilla's rules in vanilla's order, with our caches. */
    private final DfRewriteRule optimizer = DfRewriteRule.sequence(new DfRewriteRule() {
        @Override
        public DensityFunction rewrite(DensityFunction function) {
            DensityFunction inlined = DfRewriteRule.INLINE_REFERENCE.rewrite(function);
            return inlined instanceof CacheFunction cache ? DensityCompiler.this.prepare(cache.input())
                    : inlined.rewriteChildren(this);
        }
    }, DfRewriteRule.SLICE_UNIFORM_AXES);

    /** @param context gives equal samplers and random sources for equal arguments, on any thread */
    public DensityCompiler(DensityFunction.CompileContext context) {
        this.context = context;
    }

    /** The same sampler each time for equal functions. */
    public DensitySampler sampler(DensityFunction function) {
        return this.samplers.computeIfAbsent(function, this.compile);
    }

    private DensitySampler compile(DensityFunction function) {
        return this.optimizer.rewrite(function).compileSampler(this.context);
    }

    private PreparedCache prepare(DensityFunction input) {
        PreparedCache known = this.caches.get().get(input);
        if (known != null) {
            return known;
        }

        // May prepare the caches within this one, which are published before it.
        DensityFunction optimized = this.optimizer.rewrite(input);
        DensitySampler sampler = optimized.compileSampler(this.context);

        while (true) {
            Map<DensityFunction, PreparedCache> current = this.caches.get();
            PreparedCache first = current.get(input);
            if (first != null) {
                return first;
            }

            PreparedCache prepared = new PreparedCache(optimized.range(), optimized.domainAxes(),
                    new CachingDensitySampler(current.size(), sampler));
            Map<DensityFunction, PreparedCache> next = new HashMap<>(current);
            next.put(input, prepared);
            // Only fails if another thread has published a cache.
            if (this.caches.compareAndSet(current, next)) {
                return prepared;
            }
        }
    }

    /** Stands for a cache in an optimized function. There is one for each input, whose sampler everyone shares. */
    private record PreparedCache(Interval range, @DensityFunction.Axes int domainAxes,
            CachingDensitySampler sampler) implements DensityFunction {
        @Override
        public DensitySampler compileSampler(DensityFunction.CompileContext context) {
            return this.sampler;
        }

        @Override
        public DensityFunction rewriteChildren(DfRewriteRule rule) {
            return this;
        }

        @Override
        public MapCodec<PreparedCache> codec() {
            throw new UnsupportedOperationException("a prepared cache is never saved");
        }
    }
}
