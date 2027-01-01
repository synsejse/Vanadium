package com.synsenetwork.vanadium.spawning;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import net.minecraft.world.level.ChunkPos;

/**
 * The charges of a level's mobs, which keep others from spawning near them in biomes with spawn costs. Vanilla adds up
 * all of them for each attempt. Here those nearby count one by one, and the others as one charge per square of
 * 64 by 64 blocks, in the middle of them. Immutable.
 */
public final class ChargeField {
    static final ChargeField EMPTY = new ChargeField(new Cell[0]);

    private static final int CELL_SHIFT = 6;

    /** From a chunk's position to that of its square. */
    private static final int CHUNK_TO_CELL_SHIFT = CELL_SHIFT - 4;

    /**
     * @param total the sum of the charges
     * @param x     of the middle, as {@code y} and {@code z}: each charge has as much weight as it is large
     */
    private record Cell(int cellX, int cellZ, MobCharge[] charges, double total, double x, double y, double z) {
        private static Cell of(long position, MobCharge[] charges) {
            double total = 0;
            double weight = 0;
            double x = 0;
            double y = 0;
            double z = 0;
            for (MobCharge charge : charges) {
                // A data pack can have negative ones, which would put the middle anywhere.
                double size = Math.abs(charge.charge());
                total += charge.charge();
                weight += size;
                x += size * charge.x();
                y += size * charge.y();
                z += size * charge.z();
            }
            return new Cell(ChunkPos.getX(position), ChunkPos.getZ(position), charges, total, x / weight, y / weight,
                    z / weight);
        }
    }

    private final Cell[] cells;

    private ChargeField(Cell[] cells) {
        this.cells = cells;
    }

    /** @param columns the charges of each chunk that has some, by its packed position */
    static ChargeField of(Long2ObjectOpenHashMap<MobCharge[]> columns) {
        if (columns.isEmpty()) {
            return EMPTY;
        }

        Long2ObjectOpenHashMap<ObjectArrayList<MobCharge>> grouped = new Long2ObjectOpenHashMap<>();
        for (Long2ObjectMap.Entry<MobCharge[]> column : columns.long2ObjectEntrySet()) {
            long position = ChunkPos.pack(ChunkPos.getX(column.getLongKey()) >> CHUNK_TO_CELL_SHIFT,
                    ChunkPos.getZ(column.getLongKey()) >> CHUNK_TO_CELL_SHIFT);
            ObjectArrayList<MobCharge> charges = grouped.get(position);
            if (charges == null) {
                charges = new ObjectArrayList<>();
                grouped.put(position, charges);
            }
            charges.addElements(charges.size(), column.getValue());
        }

        Cell[] cells = new Cell[grouped.size()];
        int next = 0;
        for (Long2ObjectMap.Entry<ObjectArrayList<MobCharge>> cell : grouped.long2ObjectEntrySet()) {
            cells[next++] = Cell.of(cell.getLongKey(), cell.getValue().toArray(new MobCharge[0]));
        }
        return new ChargeField(cells);
    }

    /** What a charge of 1 would meet in this block. Infinite where a mob with a charge stands, as in vanilla. */
    double potentialAt(int x, int y, int z) {
        double potential = 0;
        for (Cell cell : this.cells) {
            if (Math.abs(cell.cellX - (x >> CELL_SHIFT)) > 1 || Math.abs(cell.cellZ - (z >> CELL_SHIFT)) > 1) {
                potential += cell.total / distance(cell.x - x, cell.y - y, cell.z - z);
                continue;
            }
            for (MobCharge charge : cell.charges) {
                double distance = distance((double) charge.x() - x, (double) charge.y() - y, (double) charge.z() - z);
                potential += distance == 0 ? Double.POSITIVE_INFINITY : charge.charge() / distance;
            }
        }
        return potential;
    }

    private static double distance(double x, double y, double z) {
        return Math.sqrt(x * x + y * y + z * z);
    }
}
