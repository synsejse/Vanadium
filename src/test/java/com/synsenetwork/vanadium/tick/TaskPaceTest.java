package com.synsenetwork.vanadium.tick;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.IntSummaryStatistics;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TaskPaceTest {
    @Test
    void whatFitsFollowsTheLatestSpeed() {
        TaskPace pace = new TaskPace(100);
        for (int i = 0; i < 20; i++) {
            pace.ran(1_000, 5_000_000);
        }
        assertEquals(2_000, pace.fit(10_000_000));
        assertEquals(100, pace.fit(0), "some always run");
        assertEquals(Integer.MAX_VALUE, pace.fit(Long.MAX_VALUE));

        // A few tasks with a wave's fixed cost say nothing about a thousand.
        pace.ran(10, 5_000_000);
        assertEquals(2_000, pace.fit(10_000_000));

        // Ten times slower: noticed at once.
        pace.ran(1_000, 50_000_000);
        assertTrue(pace.fit(10_000_000) < 500);
    }

    @Test
    void tasksTakeTurns() {
        TaskTurns turns = new TaskTurns(100);
        int[] ran = new int[1_000];
        assertEquals(1_000, tick(turns, ran, Long.MAX_VALUE));
        for (int i = 0; i < 20; i++) {
            assertEquals(1_000, tick(turns, ran, 5_000_000), "all fit in");
        }

        // Room for 300: each task gets as many turns as the others, give or take one.
        Arrays.fill(ran, 0);
        for (int i = 0; i < 100; i++) {
            int count = tick(turns, ran, 300_000);
            assertTrue(count >= 250 && count <= 350);
        }
        IntSummaryStatistics counts = Arrays.stream(ran).summaryStatistics();
        assertTrue(counts.getMax() - counts.getMin() <= 1, Arrays.toString(ran));
        assertTrue(counts.getMin() >= 29 && counts.getMin() <= 30, "at least " + counts.getMin());

        // Hardly any time: some run all the same.
        assertTrue(tick(turns, ran, 0) > 50);

        Arrays.fill(ran, 0);
        for (int i = 0; i < 3; i++) {
            tick(turns, ran, Long.MAX_VALUE);
        }
        assertTrue(Arrays.stream(ran).allMatch(count -> count == 3), "with time again everything runs in every tick");
    }

    /**
     * Offers the tasks in a tick with so much time, each taking 1 µs, and counts for each how often it ran. Returns how
     * many did.
     */
    private static int tick(TaskTurns turns, int[] ran, long nanos) {
        turns.begin(nanos);
        int count = 0;
        for (int i = 0; i < ran.length; i++) {
            if (turns.next()) {
                ran[i]++;
                count++;
            }
        }
        assertEquals(ran.length - count, turns.waiting());
        turns.end(count * 1_000L);
        return count;
    }

    @Test
    void turnsGoOnWhenTasksComeAndGo() {
        TaskTurns turns = new TaskTurns(100);
        int[] many = new int[2_000];
        int[] few = new int[300];
        tick(turns, many, Long.MAX_VALUE);
        for (int i = 0; i < 20; i++) {
            tick(turns, many, 200_000);
        }

        // The first tick with fewer still expects many: fewer than fit run, but some do.
        int first = tick(turns, few, 200_000);
        assertTrue(first >= 10 && first <= 60, "the first tick ran " + first);
        for (int i = 1; i < 50; i++) {
            int ran = tick(turns, few, 200_000);
            assertTrue(ran >= 150 && ran <= 256, "tick " + i + " ran " + ran);
        }
        IntSummaryStatistics counts = Arrays.stream(few).summaryStatistics();
        assertTrue(counts.getMax() - counts.getMin() <= 1, Arrays.toString(few));
    }

    @Test
    void whoRunsOutOfTurnCountsAsRun() {
        TaskTurns turns = new TaskTurns(100);
        int[] ran = new int[1_000];
        tick(turns, ran, Long.MAX_VALUE);
        for (int i = 0; i < 20; i++) {
            tick(turns, ran, 5_000_000);
        }

        // Room for 300, and 100 more run although it is not their turn.
        turns.begin(300_000);
        int waiting = 0;
        for (int i = 0; i < 1_000; i++) {
            if (!turns.next()) {
                waiting++;
            }
        }
        for (int i = 0; i < 100; i++) {
            turns.added();
        }
        assertEquals(waiting - 100, turns.waiting());

        // Twice the time for all who ran: judged by its turn alone, a task would seem to have become even slower.
        turns.end((1_000 - waiting + 100) * 2_000L);
        int next = tick(turns, ran, 300_000);
        assertTrue(next >= 180 && next <= 220);
    }
}
