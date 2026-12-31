package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.Long2ByteMap;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class LongByteMapVersionTest {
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
        this.advances(() -> this.map.put(-5L, (byte) 20));
        this.advances(() -> {
            ObjectIterator<Long2ByteMap.Entry> entries = this.map.long2ByteEntrySet().iterator();
            entries.next();
            entries.remove();
        });
        assertEquals(0, this.map.size());

        this.advances(() -> this.map.put(10L, (byte) 5));
        this.advances(() -> this.map.put(-20L, (byte) 6));
        Set<Long> iterated = new HashSet<>();
        LongIterator keys = this.map.keySet().iterator();
        while (keys.hasNext()) {
            long key = keys.nextLong();
            iterated.add(key);
            if (key == 10L) {
                this.advances(keys::remove);
            }
        }
        assertEquals(Set.of(10L, -20L), iterated);
        assertEquals(1, this.map.size());
        this.advances(() -> this.map.keySet().remove(-20L));
        assertEquals(0, this.map.size());

        this.advances(this.map::clear);
        assertEquals(33, this.map.get(1L));
        assertThrows(IllegalStateException.class, () -> new ConcurrentLongByteMap().version());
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
