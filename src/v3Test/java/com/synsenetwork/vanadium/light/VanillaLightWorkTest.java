package com.synsenetwork.vanadium.light;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class VanillaLightWorkTest {
    private static final long[] HERE = {ChunkPos.pack(-1, 3)};
    private static final long[] THERE = {ChunkPos.pack(0, 3)};

    private final VanillaLightWork work = new VanillaLightWork();

    /** What Minecraft's engine has in its list. */
    private final List<String> tasks = new ArrayList<>();

    /** A task is outstanding on its way to the list, in the list and until its batch is over. */
    @Test
    void aTaskCountsUntilItsBatchIsOver() {
        int before = this.work.submitted(HERE);
        Runnable list = this.work.submit(HERE[0], () -> this.tasks.add("here"));
        assertNotEquals(before, this.work.submitted(HERE));
        assertFalse(this.work.isSettled(HERE));

        list.run();
        assertEquals(List.of("here"), this.tasks);
        assertFalse(this.work.isSettled(HERE));

        this.work.complete(0);
        assertTrue(this.work.isSettled(HERE));
        assertNotEquals(before, this.work.submitted(HERE));
    }

    @Test
    void aBatchCompletesOnlyTheFirstTasks() {
        Runnable here = this.work.submit(HERE[0], () -> this.tasks.add("here"));
        Runnable there = this.work.submit(THERE[0], () -> this.tasks.add("there"));
        there.run();
        here.run();

        this.work.complete(1);
        assertTrue(this.work.isSettled(THERE));
        assertFalse(this.work.isSettled(HERE));
        this.work.complete(0);
        assertTrue(this.work.isSettled(HERE));
    }

    @Test
    void checksWithoutATaskLeaveNothingToDo() {
        int before = this.work.submitted(HERE);
        this.work.addChecked(HERE[0]);
        assertNotEquals(before, this.work.submitted(HERE));
        assertTrue(this.work.isSettled(HERE));
    }
}
