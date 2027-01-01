package com.synsenetwork.vanadium.mob;

import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a shared search leaves out no cat which a creeper's own search would find. The cats are boxes here. */
final class NearbyCatsTest {
    private static final long SEED = 20_270_101;
    private static final int CREEPERS = 2000;
    private static final int CATS = 200;

    /** Around the origin, in blocks, so that there are cubes with negative coordinates. */
    private static final double AREA = 24.0;

    private final List<AABB> boxes = new ArrayList<>();
    private final NearbyCats<AABB> cats = new NearbyCats<>(this::search);
    private int searches;

    private List<AABB> search(AABB area) {
        this.searches++;
        return this.touching(area);
    }

    private List<AABB> touching(AABB area) {
        return this.boxes.stream().filter(box -> box.intersects(area)).toList();
    }

    private static AABB box(double x, double y, double z, double width, double height) {
        return new AABB(x - width / 2, y, z - width / 2, x + width / 2, y + height, z + width / 2);
    }

    /** As large as a mob with turns can be, which sticks out of its cube the furthest. */
    private static AABB creeper(double x, double y, double z) {
        return box(x, y, z, MobCells.MAX_WIDTH, MobCells.MAX_HEIGHT);
    }

    @Test
    void everyCatInReachIsFound() {
        SplittableRandom random = new SplittableRandom(SEED);
        for (int i = 0; i < CATS; i++) {
            this.boxes.add(box(random.nextDouble(-AREA, AREA), random.nextDouble(-AREA, AREA),
                    random.nextDouble(-AREA, AREA), 0.6, 0.7));
        }

        int inReach = 0;
        for (int i = 0; i < CREEPERS; i++) {
            AABB creeper = creeper(random.nextDouble(-AREA, AREA), random.nextDouble(-AREA, AREA),
                    random.nextDouble(-AREA, AREA));
            List<AABB> own = this.touching(
                    creeper.inflate(NearbyCats.REACH, NearbyCats.VERTICAL_REACH, NearbyCats.REACH));
            inReach += own.size();
            assertTrue(this.cats.around(creeper).containsAll(own), () -> "a cat near " + creeper + " is missing");
        }
        assertTrue(inReach > 0, "no cat was ever in reach");
    }

    @Test
    void creepersInACubeShareASearch() {
        this.cats.around(creeper(-0.5, 0.0, -0.5));
        this.cats.around(creeper(-7.5, 7.5, -7.5));
        assertEquals(1, this.searches);

        this.cats.around(creeper(0.5, 0.0, -0.5));
        assertEquals(2, this.searches);
    }

    @Test
    void aCatThatComesCountsFromTheNextTickOn() {
        AABB creeper = creeper(-0.5, 0.0, -0.5);
        assertTrue(this.cats.around(creeper).isEmpty());

        AABB cat = box(-3.5, 0.0, -0.5, 0.6, 0.7);
        this.boxes.add(cat);
        assertTrue(this.cats.around(creeper).isEmpty());
        this.cats.clear();
        assertEquals(List.of(cat), this.cats.around(creeper));
    }
}
