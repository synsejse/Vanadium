package com.synsenetwork.vanadium.mob;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Which players can be near the mobs with turns, for the server thread. Mobs in the same cube of {@link #SIZE} blocks
 * share one look at the level's players per tick instead of each going through all of them.
 *
 * <p>It remembers who can be near, not where or in what state: the caller tests the live players. Whoever moves less
 * than {@link #MARGIN} within a tick is always among them. A player who joins, leaves or goes further counts at once if
 * {@link #recheck} is called after what can do that, and else from the next tick on.
 *
 * <p>One per level. Server thread. It knows nothing of levels itself, so that it can be tested without one.
 */
final class NearbyPlayers<P> {
    /** How far from a mob's position the players in a cube's list are looked for, in blocks. Vanilla's for food. */
    static final double REACH = 10.0;

    /** How far a player may go before the lists are made anew, in blocks. */
    static final double MARGIN = 2.0;

    private static final int SIZE_BITS = 3;
    private static final int SIZE = 1 << SIZE_BITS;

    /**
     * A player in the current tick.
     *
     * @param seenAt where the player was when the lists were begun
     */
    record Nearby<P>(P player, Vec3 seenAt, HeldFood mainHand, HeldFood offhand) {
    }

    private final Supplier<List<P>> players;
    private final Function<P, Vec3> position;

    /** All players of the level, in its order. */
    private final List<Nearby<P>> everyone = new ArrayList<>();

    /** Those that somebody has asked for, by the packed position of the cube. In the same order. */
    private final Long2ObjectOpenHashMap<List<Nearby<P>>> cubes = new Long2ObjectOpenHashMap<>();

    /** Whether {@link #everyone} is from this tick, and whether somebody may have joined, left or moved since. */
    private boolean isKnown;
    private boolean isDoubtful;

    /**
     * @param players  the level's at this moment
     * @param position where a player's feet are at this moment
     */
    NearbyPlayers(Supplier<List<P>> players, Function<P, Vec3> position) {
        this.players = players;
        this.position = position;
    }

    /** At the beginning of a tick, and when the level closes. */
    void clear() {
        this.everyone.clear();
        this.cubes.clear();
        this.isKnown = false;
    }

    /** Before or after something that can move players. Cheap: the next mob that asks looks who has moved. */
    void recheck() {
        this.isDoubtful = true;
    }

    /**
     * At least the players no further from the position than that. Valid until the next call of any method.
     *
     * @param position where a mob is at this moment
     * @param reach    in blocks. Beyond {@link #REACH} all players of the level are returned
     */
    List<Nearby<P>> around(Vec3 position, double reach) {
        if (!this.isKnown || this.isDoubtful) {
            this.refresh();
        }
        if (this.everyone.isEmpty() || reach > REACH) {
            return this.everyone;
        }

        int x = Mth.floor(position.x) >> SIZE_BITS;
        int y = Mth.floor(position.y) >> SIZE_BITS;
        int z = Mth.floor(position.z) >> SIZE_BITS;
        long cube = BlockPos.asLong(x, y, z);
        List<Nearby<P>> nearby = this.cubes.get(cube);
        if (nearby == null) {
            nearby = this.near(x << SIZE_BITS, y << SIZE_BITS, z << SIZE_BITS);
            this.cubes.put(cube, nearby);
        }
        return nearby;
    }

    private void refresh() {
        this.isDoubtful = false;
        List<P> current = this.players.get();
        if (this.isKnown && this.isStillRight(current)) {
            return;
        }

        this.clear();
        for (int i = 0; i < current.size(); i++) {
            P player = current.get(i);
            this.everyone.add(new Nearby<>(player, this.position.apply(player),
                    new HeldFood(HeldFood::followersOf), new HeldFood(HeldFood::followersOf)));
        }
        this.isKnown = true;
    }

    /** Whether the same players are there, none of them further than the margin from where it was. */
    private boolean isStillRight(List<P> current) {
        if (current.size() != this.everyone.size()) {
            return false;
        }
        for (int i = 0; i < current.size(); i++) {
            P player = current.get(i);
            Nearby<P> known = this.everyone.get(i);
            if (player != known.player
                    || this.position.apply(player).distanceToSqr(known.seenAt) > MARGIN * MARGIN) {
                return false;
            }
        }
        return true;
    }

    /** Those in reach of any place in the cube that begins at this block. */
    private List<Nearby<P>> near(int minX, int minY, int minZ) {
        AABB cube = new AABB(minX, minY, minZ, minX + SIZE, minY + SIZE, minZ + SIZE);
        double reach = REACH + MARGIN;
        List<Nearby<P>> nearby = new ArrayList<>();
        for (int i = 0; i < this.everyone.size(); i++) {
            Nearby<P> candidate = this.everyone.get(i);
            if (cube.distanceToSqr(candidate.seenAt) <= reach * reach) {
                nearby.add(candidate);
            }
        }
        return nearby;
    }
}
