package com.synsenetwork.vanadium.mob;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntPredicate;

/**
 * Who is around the mobs with turns, for the server thread. Such mobs leave each other to their turns, so each only has
 * to find the few entities that have none. Mobs in the same cube of {@link #SIZE} blocks share one search per tick
 * instead of each going through the crowd.
 *
 * <p>The search remembers who was there, not where: the caller tests the live entities. One that is added during a
 * tick, or comes from further away than the margin, counts from the next tick on.
 *
 * <p>One per level. Server thread. It knows nothing of levels itself, so that it can be tested without one.
 */
final class Neighbourhoods<T extends EntityAccess> {
    /** How far around its own box a mob may ask for entities, in blocks. */
    static final double REACH = 1.0;

    private static final int SIZE_BITS = 3;
    private static final int SIZE = 1 << SIZE_BITS;

    /**
     * How far around the cube a search goes, in blocks: {@link #REACH}, the part of a mob that sticks out of the cube
     * which has its feet, and half a block for entities that move in the same tick.
     */
    private static final int MARGIN = 2;
    /** The same upwards and downwards, where up to {@link MobCells#MAX_HEIGHT} of a mob sticks out. */
    private static final int VERTICAL_MARGIN = 4;

    /** Of a neighbourhood, along x and z. Each is a block wide. */
    private static final int COLUMNS = SIZE + 2 * MARGIN;

    /** With fewer mobs in a neighbourhood it isn't worth counting them by column. */
    private static final int MIN_COUNTED = 16;

    /** One cube and its surroundings in the current tick. */
    static final class Neighbourhood<T extends EntityAccess> {
        private final List<T> outsiders = new ArrayList<>();

        /** The lowest column, in blocks. */
        private final int originX;
        private final int originZ;

        /** Mobs with turns. */
        private int mobs;

        /** The same by the column that has their middle, at any height, or null if there are only a few. */
        private int @Nullable [] mobsByColumn;

        private Neighbourhood(int originX, int originZ) {
            this.originX = originX;
            this.originZ = originZ;
        }

        /** Those without turns, in the order of the search. By now some may have got turns, moved or gone. */
        List<T> outsiders() {
            return this.outsiders;
        }

        /**
         * At least as many entities as touched the box when the search ran. It can count some that don't, and the mob
         * that asks.
         *
         * @param box of a mob in the cube
         */
        int mostTouching(AABB box) {
            if (this.mobsByColumn == null) {
                return this.mobs + this.outsiders.size();
            }

            double reach = MobCells.MAX_WIDTH / 2.0;
            int lastX = column(box.maxX + reach, this.originX);
            int lastZ = column(box.maxZ + reach, this.originZ);
            int count = this.outsiders.size();
            for (int x = column(box.minX - reach, this.originX); x <= lastX; x++) {
                for (int z = column(box.minZ - reach, this.originZ); z <= lastZ; z++) {
                    count += this.mobsByColumn[x * COLUMNS + z];
                }
            }
            return count;
        }

        /** Called once, with everybody that the search has found. */
        private void add(List<T> found, IntPredicate hasTurns) {
            int @Nullable [] byColumn = found.size() < MIN_COUNTED ? null : new int[COLUMNS * COLUMNS];
            for (int i = 0; i < found.size(); i++) {
                T entity = found.get(i);
                if (!hasTurns.test(entity.getId())) {
                    this.outsiders.add(entity);
                    continue;
                }

                this.mobs++;
                if (byColumn != null) {
                    AABB box = entity.getBoundingBox();
                    byColumn[column(middle(box.minX, box.maxX), this.originX) * COLUMNS
                            + column(middle(box.minZ, box.maxZ), this.originZ)]++;
                }
            }
            this.mobsByColumn = byColumn;
        }

        private static int column(double block, int origin) {
            return Math.clamp(Mth.floor(block) - origin, 0, COLUMNS - 1);
        }
    }

    private final Function<AABB, List<T>> search;
    private final IntPredicate hasTurns;

    /** Those that somebody has asked for in this tick, by the packed position of the cube. */
    private final Long2ObjectOpenHashMap<Neighbourhood<T>> known = new Long2ObjectOpenHashMap<>();

    /**
     * @param search   finds all entities whose boxes intersect one
     * @param hasTurns whether the entity with an id has turns of its own
     */
    Neighbourhoods(Function<AABB, List<T>> search, IntPredicate hasTurns) {
        this.search = search;
        this.hasTurns = hasTurns;
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.known.clear();
    }

    /** @param box where a mob is at this moment, no larger than {@link MobCells#fits} allows */
    Neighbourhood<T> around(AABB box) {
        int x = Mth.floor(middle(box.minX, box.maxX)) >> SIZE_BITS;
        int y = Mth.floor(box.minY) >> SIZE_BITS;
        int z = Mth.floor(middle(box.minZ, box.maxZ)) >> SIZE_BITS;
        long cube = BlockPos.asLong(x, y, z);
        Neighbourhood<T> neighbourhood = this.known.get(cube);
        if (neighbourhood != null) {
            return neighbourhood;
        }

        int minX = x << SIZE_BITS;
        int minY = y << SIZE_BITS;
        int minZ = z << SIZE_BITS;
        AABB searched = new AABB(minX, minY, minZ, minX + SIZE, minY + SIZE, minZ + SIZE)
                .inflate(MARGIN, VERTICAL_MARGIN, MARGIN);
        neighbourhood = new Neighbourhood<>(minX - MARGIN, minZ - MARGIN);
        neighbourhood.add(this.search.apply(searched), this.hasTurns);
        this.known.put(cube, neighbourhood);
        return neighbourhood;
    }

    private static double middle(double min, double max) {
        return (min + max) / 2.0;
    }
}
