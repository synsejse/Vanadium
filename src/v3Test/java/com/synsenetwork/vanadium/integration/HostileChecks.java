package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.HostileTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two zombies hunt a connected player at negative coordinates, and two other clients watch. While one zombie's turn is
 * held on its worker, the other comes to the player and hits. It follows a teleport of the player, and the held turn
 * may not undo a teleport of its zombie. Vanilla gets a zombie in the middle of the hunt and goes on with it. At last
 * the player leaves, and a peaceful world removes the zombies. Every hit is checked against the live world.
 */
final class HostileChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, all below the roof. */
    private static final Vec3 PREY = new Vec3(-38.5, 0, 48.5);
    private static final Vec3 OTHER_PREY = new Vec3(-22.5, 0, 52.5);
    private static final Vec3 HUNTER = new Vec3(-26.5, 0, 48.5);
    private static final Vec3 HELD = new Vec3(-26.5, 0, 43.5);
    private static final Vec3 OTHER_HELD = new Vec3(-42.5, 0, 43.5);
    private static final List<Vec3> OBSERVERS = List.of(new Vec3(-32.5, 0, 56.5), new Vec3(-30.5, 0, 56.5));

    /** Keeps the zombies from burning, for which vanilla would get them. In blocks from the floor, both inclusive. */
    private static final BlockPos ROOF_START = new BlockPos(-46, 3, 36);
    private static final BlockPos ROOF_END = new BlockPos(-16, 3, 60);

    /** More than could still have been on its way to a client when the turn was held. In blocks. */
    private static final double MIN_APPROACH = 3.0;

    /** More than a zombie walks in the turns that a client can miss, and less than it is teleported. In blocks. */
    private static final double NEAR = 2.0;

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    /** From one hit of a zombie to its next, as in vanilla. */
    private static final int ATTACK_INTERVAL_TICKS = 20;

    /** The second one needs another turn and the cooldown. */
    private static final int HITS = 2;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_hostile_checks", "release");

    /**
     * A zombie has hurt the player.
     *
     * @param time    the level's game time
     * @param adopted whether the zombie had turns of its own
     * @param inReach whether the live zombie reached the live player
     */
    private record Hit(Zombie zombie, long time, boolean adopted, boolean inReach) {
    }

    /** What to give back to a player who watches. */
    private record Observer(TestClient client, ServerPlayer player, Vec3 home, boolean invulnerable) {
    }

    private final MinecraftServer server;
    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final int groundY;
    private final Zombie hunter;
    private final Zombie held;
    private final HeldMobTurn heldTurn;
    private final HostileTrace trace;
    private final List<Hit> hits = new ArrayList<>();

    /** From {@link #begin} on. */
    private List<Observer> observers = List.of();
    private TestClient hunted;
    private Difficulty difficulty = Difficulty.NORMAL;

    /** From the step that places the hunted player on. */
    private ServerPlayer prey;

    /** What the observers are asked about came after these, in their order. */
    private final long[] marks = new long[OBSERVERS.size()];
    private long huntedMark;

    /** How many hits there were when the steps last began to count. */
    private int hitsBefore;
    private int turnsBefore;

    HostileChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.independence = independence;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.hunter = this.createZombie(HUNTER);
        this.held = this.createZombie(HELD);
        this.heldTurn = new HeldMobTurn(this.held.getUUID());
        this.trace = new HostileTrace(this.simulation());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.heldTurn.release());
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, _, _, _) ->
                this.noteHit(entity, source.getEntity()));
    }

    private Zombie createZombie(Vec3 spot) {
        Zombie zombie = Objects.requireNonNull(EntityTypes.ZOMBIE.create(this.level, EntitySpawnReason.COMMAND));
        zombie.snapTo(this.onGround(spot), 0, 0);
        return zombie;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }

    /** After the steps of {@link IndependenceChecks}, whose clients it uses and brings back. */
    void schedule(TickedChecks checks) {
        checks.then("hostile: place the observers and connect their prey", this::begin);
        checks.await("hostile: the prey is in the game", LIMIT, () -> {
            this.hunted.view().checkConnected();
            return this.hunted.view().status() == ClientView.Status.READY;
        });
        checks.then("hostile: place the prey", () -> {
            this.prey = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName("Hunted"), "no prey");
            this.teleport(this.prey, this.onGround(PREY));
        });
        checks.await("hostile: everyone is there and the chunks tick", LIMIT, () ->
                this.observersAreAt(OBSERVERS.stream().map(this::onGround).toList())
                        && isAt(this.hunted, this.prey, this.onGround(PREY))
                        && this.level.isPositionEntityTicking(ROOF_START.above(this.groundY))
                        && this.level.isPositionEntityTicking(ROOF_END.above(this.groundY)));
        checks.then("hostile: build a roof", () -> this.fillRoof(Blocks.STONE));
        checks.await("hostile: it is dark below the roof", LIMIT, () ->
                Stream.of(PREY, OTHER_PREY, HUNTER, HELD, OTHER_HELD)
                        .noneMatch(spot -> this.level.canSeeSky(BlockPos.containing(this.onGround(spot)).above())));

        this.scheduleHeldTurn(checks);
        this.scheduleTeleports(checks);
        this.scheduleHandback(checks);
        this.scheduleEnd(checks);
    }

    /** The point of it all: a zombie whose turn is stuck keeps no other from hunting. */
    private void scheduleHeldTurn(TickedChecks checks) {
        checks.then("hostile: add two zombies", () -> {
            this.heldTurn.install(this.level);
            check(this.level.addFreshEntity(this.hunter), "the hunter was not added");
            check(this.level.addFreshEntity(this.held), "the other zombie was not added");
        });
        checks.await("hostile: one zombie's turn is held", LIMIT, () -> this.heldTurn.held() != null);
        checks.then("hostile: watch the other one", () -> {
            this.mark();
            this.huntedMark = this.hunted.view().mark();
            this.hitsBefore = this.hits.size();
            this.turnsBefore = this.heldTurn.turns(this.hunter.getUUID());
        });
        checks.await("hostile: the hunter comes to the player and hits", LIMIT, () -> {
            this.checkHeld();
            Vec3 start = this.onGround(HUNTER);
            return this.hitsOf(this.hunter, true) >= HITS
                    && this.heldTurn.turns(this.hunter.getUUID()) > this.turnsBefore
                    && this.trace.isAdopted(this.hunter) && this.trace.prey(this.hunter) == this.prey.getId()
                    && this.seenByAll(view -> this.findMove(view, this.hunter, move ->
                            move.position().distanceTo(start) >= MIN_APPROACH) != null)
                    // Vanilla tells a player who was hit of the push.
                    && this.hunted.view().find(this.huntedMark, EntityMotion.class, motion ->
                            motion.entity() == this.prey.getId()) != null;
        });
    }

    /** What the turns know of the player and of their own zombie is out of date at once. */
    private void scheduleTeleports(TickedChecks checks) {
        checks.then("hostile: teleport the prey", () -> {
            this.checkHeld();
            this.hitsBefore = this.hits.size();
            this.teleport(this.prey, this.onGround(OTHER_PREY));
        });
        checks.await("hostile: the hunter follows and hits again", LIMIT, () -> {
            this.checkHeld();
            return isAt(this.hunted, this.prey, this.onGround(OTHER_PREY)) && this.hitsOf(this.hunter, true) > 0;
        });

        Vec3 spot = this.onGround(OTHER_HELD);
        checks.then("hostile: teleport the zombie whose turn is held", () -> {
            this.checkHeld();
            this.held.teleportTo(spot.x, spot.y, spot.z);
        });
        checks.await("hostile: the teleport is published", LIMIT, () -> {
            this.heldTurn.checkHeldAlone();
            return this.trace.isAdopted(this.held) && this.trace.position(this.held).distanceTo(spot) < SAME_PLACE;
        });
        checks.then("hostile: release the turn from before the teleport", () -> {
            this.heldTurn.checkHeldAlone();
            this.mark();
            this.turnsBefore = this.heldTurn.turns(this.held.getUUID());
            this.hitsBefore = this.hits.size();
            this.heldTurn.release();
        });
        checks.await("hostile: the released zombie goes on from the teleport", LIMIT, () ->
                this.heldTurn.turns(this.held.getUUID()) > this.turnsBefore
                        && this.seenByAll(view -> this.findMove(view, this.held, _ -> true) != null));
        checks.await("hostile: it comes to the player and hits", LIMIT, () -> this.hitsOf(this.held, true) > 0);
        checks.then("hostile: nobody saw the move from before the teleport", () -> {
            Vec3 planned = this.plannedMove();
            check(this.seenByAll(view -> {
                EntityMoved first = Objects.requireNonNull(this.findMove(view, this.held, _ -> true));
                return first.position().distanceTo(spot) < NEAR && this.findMove(view, this.held, move ->
                        move.position().distanceTo(planned) < SAME_PLACE) == null;
            }), "the held turn undid the teleport");
        });
    }

    /** Vanilla's own goals go on with the hunt, and the turns after them. */
    private void scheduleHandback(TickedChecks checks) {
        checks.then("hostile: give the hunter a helmet, which its turns don't know", () -> {
            this.hitsBefore = this.hits.size();
            this.hunter.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET));
        });
        checks.await("hostile: vanilla has the hunter, with its prey", LIMIT, () -> {
            if (this.trace.isAdopted(this.hunter)) {
                return false;
            }
            check(this.hunter.getTarget() == this.prey, "the hunter forgot its prey on the way to vanilla");
            check(!this.hunter.isNoAi(), "the hunter has no AI");
            return true;
        });
        checks.await("hostile: the hunter hits for vanilla", LIMIT, () -> this.hitsOf(this.hunter, false) > 0);
        checks.then("hostile: take the helmet away", () -> {
            this.hitsBefore = this.hits.size();
            this.hunter.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
        });
        checks.await("hostile: the hunter hits for its turns again", LIMIT, () ->
                this.hitsOf(this.hunter, true) > 0);
    }

    private void scheduleEnd(TickedChecks checks) {
        checks.then("hostile: the prey leaves", () -> {
            this.checkHits();
            this.hunted.close();
        });
        checks.await("hostile: both zombies have turns and hunt nobody", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName("Hunted") == null
                        && this.huntsNobody(this.hunter) && this.huntsNobody(this.held));

        // Vanilla's despawning comes before the turns' part of a tick.
        checks.then("hostile: make the world peaceful", () -> {
            this.mark();
            this.server.setDifficulty(Difficulty.PEACEFUL, true);
        });
        checks.await("hostile: the zombies are gone", LIMIT, () ->
                this.hunter.isRemoved() && this.held.isRemoved() && this.seenByAll(view ->
                        view.entity(this.hunter.getId()) == null && view.entity(this.held.getId()) == null));
        checks.then("hostile: put everything back", () -> {
            check(!this.trace.isAdopted(this.hunter) && !this.trace.isAdopted(this.held),
                    "a removed zombie has turns");
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.server.setDifficulty(this.difficulty, true);
            this.fillRoof(Blocks.AIR);
            for (Observer observer : this.observers) {
                observer.player.setPermanentlyInvulnerable(observer.invulnerable);
                this.teleport(observer.player, observer.home);
            }
        });
        checks.await("hostile: the observers are back", LIMIT, () ->
                this.observersAreAt(this.observers.stream().map(Observer::home).toList()));
        // They have got their teleport, and so everything that was sent before it.
        checks.then("hostile: nobody heard of a zombie after its removal", () ->
                check(this.seenByAll(view -> view.find(this.markOf(view), UnknownEntity.class, unknown ->
                                unknown.entity() == this.hunter.getId()
                                        || unknown.entity() == this.held.getId()) == null),
                        "a client was told of a zombie that it didn't have"));
    }

    /** The observers are no prey, so that the zombies have only one. */
    private void begin() {
        this.difficulty = this.level.getDifficulty();
        check(this.difficulty != Difficulty.PEACEFUL, "the fixture's world has no hostile mobs");

        List<Observer> watching = new ArrayList<>();
        for (TestClient client : this.independence.clients()) {
            int id = client.view().player();
            ServerPlayer player = this.server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            watching.add(new Observer(client, player, player.position(), player.isPermanentlyInvulnerable()));
            player.setPermanentlyInvulnerable(true);
        }
        this.observers = List.copyOf(watching);
        check(this.observers.size() == OBSERVERS.size(), "the clients are not connected");

        for (int i = 0; i < OBSERVERS.size(); i++) {
            this.teleport(this.observers.get(i).player, this.onGround(OBSERVERS.get(i)));
        }
        this.hunted = TestClient.connect("Hunted", this.server.getPort(), this.server.registryAccess());
    }

    private void fillRoof(Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(ROOF_START.above(this.groundY), ROOF_END.above(this.groundY))) {
            this.level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    /** In the tick of the hit. Afterwards the player is as before it, so that any number of hits can follow. */
    private void noteHit(LivingEntity victim, @Nullable Entity attacker) {
        if (victim != this.prey || !(attacker instanceof Zombie zombie)
                || zombie != this.hunter && zombie != this.held) {
            return;
        }

        this.hits.add(new Hit(zombie, this.level.getGameTime(), this.trace.isAdopted(zombie),
                zombie.isWithinMeleeAttackRange(victim)));
        victim.setHealth(victim.getMaxHealth());
        // Otherwise one zombie's hits could hide all of the other's.
        victim.damageCooldownTime = 0;
    }

    /** How often the zombie has hit since the steps began to count, either for its turns or for vanilla. */
    private int hitsOf(Zombie zombie, boolean adopted) {
        int count = 0;
        for (Hit hit : this.hits.subList(this.hitsBefore, this.hits.size())) {
            count += hit.zombie == zombie && hit.adopted == adopted ? 1 : 0;
        }
        return count;
    }

    /** All hits were in reach and a cooldown apart, also where the zombie went to vanilla and back in between. */
    private void checkHits() {
        for (Zombie zombie : List.of(this.hunter, this.held)) {
            Hit last = null;
            for (Hit hit : this.hits) {
                if (hit.zombie != zombie) {
                    continue;
                }
                check(hit.inReach, () -> zombie + " hit from too far away: " + hit);
                long waited = last == null ? ATTACK_INTERVAL_TICKS : hit.time - last.time;
                check(waited >= ATTACK_INTERVAL_TICKS, () -> zombie + " hit again after " + waited + " ticks");
                last = hit;
            }
        }
    }

    /** The turn has not ended, and nothing of it is to be seen: neither its move nor a hit. */
    private void checkHeld() {
        this.heldTurn.checkHeldAlone();
        Vec3 planned = this.plannedMove();
        check(this.held.position().distanceTo(planned) >= SAME_PLACE,
                "the level has the zombie where its unpublished turn wants it");
        check(this.seenByAll(view -> this.findMove(view, this.held, move ->
                        move.position().distanceTo(planned) < SAME_PLACE) == null),
                "a client saw the zombie's move before it was published");
        check(this.hits.stream().noneMatch(hit -> hit.zombie == this.held), "a zombie hit while its turn was held");
    }

    private Vec3 plannedMove() {
        return Objects.requireNonNull(this.heldTurn.held(), "no turn is held").planned();
    }

    private boolean huntsNobody(Zombie zombie) {
        return this.trace.isAdopted(zombie) && this.trace.prey(zombie) == 0 && zombie.getTarget() == null;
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

    /** The zombie's first such move since the mark, or null. */
    private @Nullable EntityMoved findMove(ClientView view, Zombie zombie, Predicate<EntityMoved> wanted) {
        return view.find(this.markOf(view), EntityMoved.class, move ->
                move.entity() == zombie.getId() && wanted.test(move));
    }

    private void mark() {
        for (int i = 0; i < this.marks.length; i++) {
            this.marks[i] = this.observers.get(i).client.view().mark();
        }
    }

    private long markOf(ClientView view) {
        for (int i = 0; i < this.marks.length; i++) {
            if (this.observers.get(i).client.view() == view) {
                return this.marks[i];
            }
        }
        throw new IllegalArgumentException("no observer's view");
    }

    /** Whether it holds for both observers, who must be connected. */
    private boolean seenByAll(Predicate<ClientView> condition) {
        boolean seen = true;
        for (Observer observer : this.observers) {
            observer.client.view().checkConnected();
            seen &= condition.test(observer.client.view());
        }
        return seen;
    }
}
