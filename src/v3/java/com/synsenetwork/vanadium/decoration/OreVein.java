package com.synsenetwork.vanadium.decoration;

import it.unimi.dsi.fastutil.HashCommon;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.levelgen.SingleThreadedRandomSource;

import java.util.BitSet;

/**
 * The blocks that one ore vein may replace: a row of overlapping balls, as in vanilla's {@code OreFeature}. They follow
 * from the seed alone, so every chunk that the vein reaches works out the same ones and takes those inside itself.
 * Immutable.
 */
final class OreVein {
    /** In blocks to each side. Without more a vein only gets to the chunks next to the one that it starts in. */
    static final int MAX_REACH = 16;

    /** How far the ends of the row may be below the origin. */
    private static final int DROP = 2;

    /** Of a ball: the x, y and z of its centre and its radius, which is negative for one inside another. */
    private static final int BALL_VALUES = 4;

    /** Gets each block once. In block coordinates. */
    @FunctionalInterface
    interface BlockVisitor {
        void visit(int x, int y, int z);
    }

    private final int originX;
    private final int originY;
    private final int originZ;
    private final int size;
    private final long seed;
    private final double[] balls;

    /** @param size how many balls there are */
    OreVein(BlockPos origin, int size, long seed) {
        this.originX = origin.getX();
        this.originY = origin.getY();
        this.originZ = origin.getZ();
        this.size = size;
        this.seed = seed;
        this.balls = new double[size * BALL_VALUES];
        this.lineUpBalls();
        this.dropInnerBalls();
    }

    /** In blocks from the origin to the west, east, north and south. */
    static int reach(int size) {
        return Mth.ceil(size / 8.0F) + maxRadius(size);
    }

    /** In blocks from the origin up and down. */
    static int verticalReach(int size) {
        return DROP + maxRadius(size);
    }

    private static int maxRadius(int size) {
        return Mth.ceil((size / 16.0F * 2.0F + 1.0F) / 2.0F);
    }

    private void lineUpBalls() {
        SingleThreadedRandomSource random = new SingleThreadedRandomSource(this.seed);
        float direction = random.nextFloat() * (float) Math.PI;
        float spread = this.size / 8.0F;
        // Strict, because a chunk next to this one may be generated on another machine later.
        double spreadX = StrictMath.sin(direction) * spread;
        double spreadZ = StrictMath.cos(direction) * spread;
        int startY = this.originY + random.nextInt(DROP + 1) - DROP;
        int endY = this.originY + random.nextInt(DROP + 1) - DROP;

        for (int i = 0; i < this.size; i++) {
            float step = (float) i / this.size;
            double scale = random.nextDouble() * this.size / 16.0;
            int ball = i * BALL_VALUES;
            this.balls[ball] = Mth.lerp(step, this.originX + spreadX, this.originX - spreadX);
            this.balls[ball + 1] = Mth.lerp(step, startY, endY);
            this.balls[ball + 2] = Mth.lerp(step, this.originZ + spreadZ, this.originZ - spreadZ);
            this.balls[ball + 3] = ((Mth.sin((float) Math.PI * step) + 1.0F) * scale + 1.0) / 2.0;
        }
    }

    /** They would only repeat blocks of the larger ones. */
    private void dropInnerBalls() {
        for (int first = 0; first < this.balls.length; first += BALL_VALUES) {
            for (int second = first + BALL_VALUES; second < this.balls.length; second += BALL_VALUES) {
                if (this.balls[first + 3] <= 0.0) {
                    break;
                }
                if (this.balls[second + 3] <= 0.0) {
                    continue;
                }

                double x = this.balls[first] - this.balls[second];
                double y = this.balls[first + 1] - this.balls[second + 1];
                double z = this.balls[first + 2] - this.balls[second + 2];
                double radius = this.balls[first + 3] - this.balls[second + 3];
                if (radius * radius > x * x + y * y + z * z) {
                    this.balls[(radius > 0.0 ? second : first) + 3] = -1.0;
                }
            }
        }
    }

    /** Those of the vein's blocks that are in this box. Both corners belong to it. */
    void forEachIn(int minX, int minY, int minZ, int maxX, int maxY, int maxZ, BlockVisitor visitor) {
        int reach = reach(this.size);
        int verticalReach = verticalReach(this.size);
        int lowX = Math.max(minX, this.originX - reach);
        int lowY = Math.max(minY, this.originY - verticalReach);
        int lowZ = Math.max(minZ, this.originZ - reach);
        int highX = Math.min(maxX, this.originX + reach);
        int highY = Math.min(maxY, this.originY + verticalReach);
        int highZ = Math.min(maxZ, this.originZ + reach);
        if (lowX > highX || lowY > highY || lowZ > highZ) {
            return;
        }

        int sizeY = highY - lowY + 1;
        int sizeZ = highZ - lowZ + 1;
        BitSet visited = new BitSet((highX - lowX + 1) * sizeY * sizeZ);
        for (int ball = 0; ball < this.balls.length; ball += BALL_VALUES) {
            double radius = this.balls[ball + 3];
            if (radius < 0.0) {
                continue;
            }

            double centreX = this.balls[ball];
            double centreY = this.balls[ball + 1];
            double centreZ = this.balls[ball + 2];
            int lastX = Math.min(highX, Mth.floor(centreX + radius));
            int lastY = Math.min(highY, Mth.floor(centreY + radius));
            int lastZ = Math.min(highZ, Mth.floor(centreZ + radius));
            for (int x = Math.max(lowX, Mth.floor(centreX - radius)); x <= lastX; x++) {
                double offsetX = (x + 0.5 - centreX) / radius;
                for (int y = Math.max(lowY, Mth.floor(centreY - radius)); y <= lastY; y++) {
                    double offsetY = (y + 0.5 - centreY) / radius;
                    for (int z = Math.max(lowZ, Mth.floor(centreZ - radius)); z <= lastZ; z++) {
                        double offsetZ = (z + 0.5 - centreZ) / radius;
                        if (offsetX * offsetX + offsetY * offsetY + offsetZ * offsetZ >= 1.0) {
                            continue;
                        }

                        int index = ((x - lowX) * sizeY + y - lowY) * sizeZ + z - lowZ;
                        if (!visited.get(index)) {
                            visited.set(index);
                            visitor.visit(x, y, z);
                        }
                    }
                }
            }
        }
    }

    /** For what is left to chance at one block. It must not depend on which other blocks were asked before. */
    long blockSeed(int x, int y, int z) {
        return HashCommon.mix(this.seed ^ BlockPos.asLong(x, y, z));
    }
}
