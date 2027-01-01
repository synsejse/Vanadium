package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.EquipmentAccess;
import com.synsenetwork.vanadium.mob.MaintenanceTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Team;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow at negative coordinates gets and loses what its turns don't know: a team that doesn't push everybody, and
 * equipment, also where a stack changes in place. Each has to give the cow to vanilla while one of its moves is held
 * unpublished, and the cow has to get turns again once it is over.
 */
final class MobEligibilityChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build, and so far from the players that the cow stays idle. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -44);

    /** In the chunk, on both axes. Further apart than a push moves the cow. */
    private static final int SPOT_IN_CHUNK = 4;
    private static final int OTHER_SPOT_IN_CHUNK = 11;

    /** An idle cow doesn't stroll, so nothing but pushes moves it. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** In blocks per tick. */
    private static final Vec3 PUSH = new Vec3(0.2, 0, 0);

    private static final double SAME_PLACE = HeldMobTurn.MIN_MOVE / 2;

    private static final String TEAM = "vanadium_eligibility";

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_mob_eligibility_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel level;
    private final WorldSimulation simulation;
    private final Vec3 otherSpot;
    private final Cow cow;
    private final MaintenanceTrace trace;

    /** What the cow wears, always the same stack, so that it can change without the cow's knowledge. */
    private final ItemStack helmet = new ItemStack(Items.IRON_HELMET);

    /** The one that is or was last installed. */
    private HeldMobTurn hold;

    /** Whose turn is or was last held, or null before the first. */
    private @Nullable TurnHandle heldOwner;

    /** How many turns had started before releasing the held move. */
    private int turnsBefore;

    MobEligibilityChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.simulation = Objects.requireNonNull(WorldSimulation.of(this.level),
                "Vanadium does not simulate the level");
        this.otherSpot = this.inChunk(OTHER_SPOT_IN_CHUNK);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(this.inChunk(SPOT_IN_CHUNK), 0, 0);
        this.cow.setNoActionTime(IDLE_TICKS);
        this.trace = new MaintenanceTrace(this.simulation, this.cow);
        this.hold = new HeldMobTurn(this.cow.getUUID());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.release());
    }

    private Vec3 inChunk(int offset) {
        return Vec3.atBottomCenterOf(CHUNK.getBlockAt(offset, this.level.getMinY() + GROUND_LAYERS, offset));
    }

    /** Needs no client. Replaces the level's gate, and opens it at the end. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("eligibility: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("eligibility: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(BlockPos.containing(this.otherSpot)));
        checks.then("eligibility: add a cow", () ->
                check(this.level.addFreshEntity(this.cow), "the cow was not added"));

        this.scheduleFirstTeam(checks);
        this.scheduleChangedRule(checks);
        this.scheduleEquipment(checks);
        this.scheduleRefilledStack(checks);

        checks.then("eligibility: remove the cow and let the chunk go", () -> {
            this.simulation.mobs().setGate(TurnGate.OPEN);
            this.cow.discard();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** The world's first team counts at once. The move from before it is never published, not over new turns either. */
    private void scheduleFirstTeam(TickedChecks checks) {
        this.holdMove(checks);
        checks.then("eligibility: join the world's first team, which pushes nobody", () -> {
            this.checkHeld();
            check(this.level.getScoreboard().getPlayerTeams().isEmpty(),
                    "the world has a team already, so this is not the first");
            this.run("team add " + TEAM);
            this.run("team modify " + TEAM + " collisionRule never");
            this.join();
            this.checkRule(Team.CollisionRule.NEVER);
        });
        this.awaitVanilla(checks, "the team");

        checks.then("eligibility: put the cow elsewhere and leave the team, which stays", () -> {
            this.cow.teleportTo(this.otherSpot.x, this.otherSpot.y, this.otherSpot.z);
            this.cow.setDeltaMovement(Vec3.ZERO);
            this.run("team leave " + this.cow.getStringUUID());
            check(this.cow.getTeam() == null, "the cow did not leave its team");
            check(!this.level.getScoreboard().getPlayerTeams().isEmpty(), "the team is gone");
        });
        this.awaitTurns(checks, "a team without the cow");
        checks.then("eligibility: release the move from before the team", () -> {
            check(this.isHeldTurnRunning(), "the held turn ended before its release");
            this.hold.release();
        });
        checks.await("eligibility: the released turn has ended", LIMIT, () -> !this.isHeldTurnRunning());
        checks.then("eligibility: count the cow's new turns", () ->
                this.turnsBefore = this.hold.turns(this.cow.getUUID()));
        checks.await("eligibility: they go on", LIMIT, () ->
                this.hold.turns(this.cow.getUUID()) > this.turnsBefore);
        // In a tick of its own, in which the live cow has followed whatever is published.
        checks.then("eligibility: the old move was not published", () -> {
            check(this.trace.isAdopted(), "the cow has lost its new turns");
            check(this.cow.position().distanceTo(this.otherSpot) < SAME_PLACE,
                    () -> "the cow has moved to " + this.cow.position());
        });
    }

    /** Joining a team that pushes everybody changes nothing. Its rule can change without any change to the cow. */
    private void scheduleChangedRule(TickedChecks checks) {
        checks.then("eligibility: join a team that pushes everybody", () -> {
            this.run("team modify " + TEAM + " collisionRule always");
            this.join();
            this.checkRule(Team.CollisionRule.ALWAYS);
        });
        checks.then("eligibility: the cow has kept its turns", () ->
                check(this.trace.isAdopted(), "a team that pushes everybody gave the cow to vanilla"));

        this.holdMove(checks);
        checks.then("eligibility: let the team push only its own", () -> {
            this.checkHeld();
            this.run("team modify " + TEAM + " collisionRule pushOwnTeam");
            this.checkRule(Team.CollisionRule.PUSH_OWN_TEAM);
        });
        this.awaitVanilla(checks, "the changed rule");
        checks.then("eligibility: remove the team with the cow in it", () -> {
            this.hold.release();
            this.run("team remove " + TEAM);
            check(this.cow.getTeam() == null && this.level.getScoreboard().getPlayerTeams().isEmpty(),
                    "the team was not removed");
        });
        this.awaitTurns(checks, "the removed team");
    }

    /** The cow's first equipment ever. Afterwards its slots are known but empty. */
    private void scheduleEquipment(TickedChecks checks) {
        this.holdMove(checks);
        checks.then("eligibility: put a helmet on the cow", () -> {
            this.checkHeld();
            this.cow.setItemSlot(EquipmentSlot.HEAD, this.helmet);
        });
        this.awaitVanilla(checks, "the helmet");

        checks.then("eligibility: move the helmet to another slot", () -> {
            this.hold.release();
            this.cow.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY);
            this.cow.setItemSlot(EquipmentSlot.MAINHAND, this.helmet);
        });
        checks.then("eligibility: vanilla keeps the cow after the swap", () -> {
            check(!this.trace.isAdopted(), "a cow with something in its hand has turns");
            check(!((EquipmentAccess) this.cow).vanadium$isUnequipped(), "the hand was skipped after the swap");
        });

        checks.then("eligibility: use the stack up in place", () -> {
            this.helmet.shrink(1);
            check(this.cow.getItemBySlot(EquipmentSlot.MAINHAND) == this.helmet && this.helmet.isEmpty(),
                    "the cow has another stack, or there is something left of it");
        });
        this.awaitTurns(checks, "the used up stack");
    }

    /** Nobody tells the cow, so only looking at the stack itself can find it. */
    private void scheduleRefilledStack(TickedChecks checks) {
        this.awaitRoutine(checks);
        checks.then("eligibility: an ordinary tick sees the refilled stack at once", () -> {
            check(this.trace.isRoutine(), "the cow is not ordinary, so this proves nothing");
            this.helmet.grow(1);
            check(!this.trace.isRoutine(), "a refilled stack is taken for nothing");
            this.helmet.shrink(1);
        });

        this.holdMove(checks);
        checks.then("eligibility: refill the stack in place", () -> {
            this.checkHeld();
            this.helmet.grow(1);
        });
        this.awaitVanilla(checks, "the refilled stack");
        checks.then("eligibility: take the stack away", () -> {
            this.hold.release();
            this.cow.setItemSlot(EquipmentSlot.MAINHAND, ItemStack.EMPTY);
        });
        this.awaitTurns(checks, "equipment that was taken off");
    }

    /** Pushes the cow once it has turns, and holds the turn that would move it. */
    private void holdMove(TickedChecks checks) {
        this.awaitRoutine(checks);
        checks.then("eligibility: push the cow", () -> {
            this.hold = new HeldMobTurn(this.cow.getUUID());
            this.hold.install(this.level);
            this.cow.push(PUSH);
        });
        checks.await("eligibility: the cow's move is held", LIMIT, () -> this.hold.held() != null);
    }

    /** The move is worked out but not published, and the cow still has its turns. */
    private void checkHeld() {
        this.hold.checkHeldAlone();
        HeldMobTurn.Held held = Objects.requireNonNull(this.hold.held());
        check(this.trace.isAdopted(), "the cow went back to vanilla before anything happened to it");
        check(this.cow.position().distanceTo(held.planned()) >= SAME_PLACE,
                "the level has the cow where its unpublished turn wants it");

        for (TurnPool.RunningTurn turn : turns().runningTurns()) {
            if (turn.thread() == held.worker()) {
                this.heldOwner = turn.handle();
            }
        }
    }

    private boolean isHeldTurnRunning() {
        TurnHandle owner = Objects.requireNonNull(this.heldOwner, "no turn was held");
        return turns().runningTurns().stream().anyMatch(turn -> turn.handle() == owner);
    }

    private static TurnPool turns() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server").turns();
    }

    private void awaitRoutine(TickedChecks checks) {
        checks.await("eligibility: the cow has turns and nothing else to do", LIMIT, this.trace::isRoutine);
    }

    private void awaitVanilla(TickedChecks checks, String cause) {
        checks.await("eligibility: " + cause + " gives the cow to vanilla", LIMIT, () -> !this.trace.isAdopted());
    }

    private void awaitTurns(TickedChecks checks, String cause) {
        checks.await("eligibility: the cow has turns with " + cause, LIMIT, this.trace::isAdopted);
    }

    private void join() {
        this.run("team join " + TEAM + " " + this.cow.getStringUUID());
    }

    /** A command that fails only says so in the log, so its caller checks what came of it. */
    private void run(String command) {
        this.server.getCommands().performPrefixedCommand(this.server.createCommandSourceStack(), command);
    }

    private void checkRule(Team.CollisionRule rule) {
        Team team = this.cow.getTeam();
        check(team != null && team.getCollisionRule() == rule, () -> "the cow's team is " + team);
    }
}
