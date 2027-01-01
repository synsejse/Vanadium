package com.synsenetwork.vanadium.collections;

import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.core.SectionPos;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.BitSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class SectionColumnsTest {
    private static final int BOTTOM = -4;
    private static final int HEIGHT = 24;
    private static final long CHUNK = ChunkPos.pack(-3, 7);

    private final SectionColumns<String> columns = new SectionColumns<>(BOTTOM, HEIGHT);

    @Test
    void emptyColumnHasEveryEmptySection() {
        assertNull(this.columns.get(section(BOTTOM)));
        assertNull(this.columns.occupied(CHUNK));
        this.columns.addEmpty(CHUNK);
        for (int y = BOTTOM; y < BOTTOM + HEIGHT; y++) {
            assertEquals(Optional.empty(), this.columns.get(section(y)));
        }
        assertNull(this.columns.get(section(BOTTOM - 1)));
        assertNull(this.columns.get(section(BOTTOM + HEIGHT)));
        assertEquals(new BitSet(), this.columns.occupied(CHUNK));
        assertEquals(HEIGHT, this.columns.size());
        assertNull(this.columns.get(SectionPos.asLong(7, BOTTOM, -3)), "another column");
    }

    /** One of {@link #CHUNK}'s. */
    private static long section(int y) {
        return SectionPos.asLong(-3, y, 7);
    }

    @Test
    void writesStayInTheirColumn() {
        long other = ChunkPos.pack(4, 4);
        this.columns.addEmpty(CHUNK);
        this.columns.addEmpty(other);
        Optional<String> value = Optional.of("bell");
        assertEquals(Optional.empty(), this.columns.put(section(5), value));
        assertSame(value, this.columns.get(section(5)));
        assertEquals(only(5), this.columns.occupied(CHUNK));
        assertEquals(new BitSet(), this.columns.occupied(other));
        this.columns.addEmpty(CHUNK);
        assertSame(value, this.columns.get(section(5)), "a loaded column was replaced");
        assertSame(value, this.columns.put(section(5), Optional.empty()));
        assertEquals(new BitSet(), this.columns.occupied(CHUNK));
        assertThrows(IllegalArgumentException.class, () -> this.columns.put(section(BOTTOM + HEIGHT), value));
    }

    /** What a column says is occupied that only holds something in this section. */
    private static BitSet only(int y) {
        BitSet occupied = new BitSet();
        occupied.set(y - BOTTOM);
        return occupied;
    }

    /** Vanilla stores a loaded column section by section, and C2ME removes it so. */
    @Test
    void aPartOfAColumnIsNotTakenForTheWhole() {
        for (int y = BOTTOM; y < BOTTOM + HEIGHT; y++) {
            assertNull(this.columns.occupied(CHUNK), "before section " + y);
            this.columns.put(section(y), y == 5 ? Optional.of("bed") : Optional.empty());
        }
        assertEquals(only(5), this.columns.occupied(CHUNK));
        for (int y = BOTTOM; y < BOTTOM + HEIGHT; y++) {
            this.columns.remove(section(y));
            assertNull(this.columns.occupied(CHUNK), "after section " + y);
            assertNull(this.columns.get(section(y)));
        }
        assertTrue(this.columns.isEmpty());
        assertNull(this.columns.remove(section(BOTTOM)));
        this.columns.put(section(3), Optional.of("bed"));
        assertEquals(Map.of(section(3), Optional.of("bed")), new HashMap<>(this.columns));
    }

    @Test
    void concurrentWritesToOneColumnAreKept() {
        Threads.runTogether(HEIGHT, Duration.ofSeconds(10), thread -> {
            int y = BOTTOM + thread;
            for (int i = 0; i <= 500; i++) {
                this.columns.put(section(y), Optional.of(y + "/" + i));
            }
        });
        for (int y = BOTTOM; y < BOTTOM + HEIGHT; y++) {
            assertEquals(Optional.of(y + "/500"), this.columns.get(section(y)));
        }
        assertEquals(HEIGHT, this.columns.occupied(CHUNK).cardinality());
    }
}
