package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * {@code /vanadium status} on a running server: only operators have it, and while a turn is held on its worker it names
 * that turn and its worker, with a time that grows. An owner with the same home has its turns meanwhile. It also says
 * how long the turns of the mobs waited for a worker.
 */
final class StatusChecks {
    private static final String COMMAND = "vanadium status";

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_status_checks", "release");

    private static final Pattern LONGEST = Pattern.compile(
            "longest (?<time>\\d+\\.\\d) (?<unit>ms|s) on worker (?<worker>\\d+): " + HeldTurn.NAME);
    /** The mobs are among the others. */
    private static final Pattern WAITS = Pattern.compile(
            "Wait before a turn, p99: connections [^,]+, players [^,]+, others \\d+\\.\\d m?s, long work ");
    private static final Pattern WORLDS = Pattern.compile("Worlds: (?<worlds>\\d+) · mobs on workers: (?<mobs>\\d+)");

    /** Lasts until its release. */
    private static final class HeldTurn implements Turn {
        private static final String NAME = "the held turn of the status checks";

        private final CountDownLatch released = new CountDownLatch(1);

        /** -1 before it runs. */
        private volatile int worker = -1;

        @Override
        public void run(TurnHandle handle, int worker) {
            this.worker = worker;
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held turn was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held turn was interrupted", e);
            }
        }

        @Override
        public String toString() {
            return NAME;
        }
    }

    /** Takes what the command says instead of a console or a player. */
    private static final class Listener implements CommandSource {
        private final List<String> messages = new ArrayList<>();

        @Override
        public void sendSystemMessage(Component message) {
            this.messages.add(message.getString());
        }

        @Override
        public boolean acceptsSuccess() {
            return true;
        }

        @Override
        public boolean acceptsFailure() {
            return true;
        }

        @Override
        public boolean shouldInformAdmins() {
            return false;
        }
    }

    private final MinecraftServer server;
    private final HeldTurn held = new HeldTurn();
    private final AtomicInteger neighbourTurns = new AtomicInteger();

    /** From the steps on that admit them. */
    private @Nullable TurnHandle heldOwner;
    private @Nullable TurnHandle neighbour;

    /** What the first status that named the held turn said of its time. */
    private double firstMillis;

    StatusChecks(MinecraftServer server) {
        this.server = server;
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.held.released.countDown());
    }

    /** After the steps of {@link IndependenceChecks}, whose mobs have turns. */
    void schedule(TickedChecks checks) {
        checks.then("status: only operators have the command", this::checkPermission);
        checks.await("status: it counts the worlds and the mobs with turns", LIMIT, this::countsWorlds);
        // It covers the time since the last status, in which no mob may have had a turn.
        checks.await("status: it says how long turns waited", LIMIT, () -> WAITS.matcher(this.status()).find());

        checks.then("status: hold a turn", () -> {
            this.heldOwner = Objects.requireNonNull(pool().admit(TurnPriority.ORDINARY, 0, this.held));
            this.heldOwner.signal();
        });
        // The pool lists a turn a moment before it runs.
        checks.await("status: the turn is held", LIMIT, () -> this.held.worker >= 0);
        checks.await("status: it names the held turn and its worker", LIMIT, () -> {
            this.firstMillis = this.heldMillis();
            return this.firstMillis > 0;
        });
        checks.then("status: give the same worker another owner", () -> {
            this.neighbour = Objects.requireNonNull(pool().admit(TurnPriority.ORDINARY, this.held.worker,
                    (_, _) -> this.neighbourTurns.incrementAndGet()));
            this.neighbour.signal();
        });
        checks.await("status: the held turn's time grows while the other owner has its turns", LIMIT, () ->
                this.neighbourTurns.get() > 0 && this.heldMillis() > this.firstMillis);

        checks.then("status: release the turn", () -> {
            this.held.released.countDown();
            Objects.requireNonNull(this.heldOwner).retire();
            Objects.requireNonNull(this.neighbour).retire();
        });
        checks.await("status: it no longer names the turn", LIMIT, () -> !this.status().contains(HeldTurn.NAME));
    }

    private void checkPermission() {
        List<String> refusal = this.run(LevelBasedPermissionSet.MODERATOR);
        check(!refusal.isEmpty() && refusal.stream().noneMatch(line -> line.contains("Workers:")),
                () -> "a moderator got " + refusal);
        this.status();
    }

    private boolean countsWorlds() {
        Matcher worlds = WORLDS.matcher(this.status());
        check(worlds.find(), "the status has no worlds");

        int levels = 0;
        for (Object _ : this.server.getAllLevels()) {
            levels++;
        }
        int expected = levels;
        check(Integer.parseInt(worlds.group("worlds")) == expected,
                () -> "the status has " + worlds.group("worlds") + " worlds of " + expected);
        return Integer.parseInt(worlds.group("mobs")) > 0;
    }

    /** How long the held turn has run in the words of the status, or 0 if another turn is the longest. */
    private double heldMillis() {
        Matcher longest = LONGEST.matcher(this.status());
        if (!longest.find()) {
            return 0;
        }

        check(Integer.parseInt(longest.group("worker")) == this.held.worker + 1,
                () -> "the status has the held turn on worker " + longest.group("worker"));
        double time = Double.parseDouble(longest.group("time"));
        return longest.group("unit").equals("s") ? TimeUnit.SECONDS.toMillis(1) * time : time;
    }

    /** What an operator gets, in one message. */
    private String status() {
        List<String> messages = this.run(LevelBasedPermissionSet.GAMEMASTER);
        check(messages.size() == 1 && messages.getFirst().contains("Workers:"),
                () -> "an operator got " + messages);
        return messages.getFirst();
    }

    private List<String> run(PermissionSet permissions) {
        Listener listener = new Listener();
        this.server.getCommands().performPrefixedCommand(new CommandSourceStack(listener, Vec3.ZERO, Vec2.ZERO,
                this.server.overworld(), permissions, Component.literal("StatusChecks"), this.server), COMMAND);
        return listener.messages;
    }

    private static TurnPool pool() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server").turns();
    }
}
