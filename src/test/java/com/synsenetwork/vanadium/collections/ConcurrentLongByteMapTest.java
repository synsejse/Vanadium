package com.synsenetwork.vanadium.collections;

import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ConcurrentLongByteMapTest {
    private final ConcurrentLongByteMap map = ConcurrentLongByteMap.versioned();

    /** What the map's version was after the last step. */
    private long version;

    @Test
    void versionAdvancesOnlyWhenAnEntryMayChange() {
        this.map.defaultReturnValue((byte) 33);
        this.version = this.map.version();
        this.advances(() -> this.map.put(1L, (byte) 31));
        this.stays(() -> this.map.put(1L, (byte) 31));
        this.advances(() -> this.map.put(1L, (byte) 32));
        this.stays(() -> this.map.remove(2L));
        this.stays(() -> this.map.get(1L));
        this.advances(() -> this.map.remove(1L));
        assertEquals(33, this.map.get(1L));
        assertThrows(IllegalStateException.class, () -> new ConcurrentLongByteMap().version());
    }

    /** A removal through a view would go past the version. */
    @Test
    void viewsAreReadOnly() {
        this.map.put(-5L, (byte) 20);
        for (Iterator<?> view : List.of(this.map.keySet().iterator(), this.map.long2ByteEntrySet().iterator(),
                this.map.values().iterator())) {
            view.next();
            assertThrows(UnsupportedOperationException.class, view::remove);
        }
        assertThrows(UnsupportedOperationException.class, () -> this.map.keySet().remove(-5L));
        assertThrows(UnsupportedOperationException.class, this.map::clear);
        assertEquals(20, this.map.get(-5L));
    }

    private void advances(Runnable step) {
        step.run();
        assertNotEquals(this.version, this.map.version());
        this.version = this.map.version();
    }

    private void stays(Runnable step) {
        step.run();
        assertEquals(this.version, this.map.version());
    }
}
