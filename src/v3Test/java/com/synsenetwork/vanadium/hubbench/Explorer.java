package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.util.Mth;

import java.util.concurrent.TimeUnit;

/**
 * A player who flies straight on above the Nether's roof, so that new terrain is always needed. Flies no further
 * than the chunks ahead are there, because Minecraft's server thread would wait for those around a player. The thread
 * of {@link HubPlayers}, except for {@link #allow}.
 */
final class Explorer {
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /** In blocks: almost 10 a second, because a step waits for the next look at the clients. */
    private static final double STEP = 0.5;

    private final ExplorerRoute route;
    private final TestClient client;
    private final ClientView view;

    /** Whether the terrain ahead is there. The server thread sets it. */
    private volatile boolean allowed;

    /** In blocks along the route. */
    private double distance;
    private long nextStep;
    private long cursor;

    /** During the measured time. */
    private int steps;
    private int missedSteps;
    private int corrections;

    Explorer(ExplorerRoute route, TestClient client) {
        this.route = route;
        this.client = client;
        this.view = client.view();
    }

    ExplorerRoute route() {
        return this.route;
    }

    ClientView view() {
        return this.view;
    }

    /** Server thread. */
    void allow(boolean allowed) {
        this.allowed = allowed;
    }

    void start(long now) {
        this.nextStep = now;
        this.cursor = this.view.mark();
    }

    void step(HubPlayers.Stage stage) {
        this.view.checkConnected();
        long now = System.nanoTime();
        if (stage == HubPlayers.Stage.DRAIN || now - this.nextStep < 0) {
            return;
        }
        this.nextStep = now + STEP_NANOS;

        boolean measured = stage == HubPlayers.Stage.MEASURE;
        long mark = this.view.mark();
        PlayerPlaced placed = mark - this.cursor > ClientView.CAPACITY / 2 ? null
                : this.view.find(this.cursor, PlayerPlaced.class, _ -> true);
        this.cursor = mark;
        if (placed != null) {
            this.distance = this.route.distance(placed.placement().position());
            // It may have come after the mark, and must not count twice.
            this.cursor = this.view.mark();
            this.corrections += measured ? 1 : 0;
        }
        if (!this.allowed) {
            this.missedSteps += measured ? 1 : 0;
            return;
        }

        this.distance += STEP;
        this.steps += measured ? 1 : 0;
        this.client.move(this.route.at(this.distance), Mth.wrapDegrees(this.route.heading().toYRot()), 0, false);
    }

    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("blocksFlown", this.steps * STEP);
        json.addProperty("steps", this.steps);
        json.addProperty("stepsWithoutTerrainAhead", this.missedSteps);
        json.addProperty("corrections", this.corrections);
        return json;
    }
}
