package com.synsenetwork.vanadium.randomtick;

import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** All seeds are fixed, so the counts are the same each time. Their bounds are five standard deviations or more. */
final class TickDrawTest {
    private static final int SURVIVAL_SPEED = 3;
    private static final int COLUMNS = 256;

    /** As many blocks as a flat meadow has in its section, at every sixteenth position. */
    private static final int MEADOW_BLOCKS = 256;
    private static final int MEADOW_STEP = TickingSpots.BLOCKS / MEADOW_BLOCKS;

    private static TickingSpots meadow() {
        short[] positions = new short[MEADOW_BLOCKS];
        for (int i = 0; i < positions.length; i++) {
            positions[i] = (short) (i * MEADOW_STEP);
        }
        return TickingSpots.of(positions, positions.length);
    }

    private static DrawnTicks draw(int speed, long seed, TickingSpots... spots) {
        return new TickDraw(speed, spots, seed).draw();
    }

    /** Counts are checked against their expectation, each with about its square root as standard deviation. */
    private static void assertNear(double expected, int count, String what) {
        assertEquals(expected, count, 5 * Math.sqrt(expected), what);
    }

    @Test
    void everyTickingBlockHasVanillasChance() {
        int draws = 2000;
        int[] atBlock = new int[MEADOW_BLOCKS];
        int[] inTick = new int[TickDraw.MAX_TICKS];
        int[] atColumn = new int[COLUMNS];
        for (int seed = 0; seed < draws; seed++) {
            DrawnTicks drawn = draw(SURVIVAL_SPEED, seed, TickingSpots.NONE, meadow());
            assertFalse(drawn.isThinned());
            assertEquals(TickDraw.MAX_TICKS, drawn.ticks());

            int index = 0;
            for (int tick = 0; tick < drawn.ticks(); tick++) {
                for (; index < drawn.end(tick); index++) {
                    int hit = drawn.hit(index);
                    if (DrawnTicks.isPrecipitation(hit)) {
                        atColumn[DrawnTicks.columnOf(hit)]++;
                        continue;
                    }
                    assertEquals(1, DrawnTicks.sectionOf(hit), "a section without ticking blocks was hit");
                    assertEquals(0, DrawnTicks.positionOf(hit) % MEADOW_STEP, "a block that doesn't tick was hit");
                    atBlock[DrawnTicks.positionOf(hit) / MEADOW_STEP]++;
                    inTick[tick]++;
                }
            }
        }

        double tries = (double) draws * TickDraw.MAX_TICKS * SURVIVAL_SPEED;
        for (int count : atBlock) {
            assertNear(tries / TickingSpots.BLOCKS, count, "hits of one block");
        }
        for (int count : inTick) {
            assertNear(tries / MEADOW_STEP / TickDraw.MAX_TICKS, count, "hits in one game tick");
        }
        assertNear(tries / MEADOW_STEP, Arrays.stream(atBlock).sum(), "all hits");
        assertNear(tries / 48, Arrays.stream(atColumn).sum(), "places for precipitation");
        assertTrue(Arrays.stream(atColumn).allMatch(count -> count > 0), "a column never gets precipitation");
    }

    @Test
    void eachTryHitsInASectionFullOfTickingBlocks() {
        DrawnTicks drawn = draw(SURVIVAL_SPEED, 7, TickingSpots.ALL);
        int index = 0;
        for (int tick = 0; tick < drawn.ticks(); tick++) {
            int blocks = 0;
            for (; index < drawn.end(tick); index++) {
                blocks += DrawnTicks.isPrecipitation(drawn.hit(index)) ? 0 : 1;
            }
            assertEquals(SURVIVAL_SPEED, blocks);
        }
    }

    @Test
    void theHighestSpeedIsBoundedAndFair() {
        int highest = 254;
        TickingSpots[] spots = new TickingSpots[highest];
        Arrays.fill(spots, TickingSpots.ALL);
        int[] inSection = new int[highest];
        for (int seed = 0; seed < 20; seed++) {
            DrawnTicks drawn = draw(Integer.MAX_VALUE, seed, spots);
            assertTrue(drawn.isThinned());
            int hits = drawn.end(drawn.ticks() - 1);
            assertTrue(hits <= 2 * TickDraw.HITS, "one draw has " + hits + " hits");
            for (int i = 0; i < hits; i++) {
                if (!DrawnTicks.isPrecipitation(drawn.hit(i))) {
                    inSection[DrawnTicks.sectionOf(drawn.hit(i))]++;
                }
            }
        }
        for (int count : inSection) {
            assertEquals(inSection[0], count, "a section gets less than another");
        }
        assertTrue(inSection[0] > 0);
    }

    /** Precipitation takes most of what a chunk gets then, but not all. */
    @Test
    void theHighestSpeedStillFindsASingleBlock() {
        TickingSpots single = TickingSpots.of(new short[] {(short) (TickingSpots.BLOCKS - 1)}, 1);
        DrawnTicks drawn = draw(Integer.MAX_VALUE, 1, single);
        int found = 0;
        for (int i = 0; i < drawn.end(drawn.ticks() - 1); i++) {
            int hit = drawn.hit(i);
            if (!DrawnTicks.isPrecipitation(hit)) {
                assertEquals(TickingSpots.BLOCKS - 1, DrawnTicks.positionOf(hit));
                found++;
            }
        }
        assertTrue(found > 0, "the block was never hit");
    }

    @Test
    void aSpeedOfZeroDrawsNothing() {
        assertThrows(IllegalArgumentException.class, () -> new TickDraw(0, new TickingSpots[0], 0));
    }

    @Test
    void hitsKeepTheirParts() {
        int block = DrawnTicks.blockHit(253, TickingSpots.BLOCKS - 1);
        assertFalse(DrawnTicks.isPrecipitation(block));
        assertEquals(253, DrawnTicks.sectionOf(block));
        assertEquals(TickingSpots.BLOCKS - 1, DrawnTicks.positionOf(block));
        for (int column : new int[] {0, COLUMNS - 1}) {
            int hit = DrawnTicks.precipitationHit(column);
            assertTrue(DrawnTicks.isPrecipitation(hit));
            assertEquals(column, DrawnTicks.columnOf(hit));
        }
    }
}
