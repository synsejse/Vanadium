package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.drop.DropGate;
import com.synsenetwork.vanadium.drop.DropTrace;
import com.synsenetwork.vanadium.drop.DropTurns;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.orb.OrbAccess;
import com.synsenetwork.vanadium.orb.OrbGate;
import com.synsenetwork.vanadium.orb.OrbTrace;
import com.synsenetwork.vanadium.orb.OrbTurns;
import com.synsenetwork.vanadium.travel.PortalTravel;
import com.synsenetwork.vanadium.travel.TravelGate;
import com.synsenetwork.vanadium.travel.TravelProgress;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.NetherPortalBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * An item and then an experience orb lie in the frame of a Nether portal, in turns of their own, when it is lit. The
 * search for a place on the other side is held on a worker. Meanwhile the traveller has no turns and stays as it is,
 * and another one beside the portal falls in turns of its own. Each kind is first moved out of the portal and goes on
 * from there. Another of its kind then goes through once the search is released. Either way there is one of it, which
 * hasn't grown older in the wait.
 */
final class TravellingMotionChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /**
     * Away from the players and from what the other checks build. The Nether is so far apart behind the two that the
     * second traveller doesn't find the portal of the first, which would leave nothing to search.
     */
    private static final ChunkPos ITEM_CHUNK = new ChunkPos(300, -300);
    private static final ChunkPos ORB_CHUNK = new ChunkPos(300, -360);

    /** The lowest corner of the opening, in blocks from the chunk's corner on the ground. */
    private static final BlockPos PORTAL = new BlockPos(3, 1, 4);
    private static final int WIDTH = 2;
    private static final int HEIGHT = 3;

    /** From the same corner. The last is the lowest block of the pillar under the neighbour. */
    private static final Vec3 IN_PORTAL = new Vec3(4, 1, 4.5);
    private static final Vec3 OUTSIDE = new Vec3(3.5, 0, 12.5);
    private static final BlockPos PILLAR = new BlockPos(12, 0, 12);
    private static final int PILLAR_HEIGHT = 3;

    private static final int LAST_BLOCK = 15;
    private static final int CHECKED_HEIGHT = 8;
    /** Around who has arrived, in blocks. */
    private static final double ARRIVAL_MARGIN = 8;

    private static final Item ITEM = Items.CLAY_BALL;
    /** How many items there are in a stack, and what an orb is worth. */
    private static final int WORTH = 7;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_travelling_motion_checks", "release");

    /**
     * What the checks need of one kind of entity and its turns in the Overworld.
     *
     * @param name       as its turns call it
     * @param create     one that lies still at a position
     * @param worth      what must neither be lost nor doubled: items or points. 0 for those of no interest
     * @param age        the live entity's, in ticks
     * @param hold       holds its next turn on a worker
     * @param heldWorker null until that turn has come
     * @param release    lets that turn go on
     * @param installed  how often a live entity was given what a turn has published
     */
    private record Kind(String name, ChunkPos chunk, Class<? extends Entity> type, Function<Vec3, Entity> create,
                        ToIntFunction<Entity> worth, ToIntFunction<Entity> age, Predicate<Entity> hasTurns,
                        Consumer<Entity> hold, Supplier<@Nullable Thread> heldWorker, Runnable release,
                        LongSupplier installed) {
    }

    /** Holds the searches of one traveller, and lets all others pass. */
    private static final class HeldSearch implements TravelGate {
        private final UUID traveller;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldSearch(UUID traveller) {
            this.traveller = traveller;
        }

        @Override
        public void searched(UUID searching) {
            if (!searching.equals(this.traveller)) {
                return;
            }
            this.worker.set(Thread.currentThread());
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held search was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held search was interrupted", e);
            }
        }
    }

    private final ServerLevel overworld;
    private final ServerLevel nether;
    private final DropTurns dropTurns;
    private final OrbTurns orbTurns;
    private final Kind items;
    private final Kind orbs;

    /** Of the current part. */
    private @Nullable Entity traveller;
    private @Nullable Entity neighbour;
    private @Nullable HeldSearch search;

    /** From before the current part. */
    private TravelProgress before = new TravelProgress(0, 0, 0, 0, 0);

    /** What the traveller was like when its wait began. */
    private Vec3 heldAt = Vec3.ZERO;
    private int heldAge;

    /** The game time at which the traveller was allowed to go on. */
    private long resumedTime;

    /** From before the neighbour fell. */
    private long installedBefore;

    TravellingMotionChecks(MinecraftServer server) {
        this.overworld = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the server has no Nether");
        WorldSimulation simulation = Objects.requireNonNull(WorldSimulation.of(this.overworld),
                "Vanadium does not simulate the level");

        this.dropTurns = simulation.drops();
        DropTrace drops = new DropTrace(this.dropTurns);
        this.items = new Kind("item", ITEM_CHUNK, ItemEntity.class, this::createItem,
                TravellingMotionChecks::countOf, entity -> ((ItemEntity) entity).getAge(), drops::hasTurns,
                drops::hold, drops::heldWorker, drops::release, () -> this.dropTurns.progress().installed());

        this.orbTurns = simulation.orbs();
        OrbTrace traced = new OrbTrace(this.orbTurns);
        this.orbs = new Kind("orb", ORB_CHUNK, ExperienceOrb.class, this::createOrb,
                TravellingMotionChecks::pointsOf, entity -> ((OrbAccess) entity).vanadium$age(), traced::hasTurns,
                traced::hold, traced::heldWorker, traced::release, () -> this.orbTurns.progress().installed());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> {
            drops.release();
            traced.release();
            this.releaseSearch();
        });
    }

    void schedule(TickedChecks checks) {
        this.schedule(checks, this.items);
        this.schedule(checks, this.orbs);
        checks.then("travelling motion: let all turns pass", () -> {
            this.dropTurns.setGate(DropGate.OPEN);
            this.orbTurns.setGate(OrbGate.OPEN);
            this.travel().setGate(TravelGate.OPEN);
        });
    }

    private void schedule(TickedChecks checks, Kind kind) {
        BlockPos corner = this.corner(kind);
        // Not setChunkForced, which waits for the chunk.
        checks.then("travelling " + kind.name() + ": load a chunk", () ->
                this.overworld.getChunkSource().updateChunkForced(kind.chunk(), true));
        checks.await("travelling " + kind.name() + ": the chunk ticks entities", LIMIT, () ->
                this.overworld.isPositionEntityTicking(corner));
        checks.then("travelling " + kind.name() + ": build a frame", () ->
                this.setFrame(corner, Blocks.OBSIDIAN.defaultBlockState()));

        // In this order, because who goes through leaves a portal on the other side, and the next needs no search.
        this.scheduleAbandonment(checks, kind);
        this.scheduleTravel(checks, kind);

        checks.then("travelling " + kind.name() + ": clean up", () -> {
            this.clear(kind);
            this.setFrame(corner, Blocks.AIR.defaultBlockState());
            this.overworld.getChunkSource().updateChunkForced(kind.chunk(), false);
        });
    }

    /** Who is moved out of the portal goes on where it was put, in other turns, and nothing is built for it. */
    private void scheduleAbandonment(TickedChecks checks, Kind kind) {
        String part = "abandoned " + kind.name();
        this.scheduleWait(checks, kind, part);
        checks.then(part + ": move it out of the portal", () -> {
            this.checkWaiting(kind);
            Vec3 outside = this.inChunk(kind, OUTSIDE);
            this.traveller().teleportTo(outside.x, outside.y, outside.z);
            this.resumedTime = this.overworld.getGameTime();
        });
        checks.await(part + ": it gets turns there, and has not caught up on its wait", LIMIT, () -> {
            this.checkSearchHeld();
            // Until the tick in which it gets turns all of its age is vanilla's. Later, turns can be ahead of the game.
            this.checkAge(kind, this.traveller());
            return kind.hasTurns().test(this.traveller());
        });
        checks.await(part + ": its journey ends, and it goes on", LIMIT, () -> {
            this.checkSearchHeld();
            return this.travel().progress().dropped() == this.before.dropped() + 1
                    && kind.age().applyAsInt(this.traveller()) > this.heldAge;
        });
        checks.then(part + ": release the search", this::releaseSearch);
        checks.await(part + ": the worker is done with it", LIMIT, () -> !this.isSearchRunning());
        checks.then(part + ": it is there once, where it was put", () -> {
            TravelProgress now = this.travel().progress();
            check(now.waiting() == this.before.waiting() && now.departed() == this.before.departed()
                    && now.built() == this.before.built(), () -> "somebody waits, has left or got a portal: " + now);
            Vec3 outside = this.inChunk(kind, OUTSIDE);
            check(this.traveller().position().distanceTo(outside) < SAME_PLACE, () ->
                    this.traveller() + " is at " + this.traveller().position() + " instead of " + outside);
            check(this.overworld.getEntity(this.traveller().getUUID()) == this.traveller(), "it is another entity");
            check(this.nether.getEntity(this.traveller().getUUID()) == null, "it is in two levels");
            this.checkWorth(kind, this.overworld, this.area(kind), 2 * WORTH);
        });
    }

    /** Who stays in the portal goes through once, as it was when its wait began. */
    private void scheduleTravel(TickedChecks checks, Kind kind) {
        String part = "travelling " + kind.name();
        this.scheduleWait(checks, kind, part);
        checks.then(part + ": release the search", () -> {
            this.checkWaiting(kind);
            this.resumedTime = this.overworld.getGameTime();
            this.releaseSearch();
        });
        checks.await(part + ": it arrives, and has not caught up on its wait", LIMIT, () -> {
            Entity arrived = this.nether.getEntity(this.traveller().getUUID());
            if (arrived == null) {
                check(this.traveller().isRemoved() || this.isUnmoved(kind), "it went on before it left");
                return false;
            }
            this.checkAge(kind, arrived);
            return true;
        });
        checks.then(part + ": it is there once", () -> {
            TravelProgress now = this.travel().progress();
            check(now.departed() == this.before.departed() + 1 && now.built() == this.before.built() + 1
                    && now.waiting() == this.before.waiting(), () -> "not one has left through one portal: " + now);
            check(this.traveller().isRemoved() && !kind.hasTurns().test(this.traveller()),
                    "what it was before is still there");
            check(this.overworld.getEntity(this.traveller().getUUID()) == null, "it is in two levels");
            this.checkWorth(kind, this.overworld, this.area(kind), WORTH);

            Entity arrived = Objects.requireNonNull(this.nether.getEntity(this.traveller().getUUID()), "it is gone");
            this.checkWorth(kind, this.nether, arrived.getBoundingBox().inflate(ARRIVAL_MARGIN), WORTH);
            arrived.discard();
        });
    }

    /**
     * Afterwards the traveller waits in the portal while its search is held, and the neighbour has fallen meanwhile.
     * One of the traveller's turns is held while the portal is lit. So its turns can't hand it back to vanilla before
     * the wait begins, and only the wait itself can end them.
     */
    private void scheduleWait(TickedChecks checks, Kind kind, String part) {
        checks.then(part + ": add two", () -> {
            this.clear(kind);
            for (int i = 0; i < PILLAR_HEIGHT; i++) {
                this.overworld.setBlockAndUpdate(this.corner(kind).offset(PILLAR).above(i),
                        Blocks.STONE.defaultBlockState());
            }
            this.traveller = this.add(kind, this.inChunk(kind, IN_PORTAL));
            this.neighbour = this.add(kind, this.onPillar(kind, PILLAR_HEIGHT));
        });
        checks.await(part + ": both have turns", LIMIT, () -> kind.hasTurns().test(this.traveller())
                && kind.hasTurns().test(this.neighbour()));
        checks.then(part + ": hold a turn", () -> kind.hold().accept(this.traveller()));
        checks.await(part + ": a worker is held", LIMIT, () -> kind.heldWorker().get() != null);

        checks.then(part + ": light the portal around it", () -> {
            check(kind.hasTurns().test(this.traveller()), "it has lost its turns before the portal was lit");
            this.before = this.travel().progress();
            this.search = new HeldSearch(this.traveller().getUUID());
            this.travel().setGate(this.search);
            this.setOpening(this.corner(kind), Blocks.NETHER_PORTAL.defaultBlockState()
                    .setValue(NetherPortalBlock.AXIS, Direction.Axis.X));
        });
        checks.await(part + ": its wait begins", LIMIT, () ->
                this.travel().progress().waiting() == this.before.waiting() + 1);
        checks.then(part + ": its turns are over, also the one that is held", () -> {
            check(this.isTurnRunning(kind), "its turn isn't held on a worker");
            this.heldAt = this.traveller().position();
            this.heldAge = kind.age().applyAsInt(this.traveller());
            this.checkWaiting(kind);
            kind.release().run();
        });
        checks.await(part + ": the worker is done with the old turn", LIMIT, () -> {
            this.checkWaiting(kind);
            return !this.isTurnRunning(kind);
        });
        checks.await(part + ": its search is held", LIMIT, () -> {
            this.checkWaiting(kind);
            return Objects.requireNonNull(this.search).worker.get() != null;
        });

        checks.then(part + ": take the pillar from under the neighbour", () -> {
            check(kind.hasTurns().test(this.neighbour()), "the neighbour has lost its turns");
            this.installedBefore = kind.installed().getAsLong();
            this.removePillar(kind);
        });
        checks.await(part + ": the neighbour falls in its own turns, and the traveller waits", LIMIT, () -> {
            this.checkSearchHeld();
            this.checkWaiting(kind);
            check(!this.isTurnRunning(kind), "the traveller got another turn");
            check(kind.hasTurns().test(this.neighbour()), "the neighbour has lost its turns");
            return this.neighbour().onGround()
                    && this.neighbour().position().distanceTo(this.onPillar(kind, 0)) < SAME_PLACE;
        });
        checks.then(part + ": turns did that, and nobody is lost", () -> {
            check(kind.installed().getAsLong() > this.installedBefore, "no motion came from a turn");
            this.checkWorth(kind, this.overworld, this.area(kind), 2 * WORTH);
        });
    }

    /** It is in the portal, as it was when its wait began, and without turns. */
    private void checkWaiting(Kind kind) {
        check(!kind.hasTurns().test(this.traveller()), "it waits in the portal and still has turns");
        check(!this.traveller().isRemoved() && this.traveller().level() == this.overworld,
                "it has left before its portal");
        check(this.isUnmoved(kind), () -> "it went on while it waits: from " + this.heldAt + " to "
                + this.traveller().position() + ", and from the age of " + this.heldAge + " ticks to "
                + kind.age().applyAsInt(this.traveller()));
        TravelProgress now = this.travel().progress();
        check(now.waiting() == this.before.waiting() + 1 && now.departed() == this.before.departed()
                && now.refused() == this.before.refused(), () -> "its journey has ended: " + now);
    }

    private boolean isUnmoved(Kind kind) {
        return this.traveller().position().equals(this.heldAt)
                && kind.age().applyAsInt(this.traveller()) == this.heldAge;
    }

    /** At most one tick older per tick of the game since it could go on. */
    private void checkAge(Kind kind, Entity entity) {
        int aged = kind.age().applyAsInt(entity) - this.heldAge;
        long elapsed = this.overworld.getGameTime() - this.resumedTime;
        check(aged >= 0 && aged <= elapsed, () -> entity + " got " + aged + " ticks older in " + elapsed + " ticks");
    }

    /** What all of the kind there are worth together. */
    private void checkWorth(Kind kind, ServerLevel level, AABB area, int expected) {
        int found = level.getEntitiesOfClass(kind.type(), area).stream().mapToInt(kind.worth()).sum();
        check(found == expected, () -> "the " + kind.name() + "s are worth " + found + " instead of " + expected);
    }

    private void checkSearchHeld() {
        check(Objects.requireNonNull(this.search).released.getCount() > 0 && this.isSearchRunning(),
                "the search is held by no turn");
    }

    /** Whether a worker has the traveller's search, also if its journey is over. */
    private boolean isSearchRunning() {
        return isRunning("the search of " + this.traveller().getUUID());
    }

    /** Whether a worker has a turn of the traveller's motion. */
    private boolean isTurnRunning(Kind kind) {
        return isRunning(kind.name() + " " + this.traveller().getUUID());
    }

    /** @param turn how the turn describes itself, up to the UUID */
    private static boolean isRunning(String turn) {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream()
                .anyMatch(running -> running.handle().turn().toString().startsWith(turn));
    }

    private void releaseSearch() {
        if (this.search != null) {
            this.search.released.countDown();
        }
    }

    private Entity traveller() {
        return Objects.requireNonNull(this.traveller, "nobody travels");
    }

    private Entity neighbour() {
        return Objects.requireNonNull(this.neighbour, "there is no neighbour");
    }

    private Entity add(Kind kind, Vec3 position) {
        Entity entity = kind.create().apply(position);
        check(this.overworld.addFreshEntity(entity), () -> entity + " was not added");
        return entity;
    }

    private Entity createItem(Vec3 position) {
        return new ItemEntity(this.overworld, position.x, position.y, position.z, new ItemStack(ITEM, WORTH), 0, 0, 0);
    }

    /** One that lies still, where vanilla would have thrown it. */
    private Entity createOrb(Vec3 position) {
        ExperienceOrb orb = new ExperienceOrb(this.overworld, position.x, position.y, position.z, WORTH);
        orb.setPos(position);
        orb.setDeltaMovement(Vec3.ZERO);
        return orb;
    }

    private static int countOf(Entity entity) {
        ItemStack stack = ((ItemEntity) entity).getItem();
        return stack.is(ITEM) ? stack.getCount() : 0;
    }

    /** With how many orbs it stands for, which vanilla only tells its save. */
    private static int pointsOf(Entity entity) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                entity.registryAccess());
        entity.saveWithoutId(output);
        return ((ExperienceOrb) entity).getValue() * output.buildResult().getIntOr("Count", 0);
    }

    /** Removes what the last part has left in the chunk, but for the frame. */
    private void clear(Kind kind) {
        this.overworld.getEntitiesOfClass(kind.type(), this.area(kind)).forEach(Entity::discard);
        this.setOpening(this.corner(kind), Blocks.AIR.defaultBlockState());
        this.removePillar(kind);
    }

    private void removePillar(Kind kind) {
        for (int i = 0; i < PILLAR_HEIGHT; i++) {
            this.overworld.setBlockAndUpdate(this.corner(kind).offset(PILLAR).above(i),
                    Blocks.AIR.defaultBlockState());
        }
    }

    /** Around the opening, which stays as it is. */
    private void setFrame(BlockPos corner, BlockState state) {
        BlockPos portal = corner.offset(PORTAL);
        for (BlockPos pos : BlockPos.betweenClosed(portal.offset(-1, -1, 0), portal.offset(WIDTH, HEIGHT, 0))) {
            boolean isOpening = pos.getX() >= portal.getX() && pos.getX() < portal.getX() + WIDTH
                    && pos.getY() >= portal.getY() && pos.getY() < portal.getY() + HEIGHT;
            if (!isOpening) {
                this.overworld.setBlockAndUpdate(pos, state);
            }
        }
    }

    private void setOpening(BlockPos corner, BlockState state) {
        BlockPos portal = corner.offset(PORTAL);
        for (BlockPos pos : BlockPos.betweenClosed(portal, portal.offset(WIDTH - 1, HEIGHT - 1, 0))) {
            this.overworld.setBlock(pos, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE);
        }
    }

    /** In the middle of the pillar, on so many of its blocks. */
    private Vec3 onPillar(Kind kind, int blocks) {
        return Vec3.atBottomCenterOf(this.corner(kind).offset(PILLAR).above(blocks));
    }

    private Vec3 inChunk(Kind kind, Vec3 spot) {
        return spot.add(Vec3.atLowerCornerOf(this.corner(kind)));
    }

    /** Of the kind's chunk, on the ground. */
    private BlockPos corner(Kind kind) {
        return kind.chunk().getBlockAt(0, this.overworld.getMinY() + GROUND_LAYERS, 0);
    }

    /** All of the chunk in which the entities can be. */
    private AABB area(Kind kind) {
        BlockPos corner = this.corner(kind);
        return AABB.encapsulatingFullBlocks(corner.below(), corner.offset(LAST_BLOCK, CHECKED_HEIGHT, LAST_BLOCK));
    }

    private PortalTravel travel() {
        return Objects.requireNonNull(PortalTravel.of(this.overworld), "no journeys leave the level");
    }
}
