package com.synsenetwork.vanadium.entity;

import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;
import org.junit.jupiter.api.Test;

import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class LineOfSightFastPathTest {
    @Test
    void clipsFullCubeMatchesVanillaShapesBlockClip() {
        SplittableRandom random = new SplittableRandom(2632);
        int hits = 0;
        int misses = 0;
        VoxelShape cube = Shapes.block();
        for (int sample = 0; sample < 3000; sample++) {
            int x = random.nextInt(-16, 17);
            int y = random.nextInt(-16, 17);
            int z = random.nextInt(-16, 17);
            Vec3 from = switch (sample % 5) {
                // Start strictly inside the cube.
                case 0 -> pointNear(random, x, y, z, 0.05, 0.95);
                // Start directly on a face or edge.
                case 1 -> new Vec3(x + random.nextInt(2), y + random.nextDouble(-0.5, 1.5),
                        z + random.nextDouble(-0.5, 1.5));
                default -> pointNear(random, x, y, z, -2.5, 3.5);
            };
            Vec3 to = pointNear(random, x, y, z, -2.5, 3.5);
            double dx = to.x - from.x;
            double dy = to.y - from.y;
            double dz = to.z - from.z;
            if (dx * dx + dy * dy + dz * dz < 1.0E-7) {
                continue;
            }

            boolean expected = cube.clip(from, to, new BlockPos(x, y, z)) != null;
            boolean actual = LineOfSightFastPath.clipsFullCube(x, y, z, from.x, from.y, from.z, dx, dy, dz);
            assertEquals(expected, actual,
                    "clipsFullCube mismatch at (" + x + "," + y + "," + z + ") from=" + from + " to=" + to);
            if (expected) {
                hits++;
            } else {
                misses++;
            }
        }
        assertTrue(hits > 200 && misses > 200,
                "test must cover both hits (" + hits + ") and misses (" + misses + ")");
    }

    /** A point that lies, on each axis, from {@code least} to {@code most} away from the block's lower corner. */
    private static Vec3 pointNear(SplittableRandom random, int x, int y, int z, double least, double most) {
        return new Vec3(x + random.nextDouble(least, most), y + random.nextDouble(least, most),
                z + random.nextDouble(least, most));
    }
}
