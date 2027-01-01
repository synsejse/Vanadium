package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.hubbench.MobStalls.Stall;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.ItemTaken;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.TestClient;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * A survival player of the hub: walks in a circle, breaks the grass in its middle once a second and hits an animal once
 * a second if there is one in reach. Keeps what its client got to see as counts and {@link Distribution}s, and reads
 * each observation once. The thread of {@link HubPlayers}, except for {@link #aim}.
 */
final class HubPlayer {
    /** In blocks. The grass stays in reach. */
    private static final double WALK_RADIUS = 1;

    /** From one step to the next: a client tick, at a player's walking speed. */
    private static final long STEP_NANOS = TimeUnit.MILLISECONDS.toNanos(50);
    private static final double STEP_ANGLE = 4.317 / 20 / WALK_RADIUS;

    private static final long ACTION_NANOS = TimeUnit.SECONDS.toNanos(1);

    /** What comes later than this after the start of a stall was hardly on its way before. Chosen, not measured. */
    private static final long IN_FLIGHT_NANOS = TimeUnit.MILLISECONDS.toNanos(20);

    /** Far enough from what the view has forgotten, however fast more comes. */
    private static final int MAX_BACKLOG = ClientView.CAPACITY / 2;

    private static final int NONE = 0;

    private final String name;
    private final TestClient client;
    private final ClientView view;

    /** Null where no turn can be held. */
    private final @Nullable MobStalls stalls;

    /** The middle of the circle, on the ground. */
    private final Vec3 home;
    private final BlockPos grass;

    private HubPlayers.Stage stage = HubPlayers.Stage.WARMUP;
    private double angle;
    private long nextStep;
    private long nextBreak;
    private long nextAttack;

    /** The network ID of an animal in reach, or {@link #NONE}. The server thread sets it. */
    private volatile int target = NONE;

    /** The block action that has no answer yet, or {@link #NONE}. */
    private int breaking = NONE;
    private long breakNanos;
    private boolean breakMeasured;

    /** The number of the next observation to read. */
    private long cursor;
    private long lastRead;

    /** Of the current read, by {@link #note}. */
    private final Predicate<Observation> note = this::note;
    private long noted;
    private int moves;
    private int mobMoves;
    private boolean watchesMobs;
    private int acknowledged;

    /** The stall that the next two are about, or null. */
    private @Nullable Stall stall;
    private boolean watched;
    private boolean sawMob;

    /** The rest counts only during the measured time. */
    private long lastMove;
    private final Distribution moveGaps = new Distribution();
    private final Distribution answers = new Distribution();
    private long totalMoves;
    private int breaks;
    private int attacks;
    private int corrections;
    private int itemsTaken;

    /** Observations that came too fast to be read, and block actions whose answer may have been among them. */
    private long skipped;
    private int lostAnswers;

    private int watchedStalls;
    private int seenStalls;
    private int answersInStalls;

    HubPlayer(String name, TestClient client, Vec3 home, @Nullable MobStalls stalls) {
        this.name = name;
        this.client = client;
        this.view = client.view();
        this.home = home;
        this.grass = BlockPos.containing(home);
        this.stalls = stalls;
    }

    String name() {
        return this.name;
    }

    Vec3 home() {
        return this.home;
    }

    BlockPos grass() {
        return this.grass;
    }

    ClientView view() {
        return this.view;
    }

    /** What to hit next. Server thread. */
    void aim(int animal) {
        this.target = animal;
    }

    /** @param phase from 0 to 1, when in each second it acts, so that not all do at once */
    void start(long now, double phase) {
        this.cursor = this.view.mark();
        this.lastRead = now;
        this.nextStep = now + (long) (phase * STEP_NANOS);
        this.nextBreak = now + (long) (phase * ACTION_NANOS);
        this.nextAttack = this.nextBreak + ACTION_NANOS / 2;
    }

    void step(HubPlayers.Stage stage) {
        this.view.checkConnected();
        if (stage != this.stage) {
            this.enter(stage);
        }
        this.read();
        if (stage != HubPlayers.Stage.DRAIN) {
            this.act(System.nanoTime());
        }
    }

    private void enter(HubPlayers.Stage stage) {
        long now = System.nanoTime();
        if (this.stage == HubPlayers.Stage.MEASURE) {
            // The last gap has no end yet, and may be the longest.
            this.moveGaps.add(now - this.lastMove);
        }
        this.lastMove = now;
        this.stage = stage;
    }

    private void read() {
        Stall current = this.stalls == null ? null : this.stalls.current();
        if (current != this.stall) {
            this.endStall();
            this.stall = current;
        }
        this.skipBacklog();

        this.noted = 0;
        this.moves = 0;
        this.mobMoves = 0;
        this.watchesMobs = current != null && this.lastRead - current.startNanos >= IN_FLIGHT_NANOS;
        this.view.find(this.cursor, Observation.class, this.note);
        this.cursor += this.noted;
        long now = System.nanoTime();
        this.lastRead = now;

        boolean inStall = current != null && !current.isOver();
        if (this.watchesMobs && inStall) {
            this.watched = true;
            this.sawMob |= this.mobMoves > 0;
        }
        if (this.stage == HubPlayers.Stage.MEASURE && this.moves > 0) {
            this.totalMoves += this.moves;
            this.moveGaps.add(now - this.lastMove);
            this.lastMove = now;
        }
        if (this.breaking != NONE && this.acknowledged >= this.breaking) {
            this.breaking = NONE;
            if (this.breakMeasured) {
                this.answers.add(now - this.breakNanos);
                this.answersInStalls += inStall && this.breakNanos - current.startNanos > 0 ? 1 : 0;
            }
        }
    }

    /** The view keeps only so many observations, and asking for older ones fails. */
    private void skipBacklog() {
        long backlog = this.view.mark() - this.cursor;
        if (backlog <= MAX_BACKLOG) {
            return;
        }

        this.skipped += backlog;
        this.cursor += backlog;
        if (this.breaking != NONE) {
            this.breaking = NONE;
            this.lostAnswers++;
        }
    }

    /** Wants none, so that the view hands on all of them without a copy. Holds the view's lock. */
    private boolean note(Observation observation) {
        this.noted++;
        boolean measured = this.stage == HubPlayers.Stage.MEASURE;
        switch (observation) {
            case EntityMoved move -> {
                this.moves++;
                if (this.watchesMobs && this.isOtherMob(move.entity())) {
                    this.mobMoves++;
                }
            }
            case ActionsAcknowledged answer -> this.acknowledged = Math.max(this.acknowledged, answer.sequence());
            case PlayerPlaced _ when measured -> this.corrections++;
            case ItemTaken taken when measured && taken.collector() == this.view.player() ->
                    this.itemsTaken += taken.amount();
            default -> {
            }
        }
        return false;
    }

    private boolean isOtherMob(int entity) {
        Stall held = this.stall;
        KnownEntity known = this.view.entity(entity);
        return held != null && entity != held.entity && known != null
                && (known.type() == EntityTypes.PIG || known.type() == EntityTypes.COW);
    }

    /** Counts the stall that was watched, if any. Also after the last one. */
    void endStall() {
        if (this.watched) {
            this.watchedStalls++;
            this.seenStalls += this.sawMob ? 1 : 0;
        }
        this.stall = null;
        this.watched = false;
        this.sawMob = false;
    }

    private void act(long now) {
        boolean measured = this.stage == HubPlayers.Stage.MEASURE;
        if (now - this.nextStep >= 0) {
            this.nextStep = now + STEP_NANOS;
            this.angle += STEP_ANGLE;
            Vec3 to = this.home.add(WALK_RADIUS * Math.cos(this.angle), 0, WALK_RADIUS * Math.sin(this.angle));
            this.client.move(to, (float) (Math.toDegrees(this.angle) % 360), 0, true);
        }

        if (now - this.nextBreak >= 0 && this.breaking == NONE) {
            this.nextBreak = now + ACTION_NANOS;
            this.breakMeasured = measured;
            this.breaks += measured ? 1 : 0;
            this.breakNanos = System.nanoTime();
            this.breaking = this.client.startBreaking(this.grass, Direction.UP);
        }

        int animal = this.target;
        if (now - this.nextAttack >= 0 && animal != NONE) {
            this.nextAttack = now + ACTION_NANOS;
            this.target = NONE;
            this.attacks += measured ? 1 : 0;
            this.client.attack(animal);
        }
    }

    boolean waitsForAnswer() {
        return this.breaking != NONE;
    }

    Distribution moveGaps() {
        return this.moveGaps;
    }

    Distribution answers() {
        return this.answers;
    }

    int watchedStalls() {
        return this.watchedStalls;
    }

    int seenStalls() {
        return this.seenStalls;
    }

    int answersInStalls() {
        return this.answersInStalls;
    }

    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("name", this.name);
        json.addProperty("entityMoves", this.totalMoves);
        json.add("entityMoveGap", this.moveGaps.millis());
        json.add("blockAnswer", this.answers.millis());
        json.addProperty("breaksSent", this.breaks);
        json.addProperty("unanswered", this.breakMeasured && this.waitsForAnswer() ? 1 : 0);
        json.addProperty("attacksSent", this.attacks);
        json.addProperty("itemsTaken", this.itemsTaken);
        json.addProperty("corrections", this.corrections);
        json.addProperty("skippedObservations", this.skipped);
        json.addProperty("lostAnswers", this.lostAnswers);
        if (this.stalls != null) {
            json.addProperty("stallsWatched", this.watchedStalls);
            json.addProperty("stallsWithOtherMobMoves", this.seenStalls);
        }
        return json;
    }
}
