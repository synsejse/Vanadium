package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.projectile.ArrowAccess;
import com.synsenetwork.vanadium.projectile.ArrowTurns;
import com.synsenetwork.vanadium.projectile.FlightGate;
import com.synsenetwork.vanadium.projectile.FlightProgress;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Arrows over a platform in the air. While a worker is held with one arrow's next step, that arrow stands still,
 * another lands and a third hurts a cow once. A block that is placed in the held arrow's way stops it although its turn
 * saw air there, and a target that dies in front of it lets it pass.
 */
final class ArrowChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Its corner in blocks from the floor, above what the other checks reach. It lies in one chunk. */
    private static final BlockPos PLATFORM = new BlockPos(64, 60, 33);
    private static final int LENGTH = 15;
    private static final int WIDTH = 12;
    private static final int WALL_HEIGHT = 8;

    /** From the platform's corner. The lanes are out of each other's way. */
    private static final Vec3 HELD = new Vec3(0.5, 5.5, 1.5);
    private static final Vec3 LANDING = new Vec3(0.5, 5.5, 4.5);
    private static final Vec3 HITTING = new Vec3(0.5, 5.5, 7.5);
    private static final Vec3 MISSING = new Vec3(0.5, 5.5, 10.5);
    private static final Vec3 COW = new Vec3(6.5, 5.0, 7.5);

    /** In blocks per tick, along the lanes. The first falls on the platform before it gets to the wall. */
    private static final double LANDING_SPEED = 0.5;
    private static final double SPEED = 1.0;

    /** Of an arrow with that speed, which loses less than a tenth of it on the way: the product is rounded up. */
    private static final float DAMAGE = 2.0F;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_arrow_checks", "release");

    /** Holds the first step of one arrow for which its turn has an answer, and lets all others pass. */
    private static final class HeldStep implements FlightGate {
        private final UUID arrow;
        private final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldStep(UUID arrow) {
            this.arrow = arrow;
        }

        @Override
        public void traced(UUID arrow, @Nullable BlockHitResult hit) {
            // Without an answer vanilla would search anyway, whatever happens meanwhile.
            if (!arrow.equals(this.arrow) || hit == null
                    || !this.held.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held step was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held step was interrupted", e);
            }
        }
    }

    private final IndependenceChecks independence;
    private final ServerLevel level;
    private final BlockPos platform;
    private final List<Entity> added = new ArrayList<>();

    /** Of the current part. */
    private @Nullable HeldStep hold;
    private @Nullable Arrow heldArrow;
    private Vec3 heldAt = Vec3.ZERO;
    private int heldTicks;
    private FlightProgress before = new FlightProgress(0, 0, 0);

    private @Nullable Arrow landing;
    private @Nullable Arrow hitting;
    private @Nullable Cow cow;

    /** @param independence has the players who keep the platform's chunk ticking */
    ArrowChecks(MinecraftServer server, IndependenceChecks independence) {
        this.independence = independence;
        this.level = server.overworld();
        this.platform = PLATFORM.above(this.level.getMinY() + GROUND_LAYERS);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> {
            if (this.hold != null) {
                this.hold.released.countDown();
            }
        });
    }

    void schedule(TickedChecks checks) {
        checks.await("the arrows' platform ticks", LIMIT, () -> {
            this.independence.clients().forEach(client -> client.view().checkConnected());
            return this.level.isPositionEntityTicking(this.platform)
                    && this.level.isPositionEntityTicking(this.platform.offset(LENGTH, 0, WIDTH));
        });
        checks.then("build the arrows' platform", this::build);

        this.scheduleIndependence(checks);
        this.scheduleEdit(checks);
        this.scheduleDeadTarget(checks);
        checks.then("remove the arrows and their platform", this::clear);
    }

    /** The held arrow stays held for {@link #scheduleEdit}. */
    private void scheduleIndependence(TickedChecks checks) {
        this.holdArrow(checks, "one held arrow", HELD);
        checks.then("one held arrow: shoot at the floor and at a cow", () -> {
            this.cow = this.addCow(this.at(COW));
            this.landing = this.shoot(this.at(LANDING), LANDING_SPEED, false);
            this.hitting = this.shoot(this.at(HITTING), SPEED, true);
        });
        checks.await("one held arrow: another lands, and a third hits the cow", LIMIT, () -> {
            this.checkHeld();
            return isInGround(Objects.requireNonNull(this.landing))
                    && Objects.requireNonNull(this.hitting).isRemoved();
        });
        checks.then("one held arrow: the cow was hurt once, and the others used their turns' answers", () -> {
            this.checkHeld();
            Cow cow = Objects.requireNonNull(this.cow);
            check(cow.getHealth() == cow.getMaxHealth() - DAMAGE, () -> "the cow has a health of " + cow.getHealth());
            check(cow.getArrowCount() == 1, () -> cow.getArrowCount() + " arrows are in the cow");
            Arrow landing = Objects.requireNonNull(this.landing);
            check(landing.getY() >= this.platform.getY() + 1, "the other arrow is in the floor");

            FlightProgress now = this.arrows().progress();
            check(now.handedOver() > this.before.handedOver(), "no arrow used what a turn had traced");
            check(now.held() > this.before.held(), "the held arrow was not asked to wait");
        });
    }

    private void scheduleEdit(TickedChecks checks) {
        AtomicReference<BlockPos> wall = new AtomicReference<>(BlockPos.ZERO);
        checks.then("edited path: put a block in the held arrow's way and release the turn", () -> {
            this.checkHeld();
            wall.set(BlockPos.containing(this.nextPosition()));
            check(this.level.getBlockState(wall.get()).isAir(), "something is in the held arrow's way already");
            this.level.setBlockAndUpdate(wall.get(), Blocks.STONE.defaultBlockState());
            this.before = this.arrows().progress();
            this.release();
        });
        checks.await("edited path: the arrow lands", LIMIT, () -> isInGround(this.heldArrow()));
        checks.then("edited path: it is in the block that its turn didn't see", () -> {
            Vec3 position = this.heldArrow().position();
            check(position.x < wall.get().getX() && position.x > wall.get().getX() - 1,
                    () -> "the arrow is at " + position + " and the block at " + wall.get());
            check(this.arrows().progress().repeated() == this.before.repeated() + 1,
                    "the old path counted, or the arrow needed more than the one search");
        });
    }

    private void scheduleDeadTarget(TickedChecks checks) {
        this.holdArrow(checks, "dead target", MISSING);
        checks.then("dead target: put a cow in the held arrow's way", () -> {
            this.checkHeld();
            Vec3 next = this.nextPosition();
            this.cow = this.addCow(new Vec3(next.x, this.at(COW).y, next.z));
        });
        checks.then("dead target: kill it and release the turn", () -> {
            this.checkHeld();
            Cow cow = Objects.requireNonNull(this.cow);
            check(cow.isAlive() && cow.getArrowCount() == 0, "the held arrow has hit the cow");
            check(cow.getBoundingBox().clip(this.heldAt, this.nextPosition()).isPresent(),
                    "the cow isn't in the arrow's way");
            cow.kill(this.level);
            check(!cow.isAlive() && !cow.isRemoved(), "the dead cow isn't there any more");
            this.release();
        });
        checks.await("dead target: the arrow lands", LIMIT, () -> {
            check(!this.heldArrow().isRemoved(), "the arrow hit the dead cow");
            return isInGround(this.heldArrow());
        });
        checks.then("dead target: it is in the wall behind", () -> {
            check(Objects.requireNonNull(this.cow).getArrowCount() == 0, "the arrow is in the dead cow");
            double wall = this.platform.getX() + LENGTH;
            check(this.heldArrow().getX() > wall - 1 && this.heldArrow().getX() < wall,
                    () -> "the arrow is at " + this.heldArrow().position());
        });
    }

    /** Afterwards a worker is held with a step of an arrow from this place, which has stood still for a tick. */
    private void holdArrow(TickedChecks checks, String part, Vec3 from) {
        checks.then(part + ": shoot it", () -> {
            this.before = this.arrows().progress();
            Arrow arrow = this.create(this.at(from), SPEED, true);
            this.hold = new HeldStep(arrow.getUUID());
            this.arrows().setGate(this.hold);
            this.heldArrow = arrow;
            this.add(arrow);
        });
        checks.await(part + ": its turn is held and the arrow waits", LIMIT, () ->
                Objects.requireNonNull(this.hold).held.get() != null
                        && this.arrows().progress().held() > this.before.held());
        checks.then(part + ": a worker of Vanadium traces it", () -> {
            Thread worker = Objects.requireNonNull(this.hold).held.get();
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
            check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                    "the step isn't traced in a turn");
            this.heldAt = this.heldArrow().position();
            this.heldTicks = this.heldArrow().tickCount;
        });
    }

    /** As a save at this moment would have it: where its last whole tick left it. */
    private void checkHeld() {
        Arrow arrow = this.heldArrow();
        check(Objects.requireNonNull(this.hold).released.getCount() == 1, "the turn was released");
        check(!arrow.isRemoved() && arrow.shouldBeSaved(), "the held arrow is gone");
        check(arrow.position().equals(this.heldAt), () -> "the held arrow moved to " + arrow.position());
        check(arrow.tickCount == this.heldTicks, "the held arrow had a tick");
    }

    private Arrow heldArrow() {
        return Objects.requireNonNull(this.heldArrow);
    }

    private Vec3 nextPosition() {
        return this.heldAt.add(this.heldArrow().getDeltaMovement());
    }

    private void release() {
        Objects.requireNonNull(this.hold).released.countDown();
    }

    private Arrow shoot(Vec3 from, double speed, boolean straight) {
        Arrow arrow = this.create(from, speed, straight);
        this.add(arrow);
        return arrow;
    }

    /** @param straight without gravity, to stay in its lane */
    private Arrow create(Vec3 from, double speed, boolean straight) {
        Arrow arrow = new Arrow(this.level, from.x, from.y, from.z, new ItemStack(Items.ARROW), null);
        arrow.setDeltaMovement(speed, 0, 0);
        arrow.setNoGravity(straight);
        return arrow;
    }

    /** It has no turns, and stays where it is until something hits it. */
    private Cow addCow(Vec3 at) {
        Cow cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        cow.snapTo(at, 0, 0);
        cow.setNoAi(true);
        cow.setNoGravity(true);
        this.add(cow);
        return cow;
    }

    private void add(Entity entity) {
        check(this.level.addFreshEntity(entity), () -> entity + " was not added");
        this.added.add(entity);
    }

    private Vec3 at(Vec3 spot) {
        return spot.add(Vec3.atLowerCornerOf(this.platform));
    }

    private static boolean isInGround(Arrow arrow) {
        return ((ArrowAccess) arrow).vanadium$isInGround();
    }

    private void build() {
        for (BlockPos pos : BlockPos.betweenClosed(this.platform, this.platform.offset(LENGTH, 0, WIDTH))) {
            this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        }
        for (BlockPos pos : BlockPos.betweenClosed(this.platform.offset(LENGTH, 1, 0),
                this.platform.offset(LENGTH, WALL_HEIGHT, WIDTH))) {
            this.level.setBlockAndUpdate(pos, Blocks.STONE.defaultBlockState());
        }
    }

    private void clear() {
        this.arrows().setGate(FlightGate.OPEN);
        this.added.forEach(Entity::discard);
        BlockPos end = this.platform.offset(LENGTH, WALL_HEIGHT, WIDTH);
        for (BlockPos pos : BlockPos.betweenClosed(this.platform, end)) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        // What the cow dropped.
        this.level.getEntitiesOfClass(ItemEntity.class, AABB.encapsulatingFullBlocks(this.platform, end).inflate(1))
                .forEach(Entity::discard);
    }

    private ArrowTurns arrows() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level").arrows();
    }
}
