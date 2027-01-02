package com.synsenetwork.vanadium.clone;

import com.synsenetwork.vanadium.clone.CloneOrder.Kind;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import org.junit.jupiter.api.Test;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Compared with vanilla's three lists, for a box across zero. */
final class CloneOrderTest {
    private static final BoundingBox REGION = new BoundingBox(-3, -2, -4, 2, 3, 1);

    private final CloneOrder order = new CloneOrder(REGION);
    private final List<BlockPos> expected = new ArrayList<>();

    CloneOrderTest() {
        List<List<BlockPos>> lists = List.of(new ArrayList<>(), new ArrayList<>(), new ArrayList<>());
        for (BlockPos pos : BlockPos.betweenClosed(REGION.minX(), REGION.minY(), REGION.minZ(),
                REGION.maxX(), REGION.maxY(), REGION.maxZ())) {
            Kind kind = kindAt(pos);
            if (kind != null) {
                this.order.add(pos, kind);
                lists.get(kind.ordinal()).add(pos.immutable());
            }
        }
        lists.forEach(this.expected::addAll);
    }

    private static @Nullable Kind kindAt(BlockPos pos) {
        return switch (Math.floorMod(pos.getX() * 5 + pos.getY() * 3 + pos.getZ(), 4)) {
            case 0 -> Kind.OTHER;
            case 1 -> Kind.SOLID;
            case 2 -> Kind.BLOCK_ENTITY;
            default -> null;
        };
    }

    @Test
    void goesThroughTheKindsOneAfterTheOther() {
        assertEquals(this.expected.size(), this.order.size());
        for (int i = 0; i < this.expected.size(); i++) {
            assertEquals(this.expected.get(i), this.order.get(i));
        }
        assertThrows(IndexOutOfBoundsException.class, () -> this.order.get(this.expected.size()));
    }

    @Test
    void knowsWhatIsLeftOut() {
        for (BlockPos pos : BlockPos.betweenClosed(-3, -2, -4, 2, 3, 1)) {
            assertEquals(kindAt(pos), this.order.kindOf(pos));
        }
        assertNull(this.order.kindOf(new BlockPos(-4, 0, 0)));
    }

    /** Also for neighbours that are left out or lie outside the box. */
    @Test
    void comparesEachPositionWithItsNeighbours() {
        for (int i = 0; i < this.expected.size(); i++) {
            BlockPos pos = this.expected.get(i);
            for (Direction direction : Direction.values()) {
                BlockPos neighbour = pos.relative(direction);
                assertEquals(this.expected.indexOf(neighbour) > i, this.order.comesAfter(neighbour, pos),
                        () -> neighbour + " beside " + pos);
            }
            assertFalse(this.order.comesAfter(pos, pos));
        }
    }
}
