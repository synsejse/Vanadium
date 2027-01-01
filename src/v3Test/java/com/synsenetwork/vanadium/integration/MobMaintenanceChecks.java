package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.MaintenanceTrace;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.PortalProcessor;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Portal;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What the server thread does in place of vanilla's {@code baseTick} for a cow with turns of its own, in a pen at
 * negative coordinates. In an ordinary tick it has to leave behind exactly what vanilla does. With anything out of the
 * ordinary vanilla's method has to run, until that is over and the cow is ordinary again.
 */
final class MobMaintenanceChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build, and so far from the players that the cows stay idle. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -38);

    /** In the chunk, along x and z. So near to each other that a leash between them doesn't pull. */
    private static final int PEN_IN_CHUNK = 6;
    private static final int OTHER_PEN_IN_CHUNK = 8;

    /** So high that a cow can't get out, in blocks above the floor. */
    private static final int WALL_HEIGHT = 3;

    /** An idle cow doesn't stroll. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** Of the cooldowns that have to run out, and of one that has to be still running after a handback. */
    private static final int COOLDOWN_TICKS = 10;
    private static final int LONG_COOLDOWN_TICKS = 100_000;

    private static final int EFFECT_TICKS = 20;
    private static final double OTHER_SPEED = 0.15;

    /** Of {@code ambientSoundTime}: a cow never makes a sound at the first and always does at the second. */
    private static final int SILENT = 0;
    private static final int LOUD = 1000;

    /** What a stale note is off by. */
    private static final float STALE_ANGLE = 77.0F;

    private static final long SEED = 12345;
    private static final int FIRE_FLAG = 0;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private static final Field BOARDING_COOLDOWN = Reflection.field(Entity.class, "boardingCooldown");
    private static final Field LAST_SPEED = Reflection.field(Entity.class, "lastKnownSpeed");
    private static final Field LAST_POSITION = Reflection.field(Entity.class, "lastKnownPosition");
    private static final Field IN_BLOCK = Reflection.field(Entity.class, "inBlockState");
    private static final Field LAST_BLOCK = Reflection.field(LivingEntity.class, "lastPos");
    private static final Method SHARED_FLAG = Reflection.method(Entity.class, "getSharedFlag", int.class);

    /**
     * What a tick has left behind.
     *
     * @param fields   the cow's own, of all its classes
     * @param saved    what the save has of it
     * @param nextDraw its next random number, which shows how many were drawn
     */
    private record Outcome(Map<Field, @Nullable Object> fields, CompoundTag saved, int nextDraw) {
    }

    private final ServerLevel level;
    private final Cow cow;
    private final Cow other;
    private final MaintenanceTrace trace;

    /** What the cows stand on. */
    private final BlockPos floor;
    private final BlockPos otherFloor;

    /** Whether {@link #makeStale} has run, and the level's tick after it has not been looked at. */
    private boolean hasOldNotes;

    /** What the save has of the cow's leash. From the step that reads it on. */
    private @Nullable Tag savedLeash;

    MobMaintenanceChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.floor = this.inChunk(PEN_IN_CHUNK);
        this.otherFloor = this.inChunk(OTHER_PEN_IN_CHUNK);
        this.cow = this.createCow(this.floor);
        this.other = this.createCow(this.otherFloor);
        this.trace = new MaintenanceTrace(Objects.requireNonNull(WorldSimulation.of(this.level),
                "Vanadium does not simulate the level"), this.cow);
    }

    private BlockPos inChunk(int offset) {
        return CHUNK.getBlockAt(offset, this.level.getMinY() + GROUND_LAYERS, offset);
    }

    private Cow createCow(BlockPos floor) {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(Vec3.atBottomCenterOf(floor.above()), 0, 0);
        cow.setNoActionTime(IDLE_TICKS);
        return cow;
    }

    /** Needs no client and sets no gate. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("maintenance: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("maintenance: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(this.floor));
        checks.then("maintenance: add two cows between walls", () -> {
            this.build(this.floor, Blocks.STONE.defaultBlockState());
            this.build(this.otherFloor, Blocks.STONE.defaultBlockState());
            check(this.level.addFreshEntity(this.cow) && this.level.addFreshEntity(this.other), "a cow was not added");
        });

        this.scheduleRoutine(checks);
        this.scheduleCooldowns(checks);
        this.scheduleMemories(checks);
        this.scheduleHandbacks(checks);
        this.scheduleLeashes(checks);
        this.scheduleWater(checks);
        this.scheduleDeath(checks);

        checks.then("maintenance: clear the pens and let the chunk go", () -> {
            this.other.discard();
            this.build(this.floor, Blocks.AIR.defaultBlockState());
            this.build(this.otherFloor, Blocks.AIR.defaultBlockState());
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private void scheduleRoutine(TickedChecks checks) {
        this.whenRoutine(checks, "an ordinary tick does all that vanilla's does", () -> {
            this.compareWithVanilla(SILENT);
            this.compareWithVanilla(LOUD);
        });

        // The level's own ticks have to do the same, not only one that is called here.
        checks.await("maintenance: a tick of the level renews old notes of the cow, and lets it low", LIMIT,
                this::hasRenewedNotes);

        this.whenRoutine(checks, "lose the proof to a block elsewhere in the section", this::loseProof);
        this.whenRoutine(checks, "swing an arm", () -> {
            this.cow.swingForAttack(InteractionHand.MAIN_HAND);
            check(this.cow.isSwinging() && this.trace.isRoutine(), "a swing needs vanilla, or there is none");
        });
        checks.await("maintenance: the arm comes to rest", LIMIT, () -> !this.cow.isSwinging());
    }

    /**
     * Both paths must refresh the notes. Repeat the check if the evidence expires, since vanilla could have
     * done the work in that case.
     */
    private boolean hasRenewedNotes() {
        if (!this.hasOldNotes) {
            if (this.isRoutine()) {
                this.makeStale(LOUD);
                check(this.trace.isRoutine(), "old notes need vanilla");
                this.hasOldNotes = true;
            }
            return false;
        }

        this.hasOldNotes = false;
        check(this.cow.ambientSoundTime < 0, "the cow was silent");
        check(this.cow.yHeadRotO == this.cow.yHeadRot && this.cow.yBodyRotO == this.cow.yBodyRot,
                "the cow's old angles are not its last ones");
        check(this.cow.blockPosition().equals(Reflection.get(LAST_BLOCK, this.cow)), "the cow's block is old");
        return this.isRoutine();
    }

    /**
     * Grass that spreads beside the pen ends the proof in the same way at any time. Putting the old block back doesn't
     * bring it back: a later turn has to find it out anew, and the step after this one has to wait for that.
     */
    private void loseProof() {
        // In the air outside both pens, and in the cow's section.
        BlockPos beside = this.floor.offset(-4, 2, -4);
        BlockState replaced = this.level.getBlockState(beside);
        check(this.level.setBlockAndUpdate(beside, Blocks.STONE.defaultBlockState()), "no block was placed");
        check(!this.trace.isRoutine(), "the proof outlives an edit in its section");
        check(this.level.setBlockAndUpdate(beside, replaced), "the old block was not put back");
        check(!this.trace.isRoutine(), "the proof has come back without a turn");
    }

    /** From the same state, both have to leave the same behind. Two more ticks don't hurt the cow. */
    private void compareWithVanilla(int soundTime) {
        this.makeStale(soundTime);
        check(this.trace.isRoutine(), "the cow is not ordinary, so this proves nothing");
        this.trace.tick();
        Outcome ours = this.outcome();

        this.makeStale(soundTime);
        this.cow.baseTick();
        Outcome vanillas = this.outcome();

        vanillas.fields.forEach((field, value) -> check(Objects.equals(value, ours.fields.get(field)),
                () -> field + " is " + ours.fields.get(field) + " and not " + value));
        check(vanillas.saved.equals(ours.saved), () -> "saved as " + ours.saved + " and not " + vanillas.saved);
        check(vanillas.nextDraw == ours.nextDraw, "the cow has drawn another number of random numbers");
        check(soundTime != LOUD || this.cow.ambientSoundTime < 0, "the cow was silent");
    }

    /** Lets everything that an ordinary tick notes be wrong before it. */
    private void makeStale(int soundTime) {
        Reflection.set(LAST_POSITION, this.cow, this.cow.position().add(1, 0, 0));
        Reflection.set(LAST_SPEED, this.cow, Vec3.ZERO);
        Reflection.set(IN_BLOCK, this.cow, Blocks.STONE.defaultBlockState());
        Reflection.set(LAST_BLOCK, this.cow, this.floor);
        this.cow.yHeadRotO = this.cow.yHeadRot + STALE_ANGLE;
        this.cow.yBodyRotO = this.cow.yBodyRot + STALE_ANGLE;
        this.cow.ambientSoundTime = soundTime;
        this.cow.getRandom().setSeed(SEED);
    }

    private Outcome outcome() {
        Map<Field, @Nullable Object> fields = new LinkedHashMap<>();
        for (Class<?> type = Cow.class; type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (!Modifier.isStatic(field.getModifiers())) {
                    field.setAccessible(true);
                    fields.put(field, Reflection.get(field, this.cow));
                }
            }
        }
        return new Outcome(fields, this.saved(), this.cow.getRandom().nextInt());
    }

    /** They run out as in vanilla, while the cow keeps its turns. */
    private void scheduleCooldowns(TickedChecks checks) {
        this.runsOut(checks, "a portal's cooldown", () -> this.cow.setPortalCooldown(COOLDOWN_TICKS),
                () -> !this.cow.isOnPortalCooldown());
        // One that the cow has left: its time decays. Nobody asks where it leads.
        this.runsOut(checks, "a portal that the cow has left", () -> {
            PortalProcessor left = new PortalProcessor((Portal) Blocks.END_PORTAL, this.cow.blockPosition());
            left.setAsInsidePortalThisTick(false);
            this.cow.portalProcess = left;
        }, () -> this.cow.portalProcess == null);
        this.runsOut(checks, "the cooldown after a ride",
                () -> Reflection.set(BOARDING_COOLDOWN, this.cow, COOLDOWN_TICKS),
                () -> Reflection.<Integer>get(BOARDING_COOLDOWN, this.cow) == 0);
        this.runsOut(checks, "pain", () -> {
            this.cow.hurtTime = COOLDOWN_TICKS;
            this.cow.damageCooldownTime = 2 * COOLDOWN_TICKS;
        }, () -> this.cow.hurtTime == 0 && this.cow.damageCooldownTime == 0);
        this.runsOut(checks, "lost breath",
                () -> this.cow.setAirSupply(this.cow.getMaxAirSupply() - COOLDOWN_TICKS),
                () -> this.cow.getAirSupply() == this.cow.getMaxAirSupply());
        this.runsOut(checks, "flames without a fire", () -> this.cow.setSharedFlagOnFire(true),
                () -> !Reflection.<Boolean>call(SHARED_FLAG, this.cow, FIRE_FLAG));
    }

    /** The cow forgets its attacker in time, and its victim once that is gone. */
    private void scheduleMemories(TickedChecks checks) {
        this.runsOut(checks, "an attacker", () -> this.cow.setLastHurtByMob(this.other),
                () -> this.cow.getLastHurtByMob() == null);
        this.whenRoutine(checks, "remember a victim that lives", () -> {
            this.cow.setLastHurtMob(this.other);
            check(this.trace.isRoutine(), "a living victim needs vanilla");
        });
        checks.then("maintenance: the cow still remembers it", () ->
                check(this.cow.getLastHurtMob() == this.other, "the cow has forgotten a living victim"));
        this.runsOut(checks, "a dead victim", () -> {
            Cow victim = this.createCow(this.otherFloor);
            victim.discard();
            this.cow.setLastHurtMob(victim);
        }, () -> this.cow.getLastHurtMob() == null);
    }

    /** Something that vanilla's {@code baseTick} ends within the cow's turns. */
    private void runsOut(TickedChecks checks, String label, Runnable begin, BooleanSupplier isOver) {
        this.whenRoutine(checks, "begin " + label, () -> {
            begin.run();
            check(!isOver.getAsBoolean(), () -> label + " has not begun");
            check(!this.trace.isRoutine(), () -> label + " is taken for nothing");
        });
        checks.await("maintenance: " + label + " is over", LIMIT, () -> {
            check(this.trace.isAdopted(), () -> label + " has given the cow back to vanilla");
            return isOver.getAsBoolean();
        });
    }

    /** What the turns don't know gives the cow back, with a cooldown that neither way may set back. */
    private void scheduleHandbacks(TickedChecks checks) {
        this.handsBack(checks, "an effect",
                () -> this.cow.addEffect(new MobEffectInstance(MobEffects.SLOWNESS, EFFECT_TICKS)),
                () -> this.cow.getActiveEffects().isEmpty());
        AttributeInstance speed = Objects.requireNonNull(this.cow.getAttribute(Attributes.MOVEMENT_SPEED));
        this.handsBack(checks, "another speed", () -> speed.setBaseValue(OTHER_SPEED),
                () -> this.cow.getAttributes().getAttributesToUpdate().isEmpty());
        this.handsBack(checks, "damage",
                () -> check(this.cow.hurtServer(this.level, this.level.damageSources().generic(), 1.0F),
                        "the cow was not hurt"),
                () -> this.cow.getLastDamageSource() == null && this.cow.hurtTime == 0
                        && this.cow.damageCooldownTime == 0);
    }

    private void handsBack(TickedChecks checks, String label, Runnable begin, BooleanSupplier isOver) {
        this.whenRoutine(checks, "begin " + label + " during a cooldown", () -> {
            this.cow.setPortalCooldown(LONG_COOLDOWN_TICKS);
            begin.run();
        });
        checks.await("maintenance: " + label + " gives the cow to vanilla", LIMIT, () -> !this.trace.isAdopted());
        // Written by the step that looks at it first.
        int[] left = new int[1];
        checks.then("maintenance: the cooldown goes on there", () -> {
            left[0] = this.cow.getPortalCooldown();
            check(left[0] > 0 && left[0] < LONG_COOLDOWN_TICKS, "the cooldown did not go on with vanilla");
            check(this.saved().getIntOr("PortalCooldown", 0) == left[0], "the save has another cooldown");
        });
        checks.await("maintenance: " + label + " is over, and the cow has turns", LIMIT,
                () -> isOver.getAsBoolean() && this.trace.isAdopted());
        checks.then("maintenance: the cooldown has gone on", () -> {
            int now = this.cow.getPortalCooldown();
            check(now > 0 && now < left[0], "the cooldown did not go on with the cow's turns");
            check(this.saved().getIntOr("PortalCooldown", 0) == now, "the save has another cooldown");
            this.cow.setPortalCooldown(0);
        });
    }

    private void scheduleLeashes(TickedChecks checks) {
        this.whenRoutine(checks, "leash the cow", () -> {
            this.cow.setLeashedTo(this.other, true);
            this.savedLeash = Leashable.LeashData.CODEC
                    .encodeStart(NbtOps.INSTANCE, Objects.requireNonNull(this.cow.getLeashData())).getOrThrow();
        });
        checks.await("maintenance: a leash gives the cow to vanilla", LIMIT, () -> !this.trace.isAdopted());
        checks.then("maintenance: take the leash away", this.cow::removeLeash);

        // Such a leash has no holder before baseTick looks for it, so the cow still counts as free.
        this.whenRoutine(checks, "give the cow a leash from the save", () -> {
            this.cow.setLeashData(Leashable.LeashData.CODEC
                    .parse(NbtOps.INSTANCE, Objects.requireNonNull(this.savedLeash, "no leash")).getOrThrow());
            check(!this.cow.isLeashed() && !this.trace.isRoutine(), "a leash from the save is taken for nothing");
        });
        checks.await("maintenance: the leash has found its holder", LIMIT,
                () -> this.cow.isLeashed() && this.cow.getLeashHolder() == this.other);
        checks.await("maintenance: this leash gives the cow to vanilla, too", LIMIT, () -> !this.trace.isAdopted());
        checks.then("maintenance: take it away", this.cow::removeLeash);
    }

    /** What is left of a fluid needs vanilla for one more tick, which the cow has to get wherever it ticks. */
    private void scheduleWater(TickedChecks checks) {
        BlockPos feet = this.floor.above();
        this.whenRoutine(checks, "pour water over the cow", () -> {
            this.level.setBlockAndUpdate(feet, Blocks.WATER.defaultBlockState());
            check(!this.trace.isRoutine(), "water is taken for nothing");
        });
        checks.await("maintenance: the cow is in water", LIMIT, this.cow::isInWater);
        checks.then("maintenance: take the water away", () ->
                this.level.setBlockAndUpdate(feet, Blocks.AIR.defaultBlockState()));
        this.whenRoutine(checks, "nothing is left of it", () ->
                check(!this.cow.isInWater(), "an ordinary cow is in water"));
    }

    private void scheduleDeath(TickedChecks checks) {
        this.whenRoutine(checks, "kill the cow", () -> {
            this.cow.kill(this.level);
            check(this.cow.isDeadOrDying() && !this.trace.isRoutine(), "a dying cow is taken for an ordinary one");
        });
        checks.await("maintenance: the cow has died and is gone", LIMIT, this.cow::isRemoved);
        checks.then("maintenance: it had no turns left", () ->
                check(!this.trace.isAdopted(), "a cow that is gone has turns"));
    }

    /**
     * Run the action in the same visit that finds current evidence. An edit anywhere in the section can
     * invalidate it before the next visit.
     */
    private void whenRoutine(TickedChecks checks, String label, Runnable action) {
        checks.await("maintenance: " + label, LIMIT, () -> {
            if (!this.isRoutine()) {
                return false;
            }
            action.run();
            return true;
        });
    }

    /** Whether the cow needs nothing of vanilla's now. Keeps it idle, too. */
    private boolean isRoutine() {
        check(this.cow.isAlive(), "the cow is gone");
        // Pain makes it active again, and then it could stroll or jump during a check.
        this.cow.setNoActionTime(IDLE_TICKS);
        return this.trace.isRoutine();
    }

    private CompoundTag saved() {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                this.cow.registryAccess());
        this.cow.saveWithoutId(output);
        return output.buildResult();
    }

    /** The floor and the walls around a cow, whose place is air. */
    private void build(BlockPos floor, BlockState state) {
        for (BlockPos pos : BlockPos.betweenClosed(floor.offset(-1, 0, -1), floor.offset(1, WALL_HEIGHT, 1))) {
            boolean isInside = pos.getX() == floor.getX() && pos.getZ() == floor.getZ()
                    && pos.getY() > floor.getY();
            this.level.setBlockAndUpdate(pos, isInside ? Blocks.AIR.defaultBlockState() : state);
        }
    }
}
