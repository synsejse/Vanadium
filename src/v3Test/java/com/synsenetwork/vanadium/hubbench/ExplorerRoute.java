package com.synsenetwork.vanadium.hubbench;

import net.minecraft.core.Direction;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/**
 * The straight line above the Nether's roof that one {@link Explorer} flies along. No two lead through the same
 * terrain, so what one of them needs was never generated for another. Any thread.
 *
 * @param name    the player's
 * @param heading horizontal
 */
record ExplorerRoute(String name, Direction heading, Vec3 start) {
    private static final String NAME = "Explorer";

    /** Above everything that generates, where nothing hurts a survival player. */
    private static final Vec3 FIRST_START = new Vec3(8.5, 160, 8.5);

    /** One for each explorer that there can be. */
    private static final List<Direction> HEADINGS =
            List.of(Direction.EAST, Direction.WEST, Direction.SOUTH, Direction.NORTH);

    /** From the first start to the others, in blocks, so that nobody begins in another's view. */
    private static final int START_DISTANCE = 512;

    /** To each side of the line and behind its start, in chunks: more than a view distance of 6 generates. */
    private static final int MARGIN = 12;

    /** The routes of so many explorers, the first of which is the same for any number. */
    static List<ExplorerRoute> of(int explorers) {
        if (explorers < 0 || explorers > HEADINGS.size()) {
            throw new IllegalArgumentException("there are no routes for " + explorers + " explorers");
        }

        List<ExplorerRoute> routes = new ArrayList<>();
        for (int i = 0; i < explorers; i++) {
            Direction heading = HEADINGS.get(i);
            int distance = i == 0 ? 0 : START_DISTANCE;
            Vec3 start = FIRST_START.add(heading.getStepX() * distance, 0, heading.getStepZ() * distance);
            routes.add(new ExplorerRoute(i == 0 ? NAME : NAME + (i + 1), heading, start));
        }
        return routes;
    }

    /** So many blocks from the start. */
    Vec3 at(double blocks) {
        return this.start.add(this.heading.getStepX() * blocks, 0, this.heading.getStepZ() * blocks);
    }

    /** How many blocks along the line a position is from the start, below 0 behind it. */
    double distance(Vec3 position) {
        return position.subtract(this.start).dot(this.at(1).subtract(this.start));
    }

    ChunkPos startChunk() {
        return new ChunkPos((int) Math.floor(this.start.x / 16), (int) Math.floor(this.start.z / 16));
    }

    ChunkPos ahead(ChunkPos chunk, int chunks) {
        return new ChunkPos(chunk.x() + this.heading.getStepX() * chunks,
                chunk.z() + this.heading.getStepZ() * chunks);
    }

    /** Whether the chunk lies along this route, and so along no other. */
    boolean covers(ChunkPos chunk) {
        ChunkPos first = this.startChunk();
        int east = chunk.x() - first.x();
        int south = chunk.z() - first.z();
        int along = east * this.heading.getStepX() + south * this.heading.getStepZ();
        int across = east * this.heading.getStepZ() + south * this.heading.getStepX();
        return along >= -MARGIN && Math.abs(across) <= MARGIN;
    }
}
