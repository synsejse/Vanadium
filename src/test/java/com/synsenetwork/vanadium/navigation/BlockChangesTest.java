package com.synsenetwork.vanadium.navigation;

import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class BlockChangesTest {
    private final SplittableRandom random = new SplittableRandom(7);

    @Test
    void oneChangeIsNearExactlyWhenVanillaSaysSo() {
        for (int i = 0; i < 20_000; i++) {
            BlockChanges changes = new BlockChanges();
            BlockPos pos = this.position(40);
            changes.note(pos);
            changes.publish();
            Vec3 point = Vec3.atCenterOf(pos).add(this.random.nextDouble(-20, 20), this.random.nextDouble(-20, 20),
                    this.random.nextDouble(-20, 20));
            double distance = this.random.nextInt(1, 32);
            assertEquals(pos.closerToCenterThan(point, distance), near(changes, point, distance),
                    () -> pos + " from " + point + " within " + distance);
        }
    }

    private BlockPos position(int range) {
        return new BlockPos(this.random.nextInt(-range, range), this.random.nextInt(-64, 320),
                this.random.nextInt(-range, range));
    }

    /** Whether the last publication has a change there. */
    private static boolean near(BlockChanges changes, Vec3 point, double distance) {
        return changes.nearSince(changes.latest() - 1, point.x, point.y, point.z, distance);
    }

    @Test
    void ofManyChangesNoneIsMissedAndFarOnesStayFar() {
        for (int i = 0; i < 200; i++) {
            BlockChanges changes = new BlockChanges();
            List<BlockPos> positions = this.positions(64, 64);
            positions.forEach(changes::note);
            changes.publish();
            for (int j = 0; j < 50; j++) {
                Vec3 point = new Vec3(this.random.nextDouble(-80, 80), this.random.nextDouble(-64, 320),
                        this.random.nextDouble(-80, 80));
                double distance = this.random.nextInt(1, 32);
                if (positions.stream().anyMatch(pos -> pos.closerToCenterThan(point, distance))) {
                    assertTrue(near(changes, point, distance), () -> "missed near " + point);
                }
            }
            assertFalse(near(changes, new Vec3(500, 70, 0), 64));
        }
    }

    private List<BlockPos> positions(int count, int range) {
        List<BlockPos> positions = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            positions.add(this.position(range));
        }
        return positions;
    }

    @Test
    void whoLooksLateFindsWhatWasPublishedMeanwhileAndNothingElse() {
        BlockChanges changes = new BlockChanges();
        List<BlockPos> places = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            BlockPos pos = new BlockPos(100 * i - 10_000, 70, -17);
            places.add(pos);
            changes.note(pos);
            assertFalse(nearSince(changes, changes.latest(), pos), i + " was seen before it was published");
            changes.publish();
            // Publications without changes are none: whoever misses them misses nothing.
            for (int empty = 0; empty < 3; empty++) {
                changes.publish();
            }
            assertEquals(i + 1, changes.latest());
        }

        for (int missed = 0; missed <= 60; missed++) {
            int seen = places.size() - missed;
            for (int i = 0; i < places.size(); i++) {
                assertEquals(i >= seen, nearSince(changes, seen, places.get(i)),
                        "place " + i + " after " + missed + " missed publications");
            }
        }
        assertTrue(nearSince(changes, 0, new BlockPos(0, 70, 5_000)), "nobody knows what changed in 200 publications");
    }

    private static boolean nearSince(BlockChanges changes, int seen, BlockPos pos) {
        return changes.nearSince(seen, pos.getX() + 0.5, pos.getY() + 0.5, pos.getZ() + 0.5, 1);
    }

    @Test
    void threadsNotingTheSameSectionsLoseNothing() {
        for (int i = 0; i < 50; i++) {
            BlockChanges changes = new BlockChanges();
            List<List<BlockPos>> positions = new ArrayList<>();
            for (int thread = 0; thread < 4; thread++) {
                positions.add(this.positions(500, 24));
            }

            Threads.runTogether(4, Duration.ofSeconds(10), thread -> positions.get(thread).forEach(changes::note));
            changes.publish();
            for (List<BlockPos> own : positions) {
                for (BlockPos pos : own) {
                    assertTrue(near(changes, Vec3.atCenterOf(pos), 0.1), () -> "lost " + pos);
                }
            }
        }
    }
}
