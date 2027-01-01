package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.world.phys.Vec3;

import java.util.concurrent.TimeUnit;

/**
 * The player who flies straight on above the Nether's roof, so that new terrain is always needed. Flies no further
 * than the chunks ahead are there, because Minecraft's server thread would wait for those around a player. The thread
 * of {@link HubPlayers}, except for {@link #allow}.
 */
final class Explorer {
    static final String NAME = "Explorer";

    /** Above everything that generates, where nothing hurts a survival player. */
    static final Vec3 START = new Vec3(8.5, 160, 8.5);

    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);

    /** In blocks: almost 10 a second, because a step waits for the next look at the clients. */
    private static final double STEP = 0.5;

    /** Towards positive x. In degrees. */
    private static final float YAW = -90;

    private final TestClient client;
    private final ClientView view;

    /** Whether the terrain ahead is there. The server thread sets it. */
    private volatile boolean allowed;

    private double x = START.x;
    private long nextStep;
    private long cursor;

    /** During the measured time. */
    private int steps;
    private int missedSteps;
    private int corrections;

    Explorer(TestClient client) {
        this.client = client;
        this.view = client.view();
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
            this.x = placed.placement().position().x;
            // It may have come after the mark, and must not count twice.
            this.cursor = this.view.mark();
            this.corrections += measured ? 1 : 0;
        }
        if (!this.allowed) {
            this.missedSteps += measured ? 1 : 0;
            return;
        }

        this.x += STEP;
        this.steps += measured ? 1 : 0;
        this.client.move(new Vec3(this.x, START.y, START.z), YAW, 0, false);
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
