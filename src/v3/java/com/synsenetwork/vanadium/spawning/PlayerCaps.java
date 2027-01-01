package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.util.UUID;

/**
 * How many mobs are near each player, and in which chunks that leaves room for more. Vanilla asks all players for each
 * chunk. Here the count notes the answer for every chunk near somebody, so the server thread only looks it up.
 *
 * <p>One turn after the other counts the players. Once the {@link SpawnCensus} is published nobody changes it.
 */
public final class PlayerCaps {
    private static final MobCategory[] CATEGORIES = MobCategory.values();

    /** Chunks are kept in squares of 8 by 8: a map entry per chunk would take several times the memory. */
    private static final int CELL_SHIFT = 3;
    private static final int CELL_SIZE = 1 << CELL_SHIFT;

    private static final class Cell {
        /** For each chunk, a bit per category that somebody near it has room for. */
        private final int[] room = new int[CELL_SIZE * CELL_SIZE];

        /** Those who are near at least one of the chunks. */
        private final IntArrayList players = new IntArrayList();
    }

    private final PlayerSpots players;

    /** One player after the other, and for each the categories by their ordinals. */
    private final int[] counts;

    /** By the packed position of the square. */
    private final Long2ObjectOpenHashMap<Cell> cells = new Long2ObjectOpenHashMap<>();

    /** How many players have been counted. */
    private int counted;

    PlayerCaps(PlayerSpots players) {
        this.players = players;
        this.counts = new int[players.size() * CATEGORIES.length];
    }

    boolean isComplete() {
        return this.counted == this.players.size();
    }

    /** Counts the mobs near the next player. */
    void countNext(Long2ObjectOpenHashMap<ColumnCount> columns) {
        int player = this.counted++;
        int first = player * CATEGORIES.length;
        int centreX = this.players.chunkX(player);
        int centreZ = this.players.chunkZ(player);
        for (int x = centreX - PlayerSpots.REACH; x <= centreX + PlayerSpots.REACH; x++) {
            for (int z = centreZ - PlayerSpots.REACH; z <= centreZ + PlayerSpots.REACH; z++) {
                ColumnCount column = this.players.isNear(player, x, z) ? columns.get(ChunkPos.pack(x, z)) : null;
                if (column == null) {
                    continue;
                }
                for (int i = 0; i < CATEGORIES.length; i++) {
                    this.counts[first + i] += column.mobs()[i];
                }
            }
        }

        int room = 0;
        for (int i = 0; i < CATEGORIES.length; i++) {
            if (this.counts[first + i] < CATEGORIES[i].getMaxInstancesPerChunk()) {
                room |= 1 << i;
            }
        }
        int lastCellX = centreX + PlayerSpots.REACH >> CELL_SHIFT;
        int lastCellZ = centreZ + PlayerSpots.REACH >> CELL_SHIFT;
        for (int x = centreX - PlayerSpots.REACH >> CELL_SHIFT; x <= lastCellX; x++) {
            for (int z = centreZ - PlayerSpots.REACH >> CELL_SHIFT; z <= lastCellZ; z++) {
                this.noteRoom(player, room, x, z);
            }
        }
    }

    /** In one square of chunks. */
    private void noteRoom(int player, int room, int cellX, int cellZ) {
        long key = ChunkPos.pack(cellX, cellZ);
        Cell cell = this.cells.get(key);
        boolean isNear = false;
        for (int i = 0; i < CELL_SIZE * CELL_SIZE; i++) {
            int chunkX = (cellX << CELL_SHIFT) + (i & CELL_SIZE - 1);
            int chunkZ = (cellZ << CELL_SHIFT) + (i >> CELL_SHIFT);
            if (!this.players.isNear(player, chunkX, chunkZ)) {
                continue;
            }
            if (cell == null) {
                cell = new Cell();
                this.cells.put(key, cell);
            }
            cell.room[i] |= room;
            isNear = true;
        }
        if (isNear) {
            cell.players.add(player);
        }
    }

    /** Whether somebody near the chunk had fewer mobs of the category around them than they may have. */
    public boolean hasRoom(MobCategory category, int chunkX, int chunkZ) {
        Cell cell = this.cell(chunkX, chunkZ);
        int index = (chunkZ & CELL_SIZE - 1) << CELL_SHIFT | chunkX & CELL_SIZE - 1;
        return cell != null && (cell.room[index] & 1 << category.ordinal()) != 0;
    }

    /** For the live checks: the mobs of a category near a player, or -1 if the player wasn't counted. */
    public int count(UUID player, MobCategory category) {
        int index = this.players.indexOf(player);
        return index < 0 ? -1 : this.count(index, category);
    }

    int count(int player, MobCategory category) {
        return this.counts[player * CATEGORIES.length + category.ordinal()];
    }

    PlayerSpots players() {
        return this.players;
    }

    /** All who can be near the chunk, or null if nobody is. Not to be changed. */
    @Nullable IntArrayList playersAround(int chunkX, int chunkZ) {
        Cell cell = this.cell(chunkX, chunkZ);
        return cell == null ? null : cell.players;
    }

    private @Nullable Cell cell(int chunkX, int chunkZ) {
        return this.cells.get(ChunkPos.pack(chunkX >> CELL_SHIFT, chunkZ >> CELL_SHIFT));
    }
}
