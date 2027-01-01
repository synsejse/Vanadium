package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Everyone who is connected, and the one thread that acts for them and reads what their clients got. It does not wait
 * for the server thread, so the input keeps coming when that one is late. It looks at each client every few
 * milliseconds, which is how exact its times are; {@code pollInterval} in the result says how regular that was.
 *
 * <p>The server thread connects, starts and stops it, and reads the results after {@link #stop}.
 */
final class HubPlayers implements AutoCloseable {
    /** What the measured time is for the clients. */
    enum Stage {
        WARMUP, MEASURE,

        /** Nobody does anything new, and what is under way may still be answered. */
        DRAIN
    }

    private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(5);
    private static final Duration STOP_LIMIT = Duration.ofSeconds(10);

    private final MinecraftServer server;
    private final @Nullable MobStalls stalls;
    private final List<Vec3> homes;
    private final List<ExplorerRoute> routes;
    private final boolean isVisited;

    /** They don't change once the thread runs. */
    private final List<TestClient> clients = new ArrayList<>();
    private final List<HubPlayer> players = new ArrayList<>();
    private final List<Explorer> explorers = new ArrayList<>();

    /** Connects by themselves from {@link #start} on, so they aren't among the {@link #clients}. */
    private @Nullable Visitor visitor;

    private final Thread thread = Thread.ofPlatform().daemon().name(ProcessUsage.PLAYERS_THREAD).unstarted(this::run);
    private volatile Stage stage = Stage.WARMUP;
    private volatile boolean stopped;
    private volatile @Nullable Throwable failure;

    /** Set by a round of {@link Stage#DRAIN} that found every block action answered. */
    private volatile boolean drained;

    /** From one round to the next during the measured time. */
    private final Distribution pollIntervals = new Distribution();

    /**
     * @param stalls    null where no turn can be held
     * @param homes     where the players of the square walk, one each
     * @param routes    of the explorers, one each
     * @param isVisited whether there is a {@link Visitor}
     */
    HubPlayers(MinecraftServer server, @Nullable MobStalls stalls, List<Vec3> homes, List<ExplorerRoute> routes,
               boolean isVisited) {
        this.server = server;
        this.stalls = stalls;
        this.homes = homes;
        this.routes = routes;
        this.isVisited = isVisited;
    }

    /** Lets the next one join: the square's, then the explorers, then the visitor. Returns whether there was one. */
    boolean connectNext() {
        int next = this.players.size();
        if (next < this.homes.size()) {
            String name = "Hub" + (next + 1);
            this.players.add(new HubPlayer(name, this.connect(name), this.homes.get(next), this.stalls));
            return true;
        }
        if (this.explorers.size() < this.routes.size()) {
            ExplorerRoute route = this.routes.get(this.explorers.size());
            this.explorers.add(new Explorer(route, this.connect(route.name())));
            return true;
        }
        if (this.isVisited && this.visitor == null) {
            this.visitor = new Visitor(() ->
                    TestClient.connect(Visitor.NAME, this.server.getPort(), this.server.registryAccess()));
            return true;
        }
        return false;
    }

    private TestClient connect(String name) {
        TestClient client = TestClient.connect(name, this.server.getPort(), this.server.registryAccess());
        this.clients.add(client);
        return client;
    }

    List<HubPlayer> inHub() {
        return this.players;
    }

    /** Those who have joined. */
    List<Explorer> explorers() {
        return this.explorers;
    }

    /** Null if nobody visits, or before they joined. */
    @Nullable Visitor visitor() {
        return this.visitor;
    }

    /** Whether all who were connected to stay are in the game. Fails if one has lost the connection. */
    boolean areReady() {
        boolean ready = true;
        for (TestClient client : this.clients) {
            client.view().checkConnected();
            ready &= client.view().status() == ClientView.Status.READY;
        }
        return ready;
    }

    /** Lets them act, once all are in their places. */
    void start() {
        this.thread.start();
        if (this.visitor != null) {
            this.visitor.start();
        }
    }

    void enter(Stage stage) {
        this.stage = stage;
        if (this.visitor != null) {
            this.visitor.enter(stage);
        }
    }

    /** Whether nobody waits for an answer any more, and nobody will. */
    boolean isDrained() {
        return this.drained && (this.visitor == null || this.visitor.isDone());
    }

    /** Fails if one of the threads has. */
    void checkRunning() {
        Throwable thrown = this.failure;
        if (thrown != null) {
            throw new IllegalStateException("the players of the hub failed", thrown);
        }
        if (this.visitor != null) {
            this.visitor.checkRunning();
        }
    }

    private void run() {
        try {
            long last = System.nanoTime();
            for (int i = 0; i < this.players.size(); i++) {
                this.players.get(i).start(last, (double) i / this.players.size());
            }
            for (Explorer explorer : this.explorers) {
                explorer.start(last);
            }

            while (!this.stopped) {
                Stage stage = this.stage;
                long now = System.nanoTime();
                if (stage == Stage.MEASURE) {
                    this.pollIntervals.add(now - last);
                }
                last = now;
                this.step(stage);
                LockSupport.parkNanos(this, now + POLL_NANOS - System.nanoTime());
            }
            this.players.forEach(HubPlayer::endStall);
        } catch (Throwable t) {
            this.failure = t;
        }
    }

    private void step(Stage stage) {
        boolean answered = true;
        for (HubPlayer player : this.players) {
            player.step(stage);
            answered &= !player.waitsForAnswer();
        }
        for (Explorer explorer : this.explorers) {
            explorer.step(stage);
        }
        this.drained = stage == Stage.DRAIN && answered;
    }

    /** Ends the threads. The players stay connected. Any number of times. */
    void stop() {
        this.stopped = true;
        if (this.visitor != null) {
            this.visitor.stop();
        }
        if (this.thread.getState() == Thread.State.NEW) {
            return;
        }

        LockSupport.unpark(this.thread);
        try {
            check(this.thread.join(STOP_LIMIT), "the players of the hub did not stop");
        } catch (InterruptedException e) {
            throw new AssertionError("interrupted while the players of the hub stopped", e);
        }
    }

    /** Disconnects everyone. */
    @Override
    public void close() {
        this.clients.forEach(TestClient::close);
        if (this.visitor != null) {
            this.visitor.close();
        }
    }

    JsonObject report() {
        Distribution gaps = new Distribution();
        Distribution answers = new Distribution();
        int watched = 0;
        int seen = 0;
        int answered = 0;
        JsonArray each = new JsonArray();
        for (HubPlayer player : this.players) {
            gaps.addAll(player.moveGaps());
            answers.addAll(player.answers());
            watched += player.watchedStalls();
            seen += player.seenStalls();
            answered += player.answersInStalls();
            each.add(player.report());
        }

        JsonObject json = new JsonObject();
        json.add("entityMoveGap", gaps.millis());
        json.add("blockAnswer", answers.millis());
        if (this.stalls != null) {
            json.addProperty("stallsWatched", watched);
            json.addProperty("stallsWithOtherMobMoves", seen);
            json.addProperty("blockAnswersWithinAStall", answered);
        }
        json.add("pollInterval", this.pollIntervals.millis());
        json.add("each", each);
        return json;
    }
}
