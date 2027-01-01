package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class ExplorerProgressTest {
    /** Any moment, which {@code nanoTime} may also give below 0. */
    private static final long BEGIN = -TimeUnit.SECONDS.toNanos(1);

    private final ExplorerRoute route = ExplorerRoute.of(2).getLast();
    private final ExplorerProgress progress = new ExplorerProgress(this.route);

    private void endTick(double blocks, boolean terrainAhead, int millis) {
        this.progress.endTick(this.route.at(blocks), terrainAhead, terrainAhead, at(millis));
    }

    private static long at(int millis) {
        return BEGIN + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private JsonObject report() {
        JsonObject json = new JsonObject();
        this.progress.report(json);
        return json;
    }

    @Test
    void countsOnlyWhatHappensInTheMeasuredTime() {
        this.progress.noteGenerated(this.route.startChunk());
        this.progress.begin(this.route.at(100), BEGIN);
        this.progress.noteGenerated(this.route.ahead(this.route.startChunk(), 9));
        this.progress.noteGenerated(new ChunkPos(0, 0));
        this.endTick(112.5, true, 50);
        this.progress.end(at(50));
        this.progress.noteGenerated(this.route.ahead(this.route.startChunk(), 10));

        assertEquals(12.5, this.progress.blocksAccepted());
        assertEquals(1, this.report().get("newChunks").getAsLong());
        this.progress.checkWorked();
    }

    @Test
    void aWaitLastsUntilTheTerrainIsThere() {
        this.progress.begin(this.route.start(), BEGIN);
        this.endTick(0, false, 0);
        this.endTick(0, false, 50);
        this.endTick(0, true, 100);
        this.endTick(0.5, true, 150);
        this.endTick(0.5, false, 200);
        // Not over yet.
        this.progress.end(at(230));

        JsonObject report = this.report();
        assertEquals(5, report.get("ticks").getAsInt());
        assertEquals(2, report.get("ticksInPlayableTerrain").getAsInt());
        JsonObject waits = report.getAsJsonObject("waitForTerrain");
        assertEquals(2, waits.get("count").getAsLong());
        assertEquals(100, waits.get("maxMs").getAsDouble());
        assertEquals(65, waits.get("meanMs").getAsDouble());
    }

    @Test
    void failsForWhoStandsStillOrFindsNothingNew() {
        this.progress.begin(this.route.start(), BEGIN);
        this.progress.noteGenerated(this.route.startChunk());
        this.progress.end(at(50));
        assertThrows(AssertionError.class, this.progress::checkWorked);

        ExplorerProgress known = new ExplorerProgress(this.route);
        known.begin(this.route.start(), BEGIN);
        known.endTick(this.route.at(3), true, true, at(50));
        known.end(at(50));
        assertThrows(AssertionError.class, known::checkWorked);
    }
}
