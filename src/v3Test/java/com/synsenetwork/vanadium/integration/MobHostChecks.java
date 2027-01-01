package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.ChoreTrace;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.vehicle.boat.Boat;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What the server thread still does for cows with turns of their own, at negative coordinates: it pushes an animal that
 * has no turns, gives a cow back to vanilla beside a boat, and hurts cows where too many stand in one place.
 */
final class MobHostChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build, and so far from the players that the cows stay idle. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -20);

    /** In the chunk, on both axes. The first is beside a border of {@code Neighbourhoods}. */
    private static final int COW_IN_CHUNK = 8;
    private static final int STACK_IN_CHUNK = 2;

    /** An idle cow doesn't stroll. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;

    /** Between the middles of two cows that touch, in blocks. */
    private static final double TOUCHING = 0.5;

    /** From the cow's middle to the boat's: within a block of each other, but too far for the cow to get in. */
    private static final double BOAT_DISTANCE = 1.7;

    private static final int STACKED = 3;
    /** Vanilla hurts a cow that touches so many others, which each one in the stack does. */
    private static final int CRAMMING_LIMIT = STACKED - 1;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Of a class that Vanadium doesn't know, so it never has turns. Counts the pushes of one cow that has. */
    private static final class Outsider extends Cow {
        private final MobHostChecks checks;
        private int pushes;

        private Outsider(MobHostChecks checks) {
            super(EntityTypes.COW, checks.level);
            this.checks = checks;
        }

        @Override
        public void push(Entity entity) {
            // While the cow has turns, only the server thread's part of its tick calls this with it.
            if (entity == this.checks.cow && this.checks.trace.isAdopted(this.checks.cow)) {
                this.pushes++;
            }
            super.push(entity);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final Vec3 spot;
    private final Cow cow;
    private final Outsider outsider;
    private final List<Cow> stack;
    private final ChoreTrace trace;

    /** From the step that adds it on. */
    private @Nullable Boat boat;
    private int crammingBefore;

    MobHostChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.trace = new ChoreTrace(Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server"),
                Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level"));
        this.spot = this.inChunk(COW_IN_CHUNK);
        this.cow = this.createCow(this.spot);
        this.outsider = new Outsider(this);
        this.stack = Stream.generate(() -> this.createCow(this.inChunk(STACK_IN_CHUNK))).limit(STACKED).toList();
    }

    private Vec3 inChunk(int offset) {
        return Vec3.atBottomCenterOf(CHUNK.getBlockAt(offset, this.level.getMinY() + GROUND_LAYERS, offset));
    }

    private Cow createCow(Vec3 position) {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(position, 0, 0);
        cow.setNoActionTime(IDLE_TICKS);
        return cow;
    }

    /** Needs no client and sets no gate. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("mob host: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("mob host: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(BlockPos.containing(this.spot)));
        checks.then("mob host: add a cow", () -> this.add(this.cow));
        checks.await("mob host: the cow has turns of its own", LIMIT, () -> this.trace.isAdopted(this.cow));

        this.scheduleContact(checks);
        this.scheduleBoat(checks);
        this.scheduleCramming(checks);

        checks.then("mob host: remove the cows and let the chunk go", () -> {
            this.cow.discard();
            this.stack.forEach(Entity::discard);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** Its own turns know nothing of the other animal, so only the server thread can push that and the cow. */
    private void scheduleContact(TickedChecks checks) {
        checks.then("mob host: add an animal without turns that touches the cow", () -> {
            this.outsider.snapTo(this.cow.position().add(TOUCHING, 0, 0), 0, 0);
            this.outsider.setNoActionTime(IDLE_TICKS);
            this.add(this.outsider);
        });
        checks.await("mob host: the cow pushes it", LIMIT, () -> this.outsider.pushes > 0);
        checks.await("mob host: both have made way", LIMIT, () ->
                !this.cow.getBoundingBox().intersects(this.outsider.getBoundingBox())
                        && this.cow.getX() < this.spot.x && this.outsider.getX() > this.spot.x + TOUCHING);
        checks.then("mob host: the cow has kept its turns", () -> {
            check(this.trace.isAdopted(this.cow), "contact has given the cow back to vanilla");
            check(!this.trace.isAdopted(this.outsider), "an unknown class of animal has turns");
            this.outsider.discard();
        });
    }

    private void scheduleBoat(TickedChecks checks) {
        checks.then("mob host: put a boat beside the cow", () -> {
            Boat boat = Objects.requireNonNull(EntityTypes.OAK_BOAT.create(this.level, EntitySpawnReason.COMMAND));
            boat.snapTo(this.cow.position().add(BOAT_DISTANCE, 0, 0), 0, 0);
            this.boat = boat;
            this.add(boat);
        });
        checks.await("mob host: vanilla has the cow", LIMIT, () -> !this.trace.isAdopted(this.cow));
        checks.then("mob host: take the boat away", () -> Objects.requireNonNull(this.boat, "no boat").discard());
        checks.await("mob host: the cow has its turns again", LIMIT, () -> this.trace.isAdopted(this.cow));
    }

    /** In exactly the same place contact has no direction, so the cows stay there. */
    private void scheduleCramming(TickedChecks checks) {
        checks.then("mob host: add cows in one place", () -> this.stack.forEach(this::add));
        checks.await("mob host: all of them have turns", LIMIT,
                () -> this.stack.stream().allMatch(this.trace::isAdopted));
        checks.then("mob host: allow fewer in one place", () -> {
            check(this.stack.stream().noneMatch(this::isCrammed), "a cow was hurt below the limit");
            this.crammingBefore = this.level.getGameRules().get(GameRules.MAX_ENTITY_CRAMMING);
            this.setCramming(CRAMMING_LIMIT);
        });
        checks.await("mob host: cramming hurts one", LIMIT, () -> this.stack.stream().anyMatch(this::isCrammed));
        checks.then("mob host: allow as many as before", () -> this.setCramming(this.crammingBefore));
    }

    private void setCramming(int limit) {
        this.level.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, limit, this.server);
    }

    private boolean isCrammed(Cow cow) {
        DamageSource source = cow.getLastDamageSource();
        return source != null && source.is(DamageTypes.CRAMMING);
    }

    private void add(Entity entity) {
        check(this.level.addFreshEntity(entity), () -> entity + " was not added");
    }
}
