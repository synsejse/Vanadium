package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.HostileTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.animal.feline.Cat;
import net.minecraft.world.entity.monster.Creeper;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Creepers hunt a connected player at negative coordinates, and two other clients watch. While one creeper's turn is
 * held on its worker, another comes to the player by its own turns and explodes for vanilla. Then the held one is lit,
 * and its fuse burns down while its turn is still stuck. A third loses its prey with the fuse half burnt, hunts on with
 * its turns while that comes back, and explodes the second time. A cat gives the last one to vanilla in the middle of
 * the hunt. Each fuse burns as long as vanilla's, and nobody explodes twice.
 */
final class CreeperChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. No creeper starts within the reach of a blast at the prey. */
    private static final Vec3 PREY = new Vec3(-38.5, 0, 48.5);
    private static final Vec3 HUNTER = new Vec3(-26.5, 0, 48.5);
    private static final Vec3 HELD = new Vec3(-26.5, 0, 43.5);

    /** Within a blast of the held creeper, but not near enough to light it, and not where its held turn goes. */
    private static final Vec3 BESIDE_HELD = new Vec3(-22.5, 0, 43.5);

    /** Too far from a creeper beside {@link #PREY} for its fuse, and near enough for its hunt. */
    private static final Vec3 ESCAPE = new Vec3(-24.5, 0, 50.5);
    private static final List<Vec3> OBSERVERS = List.of(new Vec3(-32.5, 0, 56.5), new Vec3(-30.5, 0, 56.5));

    /** From the creeper to the cat, in blocks, and how far it has to run. */
    private static final Vec3 CAT = new Vec3(-3, 0, 0);
    private static final double FLIGHT = 5.0;

    /** More than could be told from a push. In blocks. */
    private static final double MIN_APPROACH = 3.0;

    /** Vanilla's fuse begins at 3 blocks, and a creeper walks a little between two looks at the distance. */
    private static final double MAX_HANDOFF_DISTANCE = 4.0;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** Vanilla's, and what its client sees of it: {@code Creeper.getSwelling} is 1 two ticks before the end. */
    private static final int FUSE_TICKS = 30;
    private static final int SWELLING_TICKS = FUSE_TICKS - 2;

    /** Enough that it is still coming back when the creeper has its turns again. */
    private static final int HALF_BURNT = FUSE_TICKS / 2;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_creeper_checks", "release");

    /** A client that watches, and what to give back to its player. */
    private static final class Observer {
        private final TestClient client;
        private final ServerPlayer player;
        private final Vec3 home;
        private final boolean invulnerable;

        /** What the client is asked about came after this. */
        private long mark;

        private Observer(TestClient client, ServerPlayer player) {
            this.client = client;
            this.player = player;
            this.home = player.position();
            this.invulnerable = player.isPermanentlyInvulnerable();
            this.mark = client.view().mark();
        }

        /** The first such observation since the mark, or null. */
        private <T extends Observation> @Nullable T find(Class<T> type, Predicate<T> wanted) {
            this.client.view().checkConnected();
            return this.client.view().find(this.mark, type, wanted);
        }
    }

    /** What has become of a creeper, as seen after each tick. */
    private static final class Life {
        private final Creeper creeper;

        /** The nearest that it came to the prey while its turns hunted, in blocks. */
        private double nearestWithTurns = Double.MAX_VALUE;

        /** After how many ticks it had turns and a fuse that was coming back. */
        private int coolingWithTurns;

        /** The game time at which its fuse was lit last. */
        private long litAt;
        private int swell;
        private int swellDir = -1;

        /** How often it has exploded, and how many ticks after it was lit last. */
        private int blasts;
        private long burnt;

        /** The first thing that went wrong, or null. */
        private @Nullable String fault;

        private Life(Creeper creeper) {
            this.creeper = creeper;
        }

        private void fail(String fault) {
            if (this.fault == null) {
                this.fault = fault;
            }
        }
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;
    private final HostileTrace trace;
    private final Life held;
    private final HeldMobTurn heldTurn;

    /** Those that are or were in the level. */
    private final List<Life> lives = new ArrayList<>();

    /** From {@link #begin} on. */
    private List<Observer> observers = List.of();
    private TestClient hunted;
    private boolean mobGriefing = true;

    /** From the step that places the hunted player on. */
    private ServerPlayer prey;

    /** Of the current part. */
    private Life hunter;
    private Cat cat;

    /** The owner of the held turn, which has no turns any more when the turn is released. */
    private TurnHandle heldOwner;

    CreeperChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.trace = new HostileTrace(this.simulation());
        this.held = new Life(this.createCreeper(HELD));
        this.heldTurn = new HeldMobTurn(this.held.creeper.getUUID());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.heldTurn.release());
        ServerTickEvents.END_SERVER_TICK.register(_ -> this.lives.forEach(this::note));
        ServerLivingEntityEvents.ALLOW_DAMAGE.register((victim, source, _) ->
                !this.noteBlast(victim, source.getDirectEntity()));
    }

    private Creeper createCreeper(Vec3 spot) {
        Creeper creeper = Objects.requireNonNull(EntityTypes.CREEPER.create(this.level, EntitySpawnReason.COMMAND));
        creeper.snapTo(this.onGround(spot), 0, 0);
        return creeper;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses and brings back. */
    void schedule(TickedChecks checks) {
        checks.then("creepers: place the observers and connect their prey", this::begin);
        checks.await("creepers: the prey is in the game", LIMIT, () -> {
            this.hunted.view().checkConnected();
            return this.hunted.view().status() == ClientView.Status.READY;
        });
        checks.then("creepers: place the prey", () -> {
            this.prey = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName("Stalked"), "no prey");
            this.teleport(this.prey, this.onGround(PREY));
        });
        checks.await("creepers: everyone is there and the chunks tick", LIMIT, () ->
                this.observersAreAt(OBSERVERS.stream().map(this::onGround).toList())
                        && isAt(this.hunted, this.prey, this.onGround(PREY))
                        && Stream.of(PREY, HUNTER, HELD, BESIDE_HELD, ESCAPE).allMatch(spot ->
                                this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(spot)))));

        this.scheduleHunt(checks);
        this.scheduleLitWhileHeld(checks);
        this.scheduleEscape(checks);
        this.scheduleCat(checks);
        this.scheduleEnd(checks);
    }

    /** A creeper whose turn is stuck keeps no other from hunting, nor vanilla from exploding it. */
    private void scheduleHunt(TickedChecks checks) {
        checks.then("creepers: add one whose turn will be held", () -> {
            this.heldTurn.install(this.level);
            this.add(this.held);
        });
        checks.await("creepers: its turn is held", LIMIT, () -> this.heldTurn.held() != null);
        checks.then("creepers: add another one", () -> {
            this.noteHeldOwner();
            this.hunter = new Life(this.createCreeper(HUNTER));
            this.add(this.hunter);
        });
        this.awaitBlast(checks, "the other one", () -> this.hunter, this::checkHeld);
        checks.then("creepers: it came by its turns, and vanilla lit it beside the prey", () -> {
            this.checkBlast(this.hunter, FUSE_TICKS);
            check(this.heldTurn.turns(this.hunter.creeper.getUUID()) > 0, "no worker had a turn of the creeper");
            check(this.hunter.nearestWithTurns < MAX_HANDOFF_DISTANCE,
                    () -> "its turns only came to " + this.hunter.nearestWithTurns + " blocks from the prey");
        });
        checks.await("creepers: the observers saw it come", LIMIT, () -> {
            Vec3 start = this.onGround(HUNTER);
            return this.observers.stream().allMatch(observer -> findMove(observer, this.hunter, move ->
                    move.position().distanceTo(start) >= MIN_APPROACH) != null);
        });
    }

    /** The world has changed what the held turn goes by, so its move may never be seen. */
    private void scheduleLitWhileHeld(TickedChecks checks) {
        checks.then("creepers: light the one whose turn is held", () -> {
            this.checkHeld();
            this.teleport(this.prey, this.onGround(BESIDE_HELD));
            this.held.creeper.ignite();
        });
        this.awaitBlast(checks, "the held one", () -> this.held, () -> check(this.isHeldTurnRunning(),
                "the held turn ended before its release"));
        checks.then("creepers: release its turn", () -> {
            // It is lit at the beginning of a tick that burns already, unlike one that a goal lights.
            this.checkBlast(this.held, FUSE_TICKS - 1);
            this.heldTurn.release();
        });
        checks.await("creepers: the released turn has ended", LIMIT, () -> !this.isHeldTurnRunning());
        checks.then("creepers: bring the prey back", () ->
                this.teleport(this.prey, this.onGround(PREY)));
        checks.await("creepers: the prey is back", LIMIT, () ->
                isAt(this.hunted, this.prey, this.onGround(PREY)));
    }

    /** The fuse is in no published state, so the live creeper has to keep it across the handover and back. */
    private void scheduleEscape(TickedChecks checks) {
        checks.then("creepers: add one whose prey will escape", () -> {
            this.hunter = new Life(this.createCreeper(HUNTER));
            this.add(this.hunter);
        });
        checks.await("creepers: its fuse is half burnt", LIMIT, () -> this.hunter.swell >= HALF_BURNT);
        checks.then("creepers: let the prey escape", () -> {
            check(this.hunter.blasts == 0, "the creeper has exploded already");
            this.teleport(this.prey, this.onGround(ESCAPE));
        });
        checks.await("creepers: it has turns again while the fuse comes back", LIMIT,
                () -> this.hunter.coolingWithTurns > 0);
        this.awaitBlast(checks, "the one whose prey escaped", () -> this.hunter, () -> {
        });
        checks.then("creepers: the second fuse was a whole one, and nobody saw the held move", () -> {
            this.checkBlast(this.hunter, FUSE_TICKS);
            // The observers have heard of this blast, and so of everything that was sent before it.
            this.checkLives();
            for (Observer observer : this.observers) {
                observer.mark = observer.client.view().mark();
            }
        });
    }

    /** Vanilla's creepers flee before they hunt. */
    private void scheduleCat(TickedChecks checks) {
        checks.then("creepers: bring the prey back for the last one", () -> {
            this.teleport(this.prey, this.onGround(PREY));
            this.hunter = new Life(this.createCreeper(HUNTER));
            this.add(this.hunter);
        });
        checks.await("creepers: the last one hunts with its turns", LIMIT,
                () -> this.hunter.nearestWithTurns < Double.MAX_VALUE);
        checks.then("creepers: put a cat in its way", () -> {
            this.cat = Objects.requireNonNull(EntityTypes.CAT.create(this.level, EntitySpawnReason.COMMAND));
            this.cat.setNoAi(true);
            this.cat.snapTo(this.hunter.creeper.position().add(CAT), 0, 0);
            check(this.level.addFreshEntity(this.cat), "the cat was not added");
        });
        checks.await("creepers: vanilla makes it run away", LIMIT, () -> {
            check(this.hunter.blasts == 0, "the creeper went past the cat");
            return !this.trace.isAdopted(this.hunter.creeper) && this.hunter.creeper.distanceTo(this.cat) > FLIGHT;
        });
    }

    private void scheduleEnd(TickedChecks checks) {
        checks.then("creepers: the prey leaves, and the cat", () -> {
            this.hunted.close();
            this.cat.discard();
        });
        checks.await("creepers: the last one has turns and hunts nobody", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName("Stalked") == null
                        && this.trace.isAdopted(this.hunter.creeper) && this.trace.prey(this.hunter.creeper) == 0
                        && this.hunter.creeper.getTarget() == null);
        checks.then("creepers: remove it and put everything back", () -> {
            this.hunter.creeper.discard();
            check(!this.trace.isAdopted(this.hunter.creeper), "a removed creeper has turns");
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.level.getGameRules().set(GameRules.MOB_GRIEFING, this.mobGriefing, this.server);
            for (Observer observer : this.observers) {
                observer.player.setPermanentlyInvulnerable(observer.invulnerable);
                this.teleport(observer.player, observer.home);
            }
        });
        checks.await("creepers: the observers are back", LIMIT, () ->
                this.observersAreAt(this.observers.stream().map(observer -> observer.home).toList()));
        // They have got their teleport, and so everything that was sent before it.
        checks.then("creepers: nobody heard of the last one after its removal", () -> {
            this.checkLives();
            check(this.hunter.blasts == 0, "the creeper that ran away has exploded");
        });
    }

    /** The observers are no prey, so that the creepers have only one. No blast breaks the fixture's floor. */
    private void begin() {
        check(this.level.getDifficulty() != Difficulty.PEACEFUL, "the fixture's world has no hostile mobs");
        this.mobGriefing = this.level.getGameRules().get(GameRules.MOB_GRIEFING);
        this.level.getGameRules().set(GameRules.MOB_GRIEFING, false, this.server);

        List<Observer> watching = new ArrayList<>();
        for (TestClient client : this.independence.clients()) {
            int id = client.view().player();
            ServerPlayer player = this.server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            watching.add(new Observer(client, player));
            player.setPermanentlyInvulnerable(true);
        }
        this.observers = List.copyOf(watching);
        check(this.observers.size() == OBSERVERS.size(), "the clients are not connected");

        for (int i = 0; i < OBSERVERS.size(); i++) {
            this.teleport(this.observers.get(i).player, this.onGround(OBSERVERS.get(i)));
        }
        this.hunted = TestClient.connect("Stalked", this.server.getPort(), this.server.registryAccess());
    }

    private void add(Life life) {
        this.lives.add(life);
        check(this.level.addFreshEntity(life.creeper), "a creeper was not added");
    }

    /** After each tick, however few of them a step gets to see. */
    private void note(Life life) {
        Creeper creeper = life.creeper;
        if (creeper.isRemoved()) {
            return;
        }

        int swellDir = creeper.getSwellDir();
        int swell = Math.round(creeper.getSwelling(1.0F) * SWELLING_TICKS);
        if (life.swellDir < 0 && !creeper.isIgnited() && swell != Math.max(0, life.swell - 1)) {
            life.fail("had a fuse that went from " + life.swell + " to " + swell + " while it was out");
        }
        if (swellDir > 0 && life.swellDir < 0) {
            life.litAt = this.level.getGameTime();
        }
        life.swell = swell;
        life.swellDir = swellDir;

        if (!this.trace.isAdopted(creeper)) {
            return;
        }
        if (swellDir > 0) {
            life.fail("had turns while its fuse burnt");
        }
        if (swell > 0) {
            life.coolingWithTurns++;
        }
        if (this.trace.prey(creeper) == this.prey.getId()) {
            life.nearestWithTurns = Math.min(life.nearestWithTurns, creeper.distanceTo(this.prey));
        }
    }

    /** In the tick of a blast. Returns whether it is one of these creepers', which then hurts nobody. */
    private boolean noteBlast(LivingEntity victim, @Nullable Entity source) {
        for (Life life : this.lives) {
            if (life.creeper != source) {
                continue;
            }
            // A blast reaches each entity once.
            if (victim == this.prey) {
                life.blasts++;
                life.burnt = this.level.getGameTime() - life.litAt;
                if (this.trace.isAdopted(life.creeper)) {
                    life.fail("exploded while it had turns");
                }
            }
            return true;
        }
        return false;
    }

    /** @param meanwhile what has to hold until then */
    private void awaitBlast(TickedChecks checks, String which, Supplier<Life> life, Runnable meanwhile) {
        checks.await("creepers: " + which + " explodes, and the observers lose it", LIMIT, () -> {
            meanwhile.run();
            Creeper creeper = life.get().creeper;
            return creeper.isRemoved() && this.observers.stream().allMatch(observer ->
                    observer.find(EntityRemoved.class, removal -> removal.entity() == creeper.getId()) != null);
        });
    }

    private void checkBlast(Life life, int fuseTicks) {
        check(life.blasts == 1, () -> "the creeper exploded " + life.blasts + " times");
        check(life.burnt == fuseTicks, () -> "its fuse burnt for " + life.burnt + " ticks");
        check(!this.trace.isAdopted(life.creeper), "the creeper has turns after its explosion");
    }

    /** Nothing that was noted of any creeper is wrong, and no client was told of one that it didn't have. */
    private void checkLives() {
        for (Life life : this.lives) {
            check(life.fault == null, () -> life.creeper + " " + life.fault);
            check(this.observers.stream().allMatch(observer -> observer.find(UnknownEntity.class, unknown ->
                            unknown.entity() == life.creeper.getId()) == null),
                    () -> "a client was told of " + life.creeper + ", which it didn't have");
        }
        check(!this.sawHeldMove(), "a client saw the move of a turn that was never published");
    }

    /** The turn has not ended, and its move is nowhere to be seen. */
    private void checkHeld() {
        this.heldTurn.checkHeldAlone();
        check(this.trace.isAdopted(this.held.creeper), "the held creeper has gone back to vanilla");
        check(this.held.creeper.position().distanceTo(this.plannedMove()) >= SAME_PLACE,
                "the level has the creeper where its unpublished turn wants it");
        check(!this.sawHeldMove(), "a client saw the creeper's move before it was published");
    }

    private Vec3 plannedMove() {
        return Objects.requireNonNull(this.heldTurn.held(), "no turn is held").planned();
    }

    private boolean sawHeldMove() {
        Vec3 planned = this.plannedMove();
        return this.observers.stream().anyMatch(observer -> findMove(observer, this.held, move ->
                move.position().distanceTo(planned) < SAME_PLACE) != null);
    }

    private void noteHeldOwner() {
        Thread worker = Objects.requireNonNull(this.heldTurn.held(), "no turn is held").worker();
        this.heldOwner = runningTurns().stream().filter(turn -> turn.thread() == worker).findFirst()
                .orElseThrow().handle();
    }

    private boolean isHeldTurnRunning() {
        return runningTurns().stream().anyMatch(turn -> turn.handle() == this.heldOwner);
    }

    private static List<TurnPool.RunningTurn> runningTurns() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server").turns().runningTurns();
    }

    private void teleport(ServerPlayer player, Vec3 spot) {
        check(player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                "a player was not placed");
    }

    private boolean observersAreAt(List<Vec3> spots) {
        boolean there = true;
        for (int i = 0; i < spots.size(); i++) {
            there &= isAt(this.observers.get(i).client, this.observers.get(i).player, spots.get(i));
        }
        return there;
    }

    private static boolean isAt(TestClient client, ServerPlayer player, Vec3 spot) {
        ClientView view = client.view();
        view.checkConnected();
        return view.status() == ClientView.Status.READY && player.position().distanceTo(spot) < SAME_PLACE
                && view.placement().position().distanceTo(spot) < SAME_PLACE;
    }

    /** The creeper's first such move, or null. */
    private static @Nullable EntityMoved findMove(Observer observer, Life life, Predicate<EntityMoved> wanted) {
        return observer.find(EntityMoved.class, move ->
                move.entity() == life.creeper.getId() && wanted.test(move));
    }
}
