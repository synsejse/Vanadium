package com.synsenetwork.vanadium.mob;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;

import java.util.List;
import java.util.function.Function;

/**
 * Which cats can be near the creepers with turns, for the server thread. Creepers in the same cube of {@link #SIZE}
 * blocks share one search per tick, as hardly any of them ever finds one. {@link Frights} finds the wolves around
 * skeletons in the same way.
 *
 * <p>It remembers who was there, not where: the caller tests the live cats. One that is added during a tick, or comes
 * from further away than the margin, counts from the next tick on.
 *
 * <p>One per level. Server thread. It knows nothing of levels itself, so that it can be tested without one.
 */
final class NearbyCats<T> {
    /** How far around its box a creeper looks for cats, in blocks: sideways, and upwards and downwards. */
    static final double REACH = 6.0;
    static final double VERTICAL_REACH = 3.0;

    private static final int SIZE_BITS = 3;
    private static final int SIZE = 1 << SIZE_BITS;

    /** More than a cat moves in a tick, in blocks. */
    private static final double MARGIN = 0.5;

    private final Function<AABB, List<T>> search;

    /** Those that somebody has asked for in this tick, by the packed position of the cube. */
    private final Long2ObjectOpenHashMap<List<T>> cubes = new Long2ObjectOpenHashMap<>();

    /** @param search finds all cats whose boxes intersect one */
    NearbyCats(Function<AABB, List<T>> search) {
        this.search = search;
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.cubes.clear();
    }

    /**
     * At least the cats in reach of the box.
     *
     * @param box where a creeper is at this moment, no larger than {@link MobCells#fits} allows
     */
    List<T> around(AABB box) {
        int x = Mth.floor((box.minX + box.maxX) / 2.0) >> SIZE_BITS;
        int y = Mth.floor(box.minY) >> SIZE_BITS;
        int z = Mth.floor((box.minZ + box.maxZ) / 2.0) >> SIZE_BITS;
        long cube = BlockPos.asLong(x, y, z);
        List<T> cats = this.cubes.get(cube);
        if (cats != null) {
            return cats;
        }

        int minX = x << SIZE_BITS;
        int minY = y << SIZE_BITS;
        int minZ = z << SIZE_BITS;
        // The cube has the middle of the creeper's underside, and the rest of its box sticks out.
        double sideways = REACH + MobCells.MAX_WIDTH / 2.0 + MARGIN;
        double upwards = VERTICAL_REACH + MobCells.MAX_HEIGHT + MARGIN;
        cats = this.search.apply(new AABB(minX, minY, minZ, minX + SIZE, minY + SIZE, minZ + SIZE)
                .inflate(sideways, upwards, sideways));
        this.cubes.put(cube, cats);
        return cats;
    }
}
