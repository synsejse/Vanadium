package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.collections.ConcurrentLongObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;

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
     * The changed blocks of one section. One box for all of them makes a mob look at a path once too often, never too
     * rarely.
     */
    private static final class Box {
        private int minX;
        private int minY;
        private int minZ;
        private int maxX;
        private int maxY;
        private int maxZ;

        private Box(BlockPos pos) {
            this.minX = pos.getX();
            this.minY = pos.getY();
            this.minZ = pos.getZ();
            this.maxX = pos.getX();
            this.maxY = pos.getY();
            this.maxZ = pos.getZ();
        }

        private synchronized void include(BlockPos pos) {
            this.minX = Math.min(this.minX, pos.getX());
            this.minY = Math.min(this.minY, pos.getY());
            this.minZ = Math.min(this.minZ, pos.getZ());
            this.maxX = Math.max(this.maxX, pos.getX());
            this.maxY = Math.max(this.maxY, pos.getY());
            this.maxZ = Math.max(this.maxZ, pos.getZ());
        }

        private double distanceSquared(double x, double y, double z) {
            double dx = outside(x, this.minX, this.maxX);
            double dy = outside(y, this.minY, this.maxY);
            double dz = outside(z, this.minZ, this.maxZ);
            return dx * dx + dy * dy + dz * dz;
        }

        /** How far {@code value} lies outside the block centers from {@code min} to {@code max}. */
        private static double outside(double value, int min, int max) {
            return Math.max(Math.max(min + 0.5 - value, value - (max + 0.5)), 0);
        }
    }

    /** By section key. */
    private final ConcurrentLongObjectMap<Box> noted = new ConcurrentLongObjectMap<>();

    /** Written by the server thread between waves, as is the next. */
    private final Box[][] published = new Box[KEPT][0];
    private int latest;

    /** Any thread. */
    public void note(BlockPos pos) {
        long section = SectionPos.asLong(pos);
        Box box = this.noted.get(section);
        if (box == null) {
            box = this.noted.putIfAbsent(section, new Box(pos));
        }
        if (box != null) {
            box.include(pos);
        }
    }

    public void publish() {
        if (this.noted.isEmpty()) {
            return;
        }

        this.latest++;
        this.published[this.latest & (KEPT - 1)] = this.noted.values().toArray(new Box[0]);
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
            for (Box box : this.published[number & (KEPT - 1)]) {
                if (box.distanceSquared(x, y, z) < distance * distance) {
                    return true;
                }
            }
        }
        return false;
    }
}
