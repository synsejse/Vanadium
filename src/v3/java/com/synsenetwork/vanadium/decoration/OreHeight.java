package com.synsenetwork.vanadium.decoration;

import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.mojang.serialization.MapCodec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.levelgen.VerticalAnchor;
import net.minecraft.world.level.levelgen.WorldGenerationContext;
import net.minecraft.world.level.levelgen.heightproviders.HeightProvider;
import net.minecraft.world.level.levelgen.heightproviders.TrapezoidHeight;
import net.minecraft.world.level.levelgen.heightproviders.UniformHeight;
import net.minecraft.world.level.levelgen.placement.PlacementContext;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * How high the veins of an ore start. {@link UniformHeight} notes in a plain set which ranges it has warned of, and all
 * levels of the server share that set. {@link TrapezoidHeight} warns of an empty range again for each vein. This has
 * the same heights from the same random numbers and only reads. The level's heights come with each call, so that
 * levels may share it. Immutable.
 *
 * @param lowest  the range's lower end, which belongs to it
 * @param highest the range's upper end, which belongs to it
 * @param plateau how many blocks in the middle are equally likely. Towards the ends it gets rarer.
 */
record OreHeight(VerticalAnchor lowest, VerticalAnchor highest, int plateau) implements OreCatalogue.PlacementStep {
    /** The plateau of a range in which all heights are equally likely. */
    private static final int WHOLE_RANGE = Integer.MAX_VALUE;

    /** What vanilla writes for both of its providers, which keep their fields to themselves. */
    private static final Codec<OreHeight> CODEC = RecordCodecBuilder.create(fields -> fields.group(
            VerticalAnchor.CODEC.fieldOf("min_inclusive").forGetter(OreHeight::lowest),
            VerticalAnchor.CODEC.fieldOf("max_inclusive").forGetter(OreHeight::highest),
            Codec.INT.optionalFieldOf("plateau", 0).forGetter(OreHeight::plateau)
    ).apply(fields, OreHeight::new));

    /** Null for another kind of provider, and for a range that no data pack could have. */
    static @Nullable OreHeight of(HeightProvider provider) {
        return switch (provider) {
            case UniformHeight uniform -> {
                OreHeight range = read(UniformHeight.CODEC, uniform);
                yield range == null ? null : new OreHeight(range.lowest, range.highest, WHOLE_RANGE);
            }
            case TrapezoidHeight trapezoid -> read(TrapezoidHeight.CODEC, trapezoid);
            default -> null;
        };
    }

    private static <T extends HeightProvider> @Nullable OreHeight read(MapCodec<T> codec, T provider) {
        return codec.codec().encodeStart(JsonOps.INSTANCE, provider)
                .flatMap(written -> CODEC.parse(JsonOps.INSTANCE, written))
                .result().orElse(null);
    }

    /** Whether the range has no height in a level with these. All veins start at its lower end then. */
    boolean isEmpty(WorldGenerationContext heights) {
        return this.lowest.resolveY(heights) > this.highest.resolveY(heights);
    }

    int sample(RandomSource random, WorldGenerationContext heights) {
        int min = this.lowest.resolveY(heights);
        int max = this.highest.resolveY(heights);
        if (min > max) {
            return min;
        }

        int range = max - min;
        if (this.plateau >= range) {
            return Mth.randomBetweenInclusive(random, min, max);
        }

        int plateauStart = (range - this.plateau) / 2;
        int plateauEnd = range - plateauStart;
        return min + Mth.randomBetweenInclusive(random, 0, plateauEnd)
                + Mth.randomBetweenInclusive(random, 0, plateauStart);
    }

    @Override
    public void modify(PlacementContext context, RandomSource random, BlockPos pos, Consumer<BlockPos> output) {
        output.accept(pos.atY(this.sample(random, context)));
    }
}
