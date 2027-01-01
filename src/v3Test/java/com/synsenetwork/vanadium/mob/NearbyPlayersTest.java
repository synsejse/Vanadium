package com.synsenetwork.vanadium.mob;

import com.synsenetwork.vanadium.mob.NearbyPlayers.Nearby;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That the shared lists leave out no player whom a mob would find among all players of the level. */
final class NearbyPlayersTest {
    private static final long SEED = 20_270_101;
    private static final int ROUNDS = 60;
    private static final int PLAYERS = 12;
    private static final int MOBS = 60;

    /** Around the origin, in blocks: cubes with negative coordinates are among those that are asked for. */
    private static final double AREA = 30.0;

    private static final Vec3 MOB = new Vec3(-3.5, 64, -3.5);
    private static final Vec3 BESIDE = new Vec3(-1.5, 64, -3.5);
    private static final Vec3 FAR = new Vec3(200.5, 64, -3.5);

    private static final class Player {
        private Vec3 position;

        private Player(Vec3 position) {
            this.position = position;
        }
    }

    private final List<Player> level = new ArrayList<>();
    private final NearbyPlayers<Player> players = new NearbyPlayers<>(() -> this.level, this::locate);
    private int located;

    private Vec3 locate(Player player) {
        this.located++;
        return player.position;
    }

    private Player join(Vec3 position) {
        Player player = new Player(position);
        this.level.add(player);
        return player;
    }

    private List<Player> around(Vec3 mob) {
        return this.players.around(mob, NearbyPlayers.REACH).stream().map(Nearby::player).toList();
    }

    private static Vec3 random(SplittableRandom random, double size) {
        return new Vec3(random.nextDouble(-size, size), random.nextDouble(-size, size),
                random.nextDouble(-size, size));
    }

    /** Players take small steps between the mobs' questions, which nobody reports. */
    @Test
    void everyPlayerInReachIsFoundInTheLevelsOrder() {
        SplittableRandom random = new SplittableRandom(SEED);
        int found = 0;
        for (int round = 0; round < ROUNDS; round++) {
            this.players.clear();
            this.level.clear();
            List<Vec3> starts = new ArrayList<>();
            for (int i = 0; i < PLAYERS; i++) {
                starts.add(this.join(random(random, AREA)).position);
            }

            for (int i = 0; i < MOBS; i++) {
                Vec3 mob = random(random, AREA);
                List<Player> near = this.around(mob);
                List<Player> wanted = this.level.stream()
                        .filter(player -> player.position.distanceTo(mob) <= NearbyPlayers.REACH).toList();
                assertEquals(wanted, near.stream().filter(wanted::contains).toList());
                found += wanted.size();

                // On each axis, so that it stays below the margin.
                int moving = random.nextInt(PLAYERS);
                this.level.get(moving).position =
                        starts.get(moving).add(random(random, NearbyPlayers.MARGIN / 2));
            }
        }
        assertTrue(found > 0, "no player was ever in reach");
    }

    @Test
    void mobsInOneTickLookForThePlayersOnce() {
        this.join(BESIDE);
        this.join(FAR);
        for (int i = 0; i < MOBS; i++) {
            assertEquals(List.of(this.level.getFirst()), this.around(MOB));
        }
        assertEquals(2, this.located);
    }

    @Test
    void aTeleportCountsInTheSameTickAfterARecheck() {
        Player player = this.join(FAR);
        assertEquals(List.of(), this.around(MOB));
        player.position = BESIDE;
        this.players.recheck();
        assertEquals(List.of(player), this.around(MOB));
        player.position = FAR;
        this.players.recheck();
        assertEquals(List.of(), this.around(MOB));
    }

    /** Small steps add up. Each is measured from where the lists have the player, not from the one before. */
    @Test
    void manyStepsInOneTickCountAsOneMove() {
        Player player = this.join(MOB.add(40, 0, 0));
        assertEquals(List.of(), this.around(MOB));
        for (int i = 0; i < 38; i++) {
            player.position = player.position.add(-1, 0, 0);
            this.players.recheck();
            this.around(MOB);
        }
        assertEquals(List.of(player), this.around(MOB));
    }

    /** After a recheck that finds nothing, what is known of the players' hands stays, too. */
    @Test
    void aRecheckKeepsTheListsWhileNobodyHasGoneFar() {
        Player player = this.join(BESIDE);
        Nearby<Player> before = this.players.around(MOB, NearbyPlayers.REACH).getFirst();
        player.position = BESIDE.add(NearbyPlayers.MARGIN / 2, 0, 0);
        this.players.recheck();
        assertSame(before, this.players.around(MOB, NearbyPlayers.REACH).getFirst());
    }

    @Test
    void joiningLeavingAndRespawningCountInTheSameTickAfterARecheck() {
        Player first = this.join(BESIDE);
        assertEquals(List.of(first), this.around(MOB));

        Player second = this.join(BESIDE);
        this.players.recheck();
        assertEquals(List.of(first, second), this.around(MOB));

        // The list is as long as before, and the new player stands where the old one did.
        Player reborn = new Player(BESIDE);
        this.level.set(0, reborn);
        this.players.recheck();
        assertEquals(List.of(reborn, second), this.around(MOB));

        this.level.clear();
        this.players.recheck();
        assertEquals(List.of(), this.around(MOB));
    }

    @Test
    void theNextTickBeginsWithThePlayersOfThatMoment() {
        Player player = this.join(FAR);
        Nearby<Player> before = this.players.around(FAR, NearbyPlayers.REACH).getFirst();
        player.position = BESIDE;
        this.players.clear();
        assertEquals(List.of(player), this.around(MOB));
        // Tags can have changed between the ticks, so nothing of the hands may be left.
        assertTrue(before.mainHand() != this.players.around(MOB, NearbyPlayers.REACH).getFirst().mainHand());
    }

    /** The range is an attribute, which a command can set to anything. */
    @Test
    void aLongerReachGetsEveryPlayer() {
        Player near = this.join(BESIDE);
        Player far = this.join(FAR);
        assertEquals(List.of(near), this.around(MOB));
        assertEquals(List.of(near, far), this.players.around(MOB, 300).stream().map(Nearby::player).toList());
    }
}
