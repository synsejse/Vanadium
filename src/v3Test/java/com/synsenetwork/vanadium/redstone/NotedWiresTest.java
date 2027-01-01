package com.synsenetwork.vanadium.redstone;

import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** In which order noted wires get their turn. */
final class NotedWiresTest {
    private final NotedWires noted = new NotedWires();

    private static long at(int x, int z) {
        return BlockPos.asLong(x, 60, z);
    }

    private long takeNext() {
        long wire = this.noted.next();
        this.noted.remove(wire);
        return wire;
    }

    @Test
    void aLargeContraptionLeavesEverySecondPlaceToAnotherChunk() {
        for (int i = 0; i < 200; i++) {
            this.noted.add(at(i % 16, i / 16), 0);
        }
        this.noted.add(at(-1, -1), 0);
        this.noted.add(at(-2, -1), 0);

        assertEquals(at(0, 0), this.takeNext());
        assertEquals(at(-1, -1), this.takeNext());
        assertEquals(at(1, 0), this.takeNext());
        assertEquals(at(-2, -1), this.takeNext());
        assertEquals(at(2, 0), this.takeNext());
        assertEquals(at(3, 0), this.takeNext());
        assertEquals(196, this.noted.size());
    }

    @Test
    void aWireThatIsNotedAgainKeepsItsPlaceAndItsRefusals() {
        assertTrue(this.noted.add(at(0, 0), 2));
        assertTrue(this.noted.add(at(1, 0), 0));
        assertFalse(this.noted.add(at(0, 0), 0));
        assertEquals(2, this.noted.size());
        assertEquals(at(0, 0), this.noted.next());
        assertEquals(2, this.noted.remove(at(0, 0)));

        assertFalse(this.noted.add(at(1, 0), 3));
        assertEquals(3, this.noted.remove(at(1, 0)));
        assertFalse(this.noted.contains(at(1, 0)));
        assertTrue(this.noted.isEmpty());
    }
}
