package com.synsenetwork.vanadium.mob;

import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.phys.AABB;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a shared search leaves out nobody whom a search of a mob's own would find. */
final class NeighbourhoodsTest {
    private static final long SEED = 20_270_101;
    private static final int ROUNDS = 40;

    /** Around the origin, in blocks: cubes with negative coordinates are among those that are asked for. */
    private static final double AREA = 14.0;
    private static final double LAYER_HEIGHT = 9.0;

    /** An entity with nothing but an ID and a box. */
    private record Body(int id, AABB box) implements EntityAccess {
        @Override
        public int getId() {
            return this.id;
        }

        @Override
        public UUID getUUID() {
            return new UUID(0, this.id);
        }

        @Override
        public BlockPos blockPosition() {
            return BlockPos.containing(this.box.getCenter());
        }

        @Override
        public AABB getBoundingBox() {
            return this.box;
        }

        @Override
        public void setLevelCallback(EntityInLevelCallback callback) {
        }

        @Override
        public Stream<? extends EntityAccess> getSelfAndPassengers() {
            return Stream.of(this);
        }

        @Override
        public Stream<? extends EntityAccess> getPassengersAndSelf() {
            return Stream.of(this);
        }

        @Override
        public void setRemoved(Entity.RemovalReason reason) {
        }

        @Override
        public boolean isRemoved() {
            return false;
        }

        @Override
        public boolean shouldBeSaved() {
            return false;
        }

        @Override
        public boolean isAlwaysTicking() {
            return false;
        }
    }

    private final List<Body> bodies = new ArrayList<>();
    private final Set<Integer> withTurns = new HashSet<>();
    private final Neighbourhoods<Body> neighbourhoods =
            new Neighbourhoods<>(this::search, id -> this.withTurns.contains(id));
    private int searches;

    private List<Body> search(AABB box) {
        this.searches++;
        return this.touching(box);
    }

    private List<Body> touching(AABB box) {
        return this.bodies.stream().filter(body -> body.box().intersects(box)).toList();
    }

    private Body add(boolean hasTurns, double x, double y, double z, double width, double height) {
        Body body = new Body(this.bodies.size(), new AABB(x - width / 2, y, z - width / 2, x + width / 2,
                y + height, z + width / 2));
        this.bodies.add(body);
        if (hasTurns) {
            this.withTurns.add(body.id());
        }
        return body;
    }

    private Body addMob(double x, double y, double z) {
        return this.add(true, x, y, z, MobCells.MAX_WIDTH, MobCells.MAX_HEIGHT);
    }

    /** From a few mobs, which aren't counted by column, to crowds that are. */
    @Test
    void findsAllThatTouchAMob() {
        SplittableRandom random = new SplittableRandom(SEED);
        for (int round = 0; round < ROUNDS; round++) {
            this.bodies.clear();
            this.withTurns.clear();
            this.neighbourhoods.clear();
            for (int i = 0; i < 10 * (round + 1); i++) {
                boolean hasTurns = random.nextInt(8) != 0;
                double width = hasTurns ? random.nextDouble(0.3, MobCells.MAX_WIDTH) : random.nextDouble(0.1, 5);
                double height = hasTurns ? random.nextDouble(0.3, MobCells.MAX_HEIGHT) : random.nextDouble(0.1, 5);
                this.add(hasTurns, random.nextDouble(-AREA, AREA), random.nextDouble(-LAYER_HEIGHT, LAYER_HEIGHT),
                        random.nextDouble(-AREA, AREA), width, height);
            }

            for (Body mob : this.bodies) {
                if (this.withTurns.contains(mob.id())) {
                    this.checkNeighbours(mob);
                }
            }
        }
    }

    private void checkNeighbours(Body mob) {
        Neighbourhoods.Neighbourhood<Body> found = this.neighbourhoods.around(mob.box());
        AABB reach = mob.box().inflate(Neighbourhoods.REACH);
        List<Body> expected = this.touching(reach).stream()
                .filter(body -> !this.withTurns.contains(body.id())).toList();
        assertEquals(expected, found.outsiders().stream().filter(body -> body.box().intersects(reach)).toList());
        for (Body outsider : found.outsiders()) {
            assertTrue(!this.withTurns.contains(outsider.id()), "a mob with turns is among the outsiders");
        }
        assertTrue(found.mostTouching(mob.box()) >= this.touching(mob.box()).size(),
                "a mob that touches another one wasn't counted");
    }

    /** One mob per block, as in a hub, stays far below vanilla's limit of 24 and causes no search of its own. */
    @Test
    void oneSearchServesACrowd() {
        for (int x = 0; x < 8; x++) {
            for (int z = -8; z < 0; z++) {
                this.addMob(x + 0.5, 0, z + 0.5);
            }
        }

        for (Body mob : this.bodies) {
            assertTrue(this.neighbourhoods.around(mob.box()).mostTouching(mob.box()) <= 9);
        }
        assertEquals(1, this.searches);
    }

    @Test
    void aStackOfMobsIsCounted() {
        int stacked = 30;
        for (int i = 0; i < stacked; i++) {
            this.addMob(-0.5, 0, -0.5);
        }
        AABB box = this.bodies.getFirst().box();
        assertEquals(stacked, this.neighbourhoods.around(box).mostTouching(box));
    }

    /** What was found holds until the next tick, which finds who has come meanwhile. */
    @Test
    void theNextTickSearchesAgain() {
        Body mob = this.addMob(0.5, 0, 0.5);
        Neighbourhoods.Neighbourhood<Body> first = this.neighbourhoods.around(mob.box());
        Body player = this.add(false, 1, 0, 0.5, 0.6, 1.8);
        assertSame(first, this.neighbourhoods.around(mob.box()));
        assertTrue(first.outsiders().isEmpty());

        this.neighbourhoods.clear();
        Neighbourhoods.Neighbourhood<Body> second = this.neighbourhoods.around(mob.box());
        assertNotSame(first, second);
        assertEquals(List.of(player), second.outsiders());
        assertEquals(2, this.searches);
    }
}
