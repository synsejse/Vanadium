package com.synsenetwork.vanadium.entity;

import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.Optional;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class InsideBlockFastPathTest {
    @Test
    void clipUnitBoxMatchesVanillaAabbClip() {
        SplittableRandom random = new SplittableRandom(263);
        int hits = 0;
        int misses = 0;
        for (int i = 0; i < 2000; i++) {
            int x = random.nextInt(-20, 21);
            int y = random.nextInt(-20, 21);
            int z = random.nextInt(-20, 21);
            Vec3 start = pointNear(random, x, y, z);
            Vec3 end = pointNear(random, x, y, z);
            String where = "at (" + x + "," + y + "," + z + ") from " + start + " to " + end;
            Optional<Vec3> expected = AABB.clip(x, y, z, x + 1, y + 1, z + 1, start, end);
            double t = InsideBlockFastPath.clipUnitBox(x, y, z, start.x, start.y, start.z,
                    end.x - start.x, end.y - start.y, end.z - start.z);
            if (expected.isEmpty()) {
                assertTrue(Double.isNaN(t), "expected miss " + where + ", got t=" + t);
                misses++;
                continue;
            }

            assertFalse(Double.isNaN(t), "expected hit " + where);
            Vec3 actual = new Vec3(start.x + t * (end.x - start.x), start.y + t * (end.y - start.y),
                    start.z + t * (end.z - start.z));
            assertEquals(expected.get(), actual, "hit point mismatch " + where);
            hits++;
        }
        assertTrue(hits > 100 && misses > 100,
                "test must cover both hits (" + hits + ") and misses (" + misses + ")");
    }

    private static Vec3 pointNear(SplittableRandom random, int x, int y, int z) {
        return new Vec3(x + random.nextDouble(-2, 3), y + random.nextDouble(-2, 3), z + random.nextDouble(-2, 3));
    }
}
