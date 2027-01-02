package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.orb.OrbAccess;
import com.synsenetwork.vanadium.orb.OrbGate;
import com.synsenetwork.vanadium.orb.OrbProgress;
import com.synsenetwork.vanadium.orb.OrbTrace;
import com.synsenetwork.vanadium.orb.OrbTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantments;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Experience orbs fall, lie, get older and fly to players in turns of their own. While a worker is held with one orb's
 * turn and the server thread stands still, another orb flies to a player who has just come. Then the orb that is held
 * is pushed, merged, collected and unloaded with its chunk. Each time the old turn comes to nothing, and the players
 * get what the orbs were worth, once. Water hands an orb back to vanilla, and its time ends when it should.
 */
final class OrbChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. The player attracts the second orb from the near place, and never the first. */
    private static final Vec3 HELD = new Vec3(47.5, 0, 52.5);
    private static final Vec3 NEIGHBOUR = new Vec3(36.5, 0, 40.5);
    private static final Vec3 AWAY = new Vec3(47.5, 0, 40.5);
    private static final Vec3 NEAR = new Vec3(41.5, 0, 40.5);

    /** Close enough for the two to merge, and for the player to touch them from there without moving. */
    private static final Vec3 BESIDE_HELD = HELD.add(0.4, 0, 0);
    private static final Vec3 AT_HELD = HELD.add(1, 0, 0);

    /** Away from the players and from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, -20);
    private static final Vec3 IN_CHUNK = new Vec3(8.5, 0, 8.5);

    /** Around all places of orbs near the player, in blocks. */
    private static final double SCENE_MARGIN = 6;

    /** In blocks per tick. */
    private static final Vec3 PUSH = new Vec3(0.3, 0, 0);
    /** Less than the push makes of it, in blocks. */
    private static final double PUSHED_DISTANCE = 0.3;

    /** What an orb is worth. Vanilla repairs twice as much damage. */
    private static final int VALUE = 7;
    private static final int OTHER_VALUE = 3;
    private static final int DAMAGE = 100;
    private static final int REPAIRED = 2 * VALUE;

    /** Orbs only merge if their ids differ by a multiple of 40. Far from all ids that the server gives out. */
    private static final int SAME_GROUP = 40_000_000;

    /** In ticks, as vanilla has them. */
    private static final int LIFETIME = 6000;
    /** Long enough for an orb to get its own turns before. */
    private static final int TIME_LEFT = 40;

    /** How many turns an orb has to get while the server thread stands still, and how far it has to come, in blocks. */
    private static final int PAUSED_TURNS = 3;
    private static final double PAUSED_DISTANCE = 0.1;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_orb_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final OrbTurns turns;
    private final OrbTrace trace;

    /** Of the current part. The first is the one whose turns are held. */
    private final List<ExperienceOrb> orbs = new ArrayList<>();

    /** What the held orb was like, and the counts of the level. */
    private Vec3 heldAt = Vec3.ZERO;
    private int heldAge;
    private OrbProgress before = new OrbProgress(0, 0, 0, 0);

    /** Under the orb that gets wet. */
    private BlockState ground = Blocks.AIR.defaultBlockState();

    /** From {@link #borrowPlayer} on, with what to give back at the end: copies of all slots, and the experience. */
    private ServerPlayer player;
    private ClientView view;
    private Vec3 home;
    private final List<ItemStack> inventory = new ArrayList<>();
    private int homeLevel;
    private int homeTotal;
    private int homeScore;
    private float homeProgress;

    /** The player's points before an orb was collected. */
    private int points;

    /** @param independence has the players */
    OrbChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.turns = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .orbs();
        this.trace = new OrbTrace(this.turns);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    void schedule(TickedChecks checks) {
        checks.then("orbs: bring a player near", this::borrowPlayer);
        checks.await("orbs: the player is there", LIMIT, () -> this.isPlayerAt(AWAY) && this.isTicking(HELD)
                && this.isTicking(NEIGHBOUR));

        this.scheduleIndependence(checks);
        this.schedulePush(checks);
        this.scheduleMerge(checks);
        this.schedulePickup(checks);
        this.scheduleRepair(checks);
        this.scheduleWater(checks);
        this.scheduleExpiry(checks);
        checks.then("orbs: send the player back", this::returnPlayer);
        checks.await("orbs: the player is back", LIMIT, () -> this.isConfirmedAt(this.home));

        this.scheduleUnload(checks);
        checks.then("orbs: let all turns pass", () -> this.turns.setGate(OrbGate.OPEN));
    }

    /** The first orb stays held for {@link #schedulePush}. */
    private void scheduleIndependence(TickedChecks checks) {
        checks.then("held orb: add two", () -> {
            this.add(HELD, OTHER_VALUE);
            this.add(NEIGHBOUR, VALUE);
        });
        this.scheduleHold(checks, "held orb");
        checks.then("held orb: the other one flies to a player while the server thread stands still", () -> {
            ExperienceOrb neighbour = this.orbs.get(1);
            check(this.trace.hasTurns(neighbour), "the other orb has no turns");
            this.points = this.player.totalExperience;
            this.movePlayer(this.onGround(NEAR));
            int age = this.trace.age(neighbour);
            Vec3 position = neighbour.position();

            // As the next tick of the level does it, which doesn't come before the turns have gone on.
            this.turns.pump();
            Threads.await(() -> this.trace.age(neighbour) >= age + PAUSED_TURNS
                    && Objects.requireNonNull(this.trace.position(neighbour)).x > position.x + PAUSED_DISTANCE,
                    "the other orb does not fly to the player without the server thread");
            check(neighbour.position().equals(position), "a worker has moved the live orb");
            this.checkHeld();
        });
        checks.await("held orb: the player gets the other one", LIMIT, () -> {
            this.view.checkConnected();
            this.checkHeld();
            check(this.held().position().equals(this.heldAt) && ageOf(this.held()) == this.heldAge,
                    "the held orb went on");
            return this.orbs.get(1).isRemoved();
        });
        checks.then("held orb: turns did that, and the player has its points once", () -> {
            this.checkPoints(VALUE);
            check(!this.trace.hasTurns(this.orbs.get(1)), "an orb that is gone has turns");
            check(this.turns.progress().installed() > this.before.installed(), "no motion came from a turn");
            check(this.turns.progress().proven() > this.before.proven(), "vanilla has looked at all blocks again");
            this.orbs.removeLast();
        });
    }

    /** An orb that is pushed while its turn is held goes on at once. The old turn can't take the push back. */
    private void schedulePush(TickedChecks checks) {
        checks.then("pushed orb: push it", () -> {
            this.before = this.turns.progress();
            this.held().push(PUSH);
        });
        checks.await("pushed orb: it lies further on, in other turns", LIMIT, () -> {
            this.checkHeld();
            return this.trace.hasTurns(this.held()) && this.isAtRest(this.held());
        });
        checks.then("pushed orb: release the old turn", () -> {
            check(this.turns.progress().disturbed() > this.before.disturbed(), "nobody has noticed the push");
            check(this.held().getX() > this.heldAt.x + PUSHED_DISTANCE, "the push was lost");
            this.noteHeld();
            this.trace.release();
        });
        checks.await("pushed orb: the worker is done with the old turn", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.await("pushed orb: it goes on where it is", LIMIT, () -> {
            check(this.held().position().distanceTo(this.heldAt) < SAME_PLACE, "the old turn has moved the orb");
            check(ageOf(this.held()) >= this.heldAge, "the orb has become younger");
            return ageOf(this.held()) > this.heldAge;
        });
    }

    /** They search by themselves, in ticks that turns have worked out. The one that is left is for the pickup. */
    private void scheduleMerge(TickedChecks checks) {
        checks.then("merged orbs: add two beside each other", () -> {
            this.clear();
            ExperienceOrb first = this.add(HELD, VALUE);
            ExperienceOrb second = this.create(BESIDE_HELD, VALUE);
            second.setId(first.getId() + SAME_GROUP);
            this.add(second);
        });
        checks.await("merged orbs: both have turns", LIMIT, () -> {
            // An orb searches in the first of 20 ticks. The next is the second.
            this.orbs.forEach(orb -> orb.tickCount = 1);
            return this.haveTurns();
        });
        checks.await("merged orbs: one stands for both", LIMIT, () -> {
            int count = this.orbs.stream().filter(orb -> !orb.isRemoved()).mapToInt(OrbChecks::countOf).sum();
            check(count == 2, () -> "the orbs count as " + count + " instead of 2");
            return this.orbs.stream().anyMatch(Entity::isRemoved);
        });
        checks.then("merged orbs: the other one is gone with its turns", () -> {
            ExperienceOrb gone = this.orbs.stream().filter(Entity::isRemoved).findFirst().orElseThrow();
            check(!this.trace.hasTurns(gone), "an orb that is gone has turns");
            this.orbs.remove(gone);
        });
    }

    /** From the merged orb, which the player has to touch twice. Both times its turn is held. */
    private void schedulePickup(TickedChecks checks) {
        this.scheduleHold(checks, "collected orb");
        checks.then("collected orb: bring the player to it", () -> {
            this.points = this.player.totalExperience;
            this.movePlayer(this.onGround(AT_HELD));
        });
        checks.await("collected orb: the player gets all of it while its turn is held", LIMIT, () -> {
            this.view.checkConnected();
            this.checkHeld();
            int left = this.held().isRemoved() ? 0 : countOf(this.held());
            this.checkPoints((2 - left) * VALUE);
            return this.held().isRemoved();
        });
        checks.then("collected orb: release the turn", this.trace::release);
        checks.await("collected orb: the worker is done with it", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.then("collected orb: the player has its points once", () -> {
            this.checkPoints(2 * VALUE);
            check(!this.trace.hasTurns(this.held()), "an orb that is gone has turns");
            check(this.level.getEntity(this.held().getUUID()) == null, "the orb is there again");
            this.clear();
        });
    }

    /** Vanilla repairs the tool, and the player gets no points for what that takes. */
    private void scheduleRepair(TickedChecks checks) {
        checks.then("repair: give the player a damaged tool and an orb", () -> {
            ItemStack tool = new ItemStack(Items.DIAMOND_PICKAXE);
            tool.enchant(this.level.registryAccess().lookupOrThrow(Registries.ENCHANTMENT)
                    .getOrThrow(Enchantments.MENDING), 1);
            tool.setDamageValue(DAMAGE);
            this.player.setItemInHand(InteractionHand.MAIN_HAND, tool);
            this.points = this.player.totalExperience;
            this.movePlayer(this.onGround(AWAY));
            this.add(HELD, VALUE);
        });
        checks.await("repair: the orb has turns", LIMIT, () -> this.isPlayerAt(AWAY) && this.haveTurns());
        checks.then("repair: bring the player to it", () -> this.movePlayer(this.onGround(AT_HELD)));
        checks.await("repair: the player gets it", LIMIT, () -> {
            this.view.checkConnected();
            return this.held().isRemoved();
        });
        checks.then("repair: it went into the tool", () -> {
            int damage = this.player.getMainHandItem().getDamageValue();
            check(damage == DAMAGE - REPAIRED, () -> "the tool's damage is " + damage);
            this.checkPoints(0);
            this.movePlayer(this.onGround(AWAY));
        });
        checks.await("repair: the player is away again", LIMIT, () -> this.isPlayerAt(AWAY));
    }

    /** In place of the block under the orb, so that it stays where it is. */
    private void scheduleWater(TickedChecks checks) {
        BlockPos pos = BlockPos.containing(this.onGround(HELD)).below();
        checks.then("wet orb: add it", () -> {
            this.clear();
            this.add(HELD, VALUE);
        });
        checks.await("wet orb: it lies there in turns of its own", LIMIT, () -> this.haveTurns()
                && this.isAtRest(this.held()));
        checks.then("wet orb: put water under it", () -> {
            this.ground = this.level.getBlockState(pos);
            this.level.setBlockAndUpdate(pos, Blocks.WATER.defaultBlockState());
        });
        checks.await("wet orb: it is in the water and vanilla's", LIMIT, () -> {
            this.noteHeld();
            return this.held().isInWater() && !this.trace.hasTurns(this.held());
        });
        checks.await("wet orb: vanilla goes on with it", LIMIT, () -> {
            check(!this.held().isInWater() || !this.trace.hasTurns(this.held()), "a turn moves an orb in water");
            return ageOf(this.held()) > this.heldAge;
        });
        checks.then("wet orb: put the block back and the orb on it", () -> {
            this.level.setBlockAndUpdate(pos, this.ground);
            Vec3 dry = this.onGround(HELD);
            this.held().teleportTo(dry.x, dry.y, dry.z);
        });
        checks.await("wet orb: it has turns again", LIMIT, this::haveTurns);
        checks.then("wet orb: it is there once and worth the same", () -> this.checkIsWorth(this.held(), VALUE));
    }

    private void scheduleExpiry(TickedChecks checks) {
        checks.then("old orb: add one whose time is almost over", () -> {
            this.clear();
            ((OrbAccess) this.add(HELD, VALUE)).vanadium$setAge(LIFETIME - TIME_LEFT);
        });
        checks.await("old orb: it has turns", LIMIT, this::haveTurns);
        checks.await("old orb: it goes, and no earlier", LIMIT, () -> {
            ExperienceOrb orb = this.held();
            check(orb.isRemoved() == (ageOf(orb) >= LIFETIME),
                    () -> "at the age of " + ageOf(orb) + " ticks " + orb + " is there or not");
            return orb.isRemoved();
        });
        checks.then("old orb: nothing is left", () -> {
            check(!this.trace.hasTurns(this.held()), "an orb that is gone has turns");
            check(this.level.getEntity(this.held().getUUID()) == null, "the orb is there again");
            this.clear();
        });
    }

    /** The old turn ends after the orb's chunk has gone, and before the orb comes back with the same UUID. */
    private void scheduleUnload(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("unloaded orb: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("unloaded orb: the chunk ticks entities", LIMIT, () -> this.isTicking(inChunk()));
        checks.then("unloaded orb: add it", () -> this.add(inChunk(), VALUE));
        this.scheduleHold(checks, "unloaded orb");
        checks.then("unloaded orb: let the chunk go", () -> {
            Set<String> saved = saved(this.held()).keySet();
            check(saved.stream().noneMatch(key -> key.toLowerCase(Locale.ROOT).contains("vanadium")),
                    () -> "the save has more than vanilla's: " + saved);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
        checks.await("unloaded orb: it is gone", LIMIT, () -> this.held().isRemoved()
                && this.level.getEntity(this.held().getUUID()) == null);
        checks.then("unloaded orb: release the turn and load the chunk again", () -> {
            check(!this.trace.hasTurns(this.held()), "an orb that isn't loaded has turns");
            this.trace.release();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unloaded orb: it is there again and has turns", LIMIT, () -> {
            Entity orb = this.level.getEntity(this.held().getUUID());
            return this.isTicking(inChunk()) && orb != null && this.trace.hasTurns(orb);
        });
        checks.then("unloaded orb: it is as it was saved", () -> {
            ExperienceOrb orb = (ExperienceOrb) Objects.requireNonNull(
                    this.level.getEntity(this.held().getUUID()));
            check(orb != this.held(), "the chunk never unloaded");
            check(orb.position().distanceTo(this.held().position()) < SAME_PLACE, "the orb is somewhere else");
            check(ageOf(orb) >= ageOf(this.held()), "the orb has become younger");
            this.checkIsWorth(orb, VALUE);
            orb.discard();
            this.orbs.clear();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** Afterwards a worker is held with a turn of the first orb, and the live orb is where that turn began. */
    private void scheduleHold(TickedChecks checks, String part) {
        checks.await(part + ": the orbs lie in turns of their own", LIMIT, () -> this.haveTurns()
                && this.orbs.stream().allMatch(this::isAtRest));
        checks.then(part + ": hold a turn", () -> {
            this.before = this.turns.progress();
            this.trace.hold(this.held());
        });
        checks.await(part + ": a worker is held", LIMIT, () -> this.trace.heldWorker() != null);
        checks.await(part + ": the orb is where everybody sees it", LIMIT, () -> {
            this.checkHeld();
            check(this.trace.hasTurns(this.held()), "the orb has lost its turns");
            this.noteHeld();
            return this.heldAt.equals(this.trace.position(this.held()))
                    && this.heldAge == this.trace.age(this.held());
        });
    }

    private void noteHeld() {
        this.heldAt = this.held().position();
        this.heldAge = ageOf(this.held());
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        check(this.isHeldWorkerBusy(), "the orb's turn isn't held on a worker");
    }

    /** Whether the worker that was held still runs a turn of the orb, which may be a later one. */
    private boolean isHeldWorkerBusy() {
        Thread worker = this.trace.heldWorker();
        String turn = "orb " + this.held().getUUID();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream()
                .anyMatch(running -> running.thread() == worker && running.handle().turn().toString().equals(turn));
    }

    private boolean haveTurns() {
        return this.orbs.stream().allMatch(this.trace::hasTurns);
    }

    private boolean isAtRest(ExperienceOrb orb) {
        return orb.onGround() && orb.getDeltaMovement().length() < SAME_PLACE / 10;
    }

    private static int ageOf(ExperienceOrb orb) {
        return ((OrbAccess) orb).vanadium$age();
    }

    /** How many orbs it stands for, which vanilla only tells its save. */
    private static int countOf(ExperienceOrb orb) {
        return saved(orb).getIntOr("Count", 0);
    }

    private static CompoundTag saved(Entity entity) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                entity.registryAccess());
        entity.saveWithoutId(output);
        return output.buildResult();
    }

    /** As one orb, which is the only one around. */
    private void checkIsWorth(ExperienceOrb orb, int value) {
        int around = this.level.getEntitiesOfClass(ExperienceOrb.class,
                orb.getBoundingBox().inflate(SCENE_MARGIN)).size();
        check(around == 1, () -> "there are " + around + " orbs instead of one");
        check(orb.getValue() == value && countOf(orb) == 1,
                () -> "the orb is worth " + countOf(orb) + " times " + orb.getValue());
    }

    /** How much the player has got since the points were noted. */
    private void checkPoints(int expected) {
        int gained = this.player.totalExperience - this.points;
        check(gained == expected, () -> "the player got " + gained + " points instead of " + expected);
    }

    /** Of the current part: the one whose turns are held. */
    private ExperienceOrb held() {
        return this.orbs.getFirst();
    }

    private ExperienceOrb add(Vec3 spot, int value) {
        return this.add(this.create(spot, value));
    }

    private ExperienceOrb add(ExperienceOrb orb) {
        check(this.level.addFreshEntity(orb), "an orb was not added");
        this.orbs.add(orb);
        return orb;
    }

    /** One that lies still, where vanilla would have thrown it. */
    private ExperienceOrb create(Vec3 spot, int value) {
        Vec3 position = this.onGround(spot);
        ExperienceOrb orb = new ExperienceOrb(this.level, position.x, position.y, position.z, value);
        orb.setPos(position);
        orb.setDeltaMovement(Vec3.ZERO);
        // Past the tick in which it would look for others to merge with.
        orb.tickCount = 1;
        return orb;
    }

    /** Removes what the last part has left, and what others have left here before. */
    private void clear() {
        AABB scene = new AABB(this.onGround(HELD), this.onGround(NEIGHBOUR)).inflate(SCENE_MARGIN);
        this.level.getEntitiesOfClass(ExperienceOrb.class, scene).forEach(Entity::discard);
        this.orbs.clear();
    }

    private void borrowPlayer() {
        this.view = this.independence.clients().getFirst().view();
        int id = this.view.player();
        this.player = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
        check(this.player.level() == this.level && !this.player.hasInfiniteMaterials(),
                () -> this.player + " is not in survival mode in the overworld");

        this.home = this.player.position();
        this.homeLevel = this.player.experienceLevel;
        this.homeTotal = this.player.totalExperience;
        this.homeScore = this.player.getScore();
        this.homeProgress = this.player.experienceProgress;
        for (int i = 0; i < this.player.getInventory().getContainerSize(); i++) {
            this.inventory.add(this.player.getInventory().getItem(i).copy());
        }
        // Or something in it could be repaired.
        this.player.getInventory().clearContent();
        this.clear();
        this.movePlayer(this.onGround(AWAY));
    }

    private void returnPlayer() {
        for (int i = 0; i < this.inventory.size(); i++) {
            this.player.getInventory().setItem(i, this.inventory.get(i));
        }
        this.player.experienceLevel = this.homeLevel;
        this.player.totalExperience = this.homeTotal;
        this.player.setScore(this.homeScore);
        this.player.experienceProgress = this.homeProgress;
        this.movePlayer(this.home);
    }

    private void movePlayer(Vec3 position) {
        check(this.player.teleportTo(this.level, position.x, position.y, position.z, Set.of(), this.player.getYRot(),
                this.player.getXRot(), false), () -> this.player + " was not placed");
    }

    private boolean isPlayerAt(Vec3 spot) {
        return this.isConfirmedAt(this.onGround(spot));
    }

    /** Also in the client's eyes. */
    private boolean isConfirmedAt(Vec3 position) {
        this.view.checkConnected();
        return this.view.status() == ClientView.Status.READY
                && this.view.placement().position().distanceTo(position) < SAME_PLACE
                && this.player.position().distanceTo(position) < SAME_PLACE;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.level.getMinY() + GROUND_LAYERS, 0);
    }

    /** In blocks from the floor, as the other places. */
    private static Vec3 inChunk() {
        return IN_CHUNK.add(CHUNK.getMinBlockX(), 0, CHUNK.getMinBlockZ());
    }

    private boolean isTicking(Vec3 spot) {
        return this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(spot)));
    }
}
