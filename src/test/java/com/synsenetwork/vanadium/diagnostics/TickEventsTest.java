package com.synsenetwork.vanadium.diagnostics;

import com.synsenetwork.vanadium.concurrent.Interactions;
import com.synsenetwork.vanadium.tick.PreparationKind;
import com.synsenetwork.vanadium.tick.RegionGrid;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TickEventsTest {
    @Test
    void wavesAndPreparationsAreRecordedWithTheirShape() throws IOException {
        Path file = Files.createTempFile("vanadium-events", ".jfr");
        try {
            recordTick(file);
            List<RecordedEvent> events = RecordingFile.readAllEvents(file);
            RecordedEvent wave = single(events, "vanadium.Wave");
            assertEquals("BLOCK_ENTITY", wave.getString("stage"));
            assertEquals(3, wave.getInt("regions"));
            assertEquals(4, wave.getInt("tasks"));
            // Two workers plus the calling thread.
            assertEquals(3, wave.getInt("participants"));
            assertEquals(2, wave.getInt("isolation"));
            RecordedEvent preparation = single(events, "vanadium.Preparation");
            assertEquals("SPAWN_COUNTS", preparation.getString("kind"));
            assertEquals(5, preparation.getInt("jobs"));
            RecordedEvent tick = single(events, "vanadium.ServerTick");
            assertTrue(tick.getDuration().compareTo(wave.getDuration()) >= 0);
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** Records one tick with a wave and a preparation. */
    private static void recordTick(Path file) throws IOException {
        try (WorkerPool pool = new WorkerPool(2); Recording recording = new Recording()) {
            recording.enable("vanadium.Wave");
            recording.enable("vanadium.Preparation");
            recording.enable("vanadium.ServerTick");
            recording.start();
            ServerTickEvent tick = new ServerTickEvent();
            tick.begin();
            TickScheduler scheduler = new TickScheduler(pool, new Interactions(pool), 2, null);
            RegionGrid grid = new RegionGrid(Stage.BLOCK_ENTITY);
            scheduler.begin(grid);
            Runnable nothing = () -> {
            };
            for (int chunkX : new int[]{0, 0, 4, 8}) {
                grid.enqueue(chunkX, 0, nothing);
            }
            scheduler.run(grid);
            scheduler.prepare(PreparationKind.SPAWN_COUNTS, Collections.nCopies(5, nothing));
            tick.commit();
            recording.stop();
            recording.dump(file);
        }
    }

    private static RecordedEvent single(List<RecordedEvent> events, String name) {
        List<RecordedEvent> named =
                events.stream().filter(event -> event.getEventType().getName().equals(name)).toList();
        assertEquals(1, named.size(), name);
        return named.getFirst();
    }
}
