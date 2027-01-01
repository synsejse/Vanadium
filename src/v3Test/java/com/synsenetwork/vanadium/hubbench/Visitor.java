package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The survival player who keeps leaving the server and logging in again, one connection at a time. Ending a connection
 * and joining take a while, so this one has a thread of its own and holds up neither the server nor
 * {@link HubPlayers}.
 *
 * <p>The server thread connects, starts and stops it, and reads the results after {@link #stop}.
 */
final class Visitor implements AutoCloseable {
    static final String NAME = "Visitor";

    /** From being in the game to leaving, and from being gone to the next login. */
    private static final Duration STAY = Duration.ofSeconds(5);
    private static final Duration AWAY = Duration.ofSeconds(1);

    /** Only ends a run that is stuck. */
    private static final Duration LIMIT = Duration.ofMinutes(1);

    /** Longer than {@link TestClient#close} may take. */
    private static final Duration STOP_LIMIT = Duration.ofSeconds(15);

    /** From one look at what the thread waits for to the next. */
    private static final long LOOK_MILLIS = 5;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private final Supplier<TestClient> connect;

    /** Named like the clients' own threads, whose CPU time it belongs to. */
    private final Thread thread = Thread.ofPlatform().daemon().name("Test client visits").unstarted(this::run);

    private volatile TestClient client;
    private volatile HubPlayers.Stage stage = HubPlayers.Stage.WARMUP;
    private volatile boolean stopped;
    private volatile @Nullable Throwable failure;

    /** Whether the server has the player. The server thread sets it. */
    private volatile boolean isPresent = true;

    /** Of the logins that began during the measured time. */
    private int offered;
    private int completed;
    private int samePlaceReturns;
    private final Distribution joinTimes = new Distribution();

    /** Connects for the first time. */
    Visitor(Supplier<TestClient> connect) {
        this.connect = connect;
        this.client = connect.get();
    }

    /** Of the last connection. */
    ClientView view() {
        return this.client.view();
    }

    /** Whether the first login is over. Fails if it was refused. */
    boolean isReady() {
        this.view().checkConnected();
        return this.view().status() == ClientView.Status.READY;
    }

    void notePresence(boolean isPresent) {
        this.isPresent = isPresent;
    }

    void start() {
        this.thread.start();
    }

    void enter(HubPlayers.Stage stage) {
        this.stage = stage;
    }

    /** Whether the last visit has begun and no other will. */
    boolean isDone() {
        return !this.thread.isAlive();
    }

    void checkRunning() {
        Throwable thrown = this.failure;
        if (thrown != null) {
            throw new IllegalStateException("the visitor of the hub failed", thrown);
        }
    }

    private void run() {
        try {
            while (this.stage != HubPlayers.Stage.DRAIN) {
                this.pause(STAY);
                if (this.stage != HubPlayers.Stage.DRAIN) {
                    this.returnToTheServer();
                }
            }
        } catch (Throwable t) {
            // A login that is cut short has failed too, but only because the run is over.
            if (!this.stopped) {
                this.failure = t;
            }
        }
    }

    private void returnToTheServer() throws InterruptedException {
        this.view().checkConnected();
        Vec3 left = this.view().placement().position();
        this.client.close();
        // Before that the server would throw the old connection out, or be full.
        this.awaitPresence(false);
        this.pause(AWAY);

        boolean measured = this.stage == HubPlayers.Stage.MEASURE;
        this.offered += measured ? 1 : 0;
        long begin = System.nanoTime();
        TestClient next = this.connect.get();
        this.client = next;
        next.view().awaitReady(LIMIT);
        if (measured) {
            this.joinTimes.add(System.nanoTime() - begin);
            this.completed++;
            boolean samePlace = next.view().placement().position().distanceTo(left) <= SAME_PLACE;
            this.samePlaceReturns += samePlace ? 1 : 0;
        }
        this.awaitPresence(true);
    }

    /** Ends early when nobody does anything new any more. */
    private void pause(Duration time) throws InterruptedException {
        long end = System.nanoTime() + time.toNanos();
        while (this.stage != HubPlayers.Stage.DRAIN && System.nanoTime() - end < 0) {
            Thread.sleep(LOOK_MILLIS);
        }
    }

    private void awaitPresence(boolean wanted) throws InterruptedException {
        long end = System.nanoTime() + LIMIT.toNanos();
        while (this.isPresent != wanted) {
            check(System.nanoTime() - end < 0, () -> "the server still " + (wanted ? "lacks " : "has ") + NAME);
            Thread.sleep(LOOK_MILLIS);
        }
    }

    /** Ends the thread, and a login that is under way with it. Any number of times. */
    void stop() {
        this.stopped = true;
        if (this.thread.getState() == Thread.State.NEW) {
            return;
        }

        this.thread.interrupt();
        try {
            check(this.thread.join(STOP_LIMIT), "the visitor of the hub did not stop");
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted while the visitor of the hub stopped", e);
        }
    }

    @Override
    public void close() {
        this.client.close();
    }

    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("loginsOffered", this.offered);
        json.addProperty("loginsCompleted", this.completed);
        json.addProperty("returnsToTheSamePlace", this.samePlaceReturns);
        json.add("loginToReady", this.joinTimes.millis());
        return json;
    }

    void checkWorked() {
        check(this.completed > 0, "nobody joined");
    }
}
