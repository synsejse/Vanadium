package com.synsenetwork.vanadium.clone;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.jspecify.annotations.Nullable;

/**
 * The order in which a {@code /clone} places its blocks, which is vanilla's: full blocks first, as others hang on them,
 * then those with block entities and then the rest. Within a kind it goes along x, then y, then z. All positions are of
 * the source. Server thread.
 */
final class CloneOrder {
    /** In the order of placing. */
    enum Kind {
        SOLID, BLOCK_ENTITY, OTHER
    }

    private static final Kind[] KINDS = Kind.values();

    private final BoundingBox region;

    /** For each position of the box, 1 + the ordinal of its {@link Kind}, or 0 if it isn't copied. */
    private final byte[] kinds;

    /** Packed, by the ordinal of their kind. */
    private final LongArrayList[] positions = new LongArrayList[KINDS.length];

    CloneOrder(BoundingBox region) {
        this.region = region;
        this.kinds = new byte[Math.multiplyExact(Math.multiplyExact(region.getXSpan(), region.getYSpan()),
                region.getZSpan())];
        for (int i = 0; i < this.positions.length; i++) {
            this.positions[i] = new LongArrayList();
        }
    }

    /** Has to be called along x, then y, then z. */
    void add(BlockPos pos, Kind kind) {
        this.kinds[this.index(pos)] = (byte) (kind.ordinal() + 1);
        this.positions[kind.ordinal()].add(pos.asLong());
    }

    private int index(BlockPos pos) {
        return ((pos.getZ() - this.region.minZ()) * this.region.getYSpan() + pos.getY() - this.region.minY())
                * this.region.getXSpan() + pos.getX() - this.region.minX();
    }

    int size() {
        int size = 0;
        for (LongArrayList list : this.positions) {
            size += list.size();
        }
        return size;
    }

    BlockPos get(int index) {
        int rest = index;
        for (LongArrayList list : this.positions) {
            if (rest < list.size()) {
                return BlockPos.of(list.getLong(rest));
            }
            rest -= list.size();
        }
        throw new IndexOutOfBoundsException(index);
    }

    /** Null for a position that isn't copied, also outside the box. */
    @Nullable Kind kindOf(BlockPos pos) {
        int kind = this.region.isInside(pos) ? this.kinds[this.index(pos)] : 0;
        return kind == 0 ? null : KINDS[kind - 1];
    }

    /** Whether the first position is copied, and after the second, which is copied as well. */
    boolean comesAfter(BlockPos pos, BlockPos other) {
        if (!this.region.isInside(pos)) {
            return false;
        }

        int index = this.index(pos);
        int otherIndex = this.index(other);
        int kind = this.kinds[index];
        int otherKind = this.kinds[otherIndex];
        return kind == otherKind ? index > otherIndex : kind > otherKind;
    }
}
