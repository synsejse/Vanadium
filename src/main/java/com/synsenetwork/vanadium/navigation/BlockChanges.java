package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;

/**
 * Where collision shapes changed in one level, for mobs that are on their way somewhere. Vanilla has each changed block
 * ask every walking mob whether its path is affected, which froze a crowded server for seconds during {@code /fill} and
 * TNT. Here a change is one write, and each mob looks once per tick, in its own tick, at what changed since it last
 * looked. So it reacts one tick later than in vanilla at most, and nothing but the mob itself touches its navigation.
 *
 * <p>Any thread {@link #note}s changes. The server thread {@link #publish}es them before an entity wave, which then
 * reads them. The last {@link #KEPT} publications stay, for mobs whose tick had to wait.
 */
public final class BlockChanges {
    /** A power of two: three seconds of a world in which something changes in every tick. */
    private static final int KEPT = 64;

    /**
     * The changed blocks of each section, by its key. One box for all of them makes a mob look at a path once too
     * often, never too rarely.
     */
    private final ConcurrentLongObjectMap<BoundingBox> noted = new ConcurrentLongObjectMap<>();

    /** Written by the server thread between waves, as is the next. */
    private final BoundingBox[][] published = new BoundingBox[KEPT][0];
    private int latest;

    /** Any thread. */
    public void note(BlockPos pos) {
        long section = SectionPos.asLong(pos);
        BoundingBox known = this.noted.get(section);
        if (known != null && known.isInside(pos)) {
            return;
        }

        this.noted.compute(section, (_, box) ->
                box == null ? new BoundingBox(pos) : BoundingBox.encapsulating(box, new BoundingBox(pos)));
    }

    public void publish() {
        if (this.noted.isEmpty()) {
            return;
        }

        this.latest++;
        this.published[this.latest & (KEPT - 1)] = this.noted.values().toArray(new BoundingBox[0]);
        this.noted.clear();
    }

    /** The number of the last publication. One without changes does not count. */
    public int latest() {
        return this.latest;
    }

    /**
     * Whether a change published after number {@code seen} is closer to a point than {@code distance}, measured to the
     * block's center as in vanilla. True as well when more were published than are kept, since nobody knows then.
     */
    public boolean nearSince(int seen, double x, double y, double z, double distance) {
        if (this.latest - seen > KEPT) {
            return true;
        }

        for (int number = seen + 1; number <= this.latest; number++) {
            for (BoundingBox box : this.published[number & (KEPT - 1)]) {
                double dx = outside(x, box.minX(), box.maxX());
                double dy = outside(y, box.minY(), box.maxY());
                double dz = outside(z, box.minZ(), box.maxZ());
                if (dx * dx + dy * dy + dz * dz < distance * distance) {
                    return true;
                }
            }
        }
        return false;
    }

    /** How far {@code value} lies outside the block centers from {@code min} to {@code max}. */
    private static double outside(double value, int min, int max) {
        return Math.max(Math.max(min + 0.5 - value, value - (max + 0.5)), 0);
    }
}
