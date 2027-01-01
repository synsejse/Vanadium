package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.drop.DropGate;
import com.synsenetwork.vanadium.drop.DropProgress;
import com.synsenetwork.vanadium.drop.DropTrace;
import com.synsenetwork.vanadium.drop.DropTurns;
import com.synsenetwork.vanadium.drop.ItemMotionAccess;
import com.synsenetwork.vanadium.drop.TaggedBlock;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Items on the ground fall, lie and get older in turns of their own. While a worker is held with one item's turn,
 * another one goes on, also while the server thread stands still. Then the item that is held is pushed, teleported,
 * taken by a hopper and by a player, and unloaded with its chunk, and its block gets another tag. Each time the old
 * turn comes to nothing, and every item is there once. Items also merge, and go when their time is over.
 */
final class ItemMotionChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from the players and from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, -60);

    /** In the chunk, in blocks from the floor. Items that fall take about 30 ticks. */
    private static final Vec3 IN_THE_AIR = new Vec3(3.5, 12, 4.5);
    private static final Vec3 NEIGHBOUR = new Vec3(3.5, 12, 11.5);
    private static final Vec3 LYING = new Vec3(8.5, 0, 8.5);
    private static final Vec3 BESIDE = new Vec3(8.9, 0, 8.5);
    private static final Vec3 ELSEWHERE = new Vec3(12.5, 0, 12.5);
    private static final int LAST_BLOCK = 15;
    private static final int CHECKED_HEIGHT = 24;

    /** In blocks from the floor, in the chunk 2, 2. The player sees the item from one and reaches it from the other. */
    private static final Vec3 AT_PLAYER = new Vec3(41.5, 0, 40.5);
    private static final Vec3 AWAY_FROM_ITEM = new Vec3(47.5, 0, 40.5);
    private static final Vec3 PLAYER = new Vec3(40.5, 0, 40.5);

    /** Keeps the item in the chunk. In blocks per tick. */
    private static final Vec3 PUSH = new Vec3(0.15, 0, 0);
    /** Less than the push makes of it, in blocks. */
    private static final double PUSHED_DISTANCE = 1.0;

    private static final Item ITEM = Items.CLAY_BALL;
    /** Nothing else in the fixture lies on it. */
    private static final Block TAGGED = Blocks.GOLD_BLOCK;
    private static final int COUNT = 20;
    private static final int OTHER_COUNT = 10;

    /** In ticks, as vanilla has them. */
    private static final int LIFETIME = 6000;
    private static final int ENDLESS = -32768;
    private static final int NEVER_PICKED_UP = 32767;

    /** In ticks. Long enough for an item to get its own turns before. */
    private static final int SHORT_DELAY = 30;
    private static final int TIME_LEFT = 40;

    /** How many turns an item has to get while the server thread stands still. */
    private static final int PAUSED_TURNS = 3;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_item_motion_checks", "release");

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final DropTurns turns;
    private final DropTrace trace;

    /** Of the current part. The first is the one whose turns are held. */
    private final List<ItemEntity> items = new ArrayList<>();

    /** What the held item was like, and the counts of the level. */
    private Vec3 heldAt = Vec3.ZERO;
    private int heldAge;
    private DropProgress before = new DropProgress(0, 0, 0, 0);

    /** While its part runs, with the block that was there before. */
    private @Nullable HopperBlockEntity hopper;
    private BlockState ground = Blocks.AIR.defaultBlockState();

    /** While the tags are changed. */
    private @Nullable TaggedBlock tagged;

    /** From {@link #borrowPlayer} on, with what to give back at the end: copies of all slots. */
    private ServerPlayer player;
    private ClientView view;
    private Vec3 home;
    private final List<ItemStack> inventory = new ArrayList<>();

    /** @param independence has the players */
    ItemMotionChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.turns = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .drops();
        this.trace = new DropTrace(this.turns);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("items: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("items: the chunk ticks entities", LIMIT, this::isTicking);

        this.scheduleIndependence(checks);
        this.schedulePush(checks);
        this.scheduleTeleport(checks);
        this.scheduleTimers(checks);
        this.scheduleExpiry(checks);
        this.scheduleMerge(checks);
        this.scheduleReload(checks);
        this.scheduleHopper(checks);
        this.scheduleUnload(checks);
        checks.then("items: let the chunk go", () -> {
            this.clear();
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });

        this.schedulePickup(checks);
        checks.then("items: let all turns pass", () -> this.turns.setGate(DropGate.OPEN));
    }

    /** The first item stays held for {@link #schedulePush}. */
    private void scheduleIndependence(TickedChecks checks) {
        checks.then("held item: drop two", () -> {
            this.clear();
            this.add(this.inChunk(IN_THE_AIR), COUNT);
            this.add(this.inChunk(NEIGHBOUR), COUNT);
        });
        this.scheduleHold(checks, "held item");
        checks.then("held item: the other one goes on while the server thread stands still", () -> {
            ItemEntity neighbour = this.items.get(1);
            check(this.trace.hasTurns(neighbour), "the other item has no turns");
            int age = this.trace.age(neighbour);
            Vec3 position = neighbour.position();
            Threads.await(() -> this.trace.age(neighbour) >= age + PAUSED_TURNS,
                    "no turns without the server thread");
            check(neighbour.position().equals(position), "a worker has moved the live item");
            this.checkHeld();
        });
        checks.await("held item: the other one lands", LIMIT, () -> {
            this.checkHeld();
            check(this.held().position().equals(this.heldAt) && this.held().getAge() == this.heldAge,
                    "the held item went on");
            return this.items.get(1).onGround();
        });
        checks.then("held item: turns did that", () -> {
            check(this.trace.hasTurns(this.items.get(1)), "the other item has lost its turns");
            this.checkIsAt(this.items.get(1), this.inChunk(new Vec3(NEIGHBOUR.x, 0, NEIGHBOUR.z)));
            check(this.turns.progress().installed() > this.before.installed(), "no motion came from a turn");
            check(this.turns.progress().proven() > this.before.proven(), "vanilla has looked at all blocks again");
        });
    }

    /** An item that is pushed while its turn is held goes on at once. The old turn can't take the push back. */
    private void schedulePush(TickedChecks checks) {
        checks.then("pushed item: push it", () -> {
            this.before = this.turns.progress();
            this.held().push(PUSH);
        });
        checks.await("pushed item: it lands further on, in other turns", LIMIT, () -> {
            this.checkHeld();
            return this.held().onGround() && this.trace.hasTurns(this.held()) && this.isAtRest(this.held());
        });
        checks.then("pushed item: release the old turn", () -> {
            check(this.turns.progress().disturbed() > this.before.disturbed(), "nobody has noticed the push");
            check(this.held().getX() > this.heldAt.x + PUSHED_DISTANCE, "the push was lost");
            this.noteHeld();
            this.trace.release();
        });
        this.scheduleUnmoved(checks, "pushed item");
    }

    /** The same with a teleport and another age, which both have to last. */
    private void scheduleTeleport(TickedChecks checks) {
        checks.then("teleported item: add it", () -> {
            this.clear();
            this.add(this.inChunk(LYING), COUNT);
        });
        this.scheduleHold(checks, "teleported item");
        checks.then("teleported item: teleport it", () -> {
            Vec3 elsewhere = this.inChunk(ELSEWHERE);
            this.held().teleportTo(elsewhere.x, elsewhere.y, elsewhere.z);
            this.held().setExtendedLifetime();
        });
        checks.await("teleported item: it has other turns there", LIMIT, () -> {
            this.checkHeld();
            return this.turns.progress().disturbed() > this.before.disturbed()
                    && this.trace.hasTurns(this.held()) && this.isAtRest(this.held());
        });
        checks.then("teleported item: release the old turn", () -> {
            this.checkIsAt(this.held(), this.inChunk(ELSEWHERE));
            this.noteHeld();
            this.trace.release();
        });
        this.scheduleUnmoved(checks, "teleported item");
        checks.then("teleported item: it has the age that it was given", () ->
                check(this.held().getAge() < 0, () -> "the item's age is " + this.held().getAge()));
    }

    /** The delay ends after as many ticks as it says, and vanilla's two special values stay what they are. */
    private void scheduleTimers(TickedChecks checks) {
        checks.then("timers: add two items", () -> {
            this.clear();
            this.add(this.inChunk(LYING), COUNT).setPickUpDelay(SHORT_DELAY);
            ItemEntity endless = this.add(this.inChunk(ELSEWHERE), COUNT);
            endless.setUnlimitedLifetime();
            endless.setNeverPickUp();
        });
        checks.await("timers: both have turns", LIMIT, this::haveTurns);
        checks.await("timers: one can be picked up", LIMIT, () -> {
            ItemEntity item = this.held();
            int delay = delayOf(item);
            check(delay == Math.max(SHORT_DELAY - item.getAge(), 0),
                    () -> "at the age of " + item.getAge() + " ticks the delay is " + delay);
            return delay == 0;
        });
        checks.then("timers: the other one never will be, and never goes", () -> {
            check(this.haveTurns(), "an item has lost its turns");
            ItemEntity endless = this.items.get(1);
            check(endless.getAge() == ENDLESS && delayOf(endless) == NEVER_PICKED_UP,
                    () -> "the age is " + endless.getAge() + " and the delay " + delayOf(endless));
        });
    }

    private void scheduleExpiry(TickedChecks checks) {
        checks.then("expiry: add an item whose time is almost over", () -> {
            this.clear();
            ((ItemMotionAccess) this.add(this.inChunk(LYING), COUNT)).vanadium$setAge(LIFETIME - TIME_LEFT);
        });
        checks.await("expiry: it has turns", LIMIT, this::haveTurns);
        checks.await("expiry: it goes, and no earlier", LIMIT, () -> {
            ItemEntity item = this.held();
            check(item.isRemoved() == (item.getAge() >= LIFETIME),
                    () -> "at the age of " + item.getAge() + " ticks " + item + " is there or not");
            return item.isRemoved();
        });
        checks.then("expiry: nothing is left", () -> {
            check(!this.trace.hasTurns(this.held()), "an item that is gone has turns");
            this.checkInChunk(0);
        });
    }

    /** They search by themselves, in ticks that turns have worked out. */
    private void scheduleMerge(TickedChecks checks) {
        checks.then("merge: add two items beside each other", () -> {
            this.clear();
            this.add(this.inChunk(LYING), COUNT);
            this.add(this.inChunk(BESIDE), OTHER_COUNT);
        });
        checks.await("merge: both have turns", LIMIT, () -> {
            // An item at rest searches when this is a multiple of 40. It is 1 next.
            this.items.forEach(item -> item.tickCount = 0);
            return this.haveTurns();
        });
        checks.await("merge: one has everything", LIMIT, () -> {
            this.checkInChunk(COUNT + OTHER_COUNT);
            return this.items.get(1).isRemoved();
        });
        checks.await("merge: it has turns, and the other none", LIMIT, () -> {
            check(!this.trace.hasTurns(this.items.get(1)), "an item that is gone has turns");
            this.checkInChunk(COUNT + OTHER_COUNT);
            return this.trace.hasTurns(this.held());
        });
    }

    /**
     * The block under an item breaks falls from one tick to the next, so that only vanilla knows what it does. The turn
     * that was held before must not say otherwise. The items' turns are told directly, without all of {@code /reload}.
     */
    private void scheduleReload(TickedChecks checks) {
        checks.then("reload: add an item on a block of its own", () -> {
            this.clear();
            BlockPos pos = BlockPos.containing(this.inChunk(LYING)).below();
            this.ground = this.level.getBlockState(pos);
            this.level.setBlockAndUpdate(pos, TAGGED.defaultBlockState());
            this.add(this.inChunk(LYING), COUNT);
        });
        this.scheduleHold(checks, "reload");
        checks.then("reload: give the block another tag", () -> {
            this.tagged = new TaggedBlock(TAGGED, BlockTags.FALL_DAMAGE_RESETTING);
            this.turns.reloadMaterials();
            check(!this.trace.hasTurns(this.held()), "the item has kept the turns that know the old tags");
        });
        checks.await("reload: it has had other turns, which left it to vanilla", LIMIT, () -> {
            this.checkHeld();
            this.checkLeftToVanilla();
            return this.turns.progress().adopted() > this.before.adopted() && !this.trace.hasTurns(this.held());
        });
        checks.then("reload: release the old turn", () -> {
            this.noteHeld();
            this.trace.release();
        });
        checks.await("reload: the worker is done with the old turn", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.await("reload: vanilla goes on with the item", LIMIT, () -> {
            this.checkLeftToVanilla();
            this.checkIsAt(this.held(), this.heldAt);
            return this.held().getAge() > this.heldAge;
        });
        checks.then("reload: take the tag away again", () -> {
            Objects.requireNonNull(this.tagged).close();
            this.tagged = null;
            this.turns.reloadMaterials();
        });
        checks.await("reload: turns know the block again", LIMIT, () -> this.trace.hasEvidence(this.held()));
        checks.then("reload: the item is there once", () -> {
            this.checkIsAt(this.held(), this.heldAt);
            this.checkInChunk(COUNT);
            this.clear();
            this.level.setBlockAndUpdate(BlockPos.containing(this.inChunk(LYING)).below(), this.ground);
        });
    }

    private void checkLeftToVanilla() {
        check(!this.trace.hasEvidence(this.held()), "a turn says that the block does nothing to the item");
    }

    private void scheduleHopper(TickedChecks checks) {
        checks.then("hopper: add an item", () -> {
            this.clear();
            this.add(this.inChunk(LYING), COUNT);
        });
        this.scheduleHold(checks, "hopper");
        checks.then("hopper: put it under the item", () -> {
            BlockPos pos = BlockPos.containing(this.inChunk(LYING)).below();
            this.ground = this.level.getBlockState(pos);
            this.level.setBlockAndUpdate(pos, Blocks.HOPPER.defaultBlockState());
            check(this.level.getBlockEntity(pos) instanceof HopperBlockEntity, "the hopper was not placed");
            this.hopper = (HopperBlockEntity) this.level.getBlockEntity(pos);
        });
        checks.await("hopper: it takes the item whose turn is held", LIMIT, () -> {
            this.checkHeld();
            return this.held().isRemoved();
        });
        checks.then("hopper: release the turn", this.trace::release);
        checks.await("hopper: the worker is done with it", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.then("hopper: the item is in there once", () -> {
            HopperBlockEntity placed = Objects.requireNonNull(this.hopper);
            int count = placed.countItem(ITEM);
            check(count == COUNT, () -> "the hopper has " + count + " items instead of " + COUNT);
            this.checkInChunk(0);
            this.checkGone();
            this.removeHopper();
        });
    }

    /** The old turn ends after the item's chunk has gone, and before the item comes back with the same UUID. */
    private void scheduleUnload(TickedChecks checks) {
        checks.then("unload: add an item", () -> {
            this.clear();
            this.add(this.inChunk(LYING), COUNT);
        });
        this.scheduleHold(checks, "unload");
        checks.then("unload: let the chunk go", () -> this.level.getChunkSource().updateChunkForced(CHUNK, false));
        checks.await("unload: the item is gone", LIMIT, () -> this.held().isRemoved()
                && this.level.getEntity(this.held().getUUID()) == null);
        checks.then("unload: release the turn and load the chunk again", () -> {
            check(!this.trace.hasTurns(this.held()), "an item that isn't loaded has turns");
            this.trace.release();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unload: the item is there again and has turns", LIMIT, () -> {
            Entity item = this.level.getEntity(this.held().getUUID());
            return this.isTicking() && item != null && this.trace.hasTurns(item);
        });
        checks.then("unload: it is there once, where it was", () -> {
            this.checkInChunk(COUNT);
            ItemEntity item = (ItemEntity) Objects.requireNonNull(this.level.getEntity(this.held().getUUID()));
            check(item != this.held(), "the chunk never unloaded");
            this.checkIsAt(item, this.held().position());
            check(item.getAge() >= this.held().getAge(), "the item has become younger");
        });
    }

    private void schedulePickup(TickedChecks checks) {
        checks.then("pickup: bring a player near", this::borrowPlayer);
        checks.await("pickup: the player is there", LIMIT, () -> this.isPlayerAt(this.onGround(AWAY_FROM_ITEM))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(AT_PLAYER))));
        checks.then("pickup: add an item that anybody can take", () -> {
            this.items.clear();
            this.add(this.onGround(AT_PLAYER), COUNT);
        });
        this.scheduleHold(checks, "pickup");
        checks.then("pickup: bring the player to it", () -> this.movePlayer(this.onGround(PLAYER)));
        checks.await("pickup: the player takes the item whose turn is held", LIMIT, () -> {
            this.view.checkConnected();
            this.checkHeld();
            return this.held().isRemoved();
        });
        checks.then("pickup: release the turn", this.trace::release);
        checks.await("pickup: the worker is done with it", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.then("pickup: the player has it once", () -> {
            int count = this.player.getInventory().countItem(ITEM);
            check(count == COUNT, () -> "the player has " + count + " items instead of " + COUNT);
            this.checkGone();
            this.returnPlayer();
        });
        checks.await("pickup: the player is back", LIMIT, () -> this.isPlayerAt(this.home));
    }

    /** Afterwards a worker is held with a turn of the first item, and the live item is where that turn began. */
    private void scheduleHold(TickedChecks checks, String part) {
        checks.await(part + ": the items have turns", LIMIT, this::haveTurns);
        checks.then(part + ": hold a turn", () -> {
            this.before = this.turns.progress();
            this.trace.hold(this.held());
        });
        checks.await(part + ": a worker is held", LIMIT, () -> this.trace.heldWorker() != null);
        checks.await(part + ": the item is where everybody sees it", LIMIT, () -> {
            this.checkHeld();
            check(this.trace.hasTurns(this.held()), "the item has lost its turns");
            this.noteHeld();
            return this.heldAt.equals(this.trace.position(this.held()))
                    && this.heldAge == this.trace.age(this.held());
        });
    }

    /** After the release of an old turn, whose item has other turns and lies still. */
    private void scheduleUnmoved(TickedChecks checks, String part) {
        checks.await(part + ": the worker is done with the old turn", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.await(part + ": the item goes on where it is", LIMIT, () -> {
            this.checkIsAt(this.held(), this.heldAt);
            check(this.trace.hasTurns(this.held()), "the item has lost its turns");
            check(this.held().getAge() >= this.heldAge, "the item has become younger");
            this.checkIsAt(this.held(), Objects.requireNonNull(this.trace.position(this.held())));
            return this.held().getAge() > this.heldAge;
        });
        checks.then(part + ": it is there once", () -> this.checkInChunk(this.items.size() * COUNT));
    }

    private void noteHeld() {
        this.heldAt = this.held().position();
        this.heldAge = this.held().getAge();
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        check(this.isHeldWorkerBusy(), "the item's turn isn't held on a worker");
    }

    /** Whether the worker that was held still runs a turn of the item, which may be a later one. */
    private boolean isHeldWorkerBusy() {
        Thread worker = this.trace.heldWorker();
        String turn = "item " + this.held().getUUID();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream()
                .anyMatch(running -> running.thread() == worker && running.handle().turn().toString().equals(turn));
    }

    private boolean haveTurns() {
        return this.items.stream().allMatch(this.trace::hasTurns);
    }

    /** Gravity alone doesn't count: it adds up between two moves of an item that lies. */
    private boolean isAtRest(ItemEntity item) {
        return item.onGround() && item.getDeltaMovement().horizontalDistance() < SAME_PLACE / 10;
    }

    private static int delayOf(ItemEntity item) {
        return ((ItemEntityAccess) item).vanadium$pickupDelay();
    }

    private void checkIsAt(ItemEntity item, Vec3 expected) {
        check(item.position().distanceTo(expected) < SAME_PLACE,
                () -> item + " is at " + item.position() + " instead of " + expected);
    }

    /** Neither the live item nor its turns. */
    private void checkGone() {
        check(!this.trace.hasTurns(this.held()), "an item that is gone has turns");
        check(this.level.getEntity(this.held().getUUID()) == null, "the item is there again");
    }

    /** How many items lie in the chunk, in all stacks together. */
    private void checkInChunk(int expected) {
        int found = this.level.getEntitiesOfClass(ItemEntity.class, this.area()).stream()
                .mapToInt(item -> item.getItem().getCount()).sum();
        check(found == expected, () -> "there are " + found + " items in the chunk instead of " + expected);
    }

    /** Of the current part: the one whose turns are held. */
    private ItemEntity held() {
        return this.items.getFirst();
    }

    private ItemEntity add(Vec3 position, int count) {
        ItemEntity item = new ItemEntity(this.level, position.x, position.y, position.z, new ItemStack(ITEM, count),
                0, 0, 0);
        check(this.level.addFreshEntity(item), "an item was not added");
        this.items.add(item);
        return item;
    }

    /** Removes what the last part has left in the chunk. */
    private void clear() {
        this.level.getEntitiesOfClass(ItemEntity.class, this.area()).forEach(Entity::discard);
        this.items.clear();
    }

    private void removeHopper() {
        HopperBlockEntity placed = Objects.requireNonNull(this.hopper);
        this.hopper = null;
        // Or it would drop them.
        placed.clearContent();
        this.level.setBlockAndUpdate(placed.getBlockPos(), this.ground);
    }

    private void borrowPlayer() {
        this.view = this.independence.clients().getFirst().view();
        int id = this.view.player();
        this.player = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
        check(this.player.level() == this.level && !this.player.hasInfiniteMaterials(),
                () -> this.player + " is not in survival mode in the overworld");

        this.home = this.player.position();
        for (int i = 0; i < this.player.getInventory().getContainerSize(); i++) {
            this.inventory.add(this.player.getInventory().getItem(i).copy());
        }
        this.player.getInventory().clearContent();
        this.movePlayer(this.onGround(AWAY_FROM_ITEM));
    }

    private void returnPlayer() {
        for (int i = 0; i < this.inventory.size(); i++) {
            this.player.getInventory().setItem(i, this.inventory.get(i));
        }
        this.movePlayer(this.home);
    }

    private void movePlayer(Vec3 spot) {
        check(this.player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), this.player.getYRot(),
                this.player.getXRot(), false), () -> this.player + " was not placed");
    }

    private boolean isPlayerAt(Vec3 spot) {
        this.view.checkConnected();
        return this.view.status() == ClientView.Status.READY
                && this.view.placement().position().distanceTo(spot) < SAME_PLACE
                && this.player.position().distanceTo(spot) < SAME_PLACE;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.level.getMinY() + GROUND_LAYERS, 0);
    }

    private Vec3 inChunk(Vec3 spot) {
        return spot.add(Vec3.atLowerCornerOf(this.corner()));
    }

    /** All of the chunk in which the items can be. */
    private AABB area() {
        return AABB.encapsulatingFullBlocks(this.corner().below(),
                this.corner().offset(LAST_BLOCK, CHECKED_HEIGHT, LAST_BLOCK));
    }

    /** Of the chunk, on the ground. */
    private BlockPos corner() {
        return CHUNK.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS, 0);
    }

    private boolean isTicking() {
        return this.level.isPositionEntityTicking(this.corner());
    }
}
