package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.ItemTaken;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.merging.MergeGate;
import com.synsenetwork.vanadium.merging.MergeProgress;
import com.synsenetwork.vanadium.merging.MergeTurns;
import com.synsenetwork.vanadium.pickup.ItemEntityAccess;
import com.synsenetwork.vanadium.pickup.PickupProgress;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Real items merge in turns of their own: a pile on a corner of four chunks at negative coordinates, and pairs that
 * change between the decision and the tick that carries it out. A player takes a pair that is about to merge, and one
 * search is held on its worker while another pair next to it merges. A hopper takes an item that a held search has
 * chosen. In every tick all items are there once, on the ground, in the hopper or with the player, and the client sees
 * exactly those go that merged or were taken.
 *
 * <p>Steps run at the end of a tick, and ask for the searches themselves. What a turn decides is carried out during the
 * next tick of the level, so what {@link #interference} does at the start of that comes between the two. Whether the
 * worker has answered by then is not for the checks to say: a try that misses what it is about has to end well, too,
 * and is repeated up to {@value #MAX_TRIES} times.
 */
final class MergeChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. The player reaches none but the last, and sees all. */
    private static final Vec3 PLAYER = new Vec3(-11.5, 0, -16.5);
    private static final Vec3 CORNER = new Vec3(-16, 0, -16);
    private static final Vec3 PAIR = new Vec3(-16, 0, -20);
    private static final Vec3 NEAR_PAIR = new Vec3(-16, 0, -22);
    private static final Vec3 OUT_OF_REACH = new Vec3(-16, 0, -24);
    private static final Vec3 AT_PLAYER = new Vec3(-10.7, 0, -16.5);

    /** The first is above the hopper. The others are not, and each is in reach of the one before it. */
    private static final Vec3 ABOVE_HOPPER = new Vec3(-19.3, 0, -21.5);
    private static final Vec3 BESIDE_HOPPER = new Vec3(-18.7, 0, -21.5);
    private static final Vec3 FAR_FROM_HOPPER = new Vec3(-18.3, 0, -21.5);

    /** From one item of a pair to the other, which is in another chunk, except at the player. */
    private static final Vec3 BESIDE = new Vec3(-0.4, 0, 0);

    private static final Item ITEM = Items.CLAY_BALL;
    private static final int MAX_STACK = 64;
    private static final int PILE = 160;
    private static final double PILE_RADIUS = 0.6;

    /** What the two of a pair have. The larger one stays. */
    private static final int LARGE = 20;
    private static final int SMALL = 10;

    /** In ticks. Nobody picks such an item up during the checks, but it merges. */
    private static final int DELAY = 20_000;
    private static final int LONGER_DELAY = 25_000;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_merge_checks", "release");

    /** Holds the first merge that a search of one item decides on, and lets all others pass. */
    private static final class HeldMerge implements MergeGate {
        private final UUID asker;
        private final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldMerge(UUID asker) {
            this.asker = asker;
        }

        @Override
        public void decided(UUID asker, UUID survivor) {
            if (!asker.equals(this.asker) || !this.held.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held merge was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held merge was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on, with what to give back at the end: copies of all slots. */
    private ServerPlayer player;
    private ClientView view;
    private Vec3 home;
    private final List<ItemStack> inventory = new ArrayList<>();

    /** Of the current step. Those that are gone stay listed. */
    private final List<ItemEntity> items = new ArrayList<>();

    /** How many items there have to be, on the ground, in the hopper or with the player. */
    private int expected;
    private int tries;

    /** Where the counts and what the client has heard were when the step began. */
    private long mark;
    private MergeProgress before = new MergeProgress(0, 0, 0, 0, 0, 0, 0);
    private PickupProgress pickupsBefore = new PickupProgress(0, 0, 0, 0, 0);

    /** What happens at the start of the level's tick once a merge is decided, or null. */
    private @Nullable Runnable interference;
    private boolean interfered;

    /** Whether the searches of the pair at the player's feet were asked for while its pickups were open. */
    private boolean raced;

    private @Nullable HeldMerge hold;
    private List<ItemEntity> heldPair = List.of();
    private List<ItemEntity> nearPair = List.of();

    /** While its step runs, with the block that was there before. */
    private @Nullable HopperBlockEntity hopper;
    private BlockState ground;

    /** @param independence has the players */
    MergeChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    void schedule(TickedChecks checks) {
        checks.then("merges: bring the player to the items", this::begin);
        checks.await("merges: the player is there", LIMIT, () -> this.isAt(this.onGround(PLAYER))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(CORNER)))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(CORNER).subtract(1, 0, 1)))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(OUT_OF_REACH))));

        this.schedulePile(checks);
        this.scheduleAttributes(checks);
        // The one that changes is the one that would stay.
        this.scheduleStale(checks, "smaller item", LARGE - 2, () -> this.large().getItem().shrink(2));
        this.scheduleStale(checks, "replaced stack", LARGE, () ->
                this.large().setItem(this.large().getItem().copy()));
        this.scheduleStale(checks, "removed item", 0, () -> this.large().discard());
        this.scheduleStale(checks, "moved item", LARGE, () -> {
            Vec3 away = this.onGround(OUT_OF_REACH);
            this.large().teleportTo(away.x, away.y, away.z);
        });
        this.schedulePickup(checks);
        this.scheduleHeldTurn(checks);
        this.scheduleHopper(checks);

        checks.then("merges: give the player back what they had", this::end);
        checks.await("merges: the player is back", LIMIT, () -> this.isAt(this.home));
    }

    private void begin() {
        TestClient client = this.independence.clients().getFirst();
        this.view = client.view();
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
        this.goTo(this.onGround(PLAYER));
    }

    private void end() {
        for (int i = 0; i < this.inventory.size(); i++) {
            this.player.getInventory().setItem(i, this.inventory.get(i));
        }
        this.goTo(this.home);
    }

    private void goTo(Vec3 spot) {
        check(this.player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), this.player.getYRot(),
                this.player.getXRot(), false), () -> this.player + " was not placed");
    }

    private boolean isAt(Vec3 spot) {
        this.view.checkConnected();
        return this.view.status() == ClientView.Status.READY
                && this.view.placement().position().distanceTo(spot) < SAME_PLACE
                && this.player.position().distanceTo(spot) < SAME_PLACE;
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    /** The items search in their own ticks, as on any server. Vanilla's search would not show in the counts. */
    private void schedulePile(TickedChecks checks) {
        checks.then("merges, pile: add it", () -> {
            this.clear();
            for (int i = 0; i < PILE; i++) {
                // Evenly over a disc, in all four chunks.
                double radius = PILE_RADIUS * Math.sqrt((i + 0.5) / PILE);
                double angle = i * Math.PI * (3 - Math.sqrt(5));
                Vec3 offset = new Vec3(radius * Math.cos(angle), 0, radius * Math.sin(angle));
                this.add(CORNER.add(offset), 1 + i % 5);
            }
        });
        checks.await("merges, pile: the client sees all of it or what it has become", LIMIT, () -> {
            this.checkTotal();
            return this.isShownToClient();
        });
        checks.await("merges, pile: nothing is left to merge", LIMIT, () -> {
            this.checkTotal();
            if (!this.hasSettled()) {
                return false;
            }

            int left = this.present().size();
            long absorbed = this.progress().absorbed() - this.before.absorbed();
            check(absorbed >= PILE - left, () -> "turns merged only " + absorbed + " of " + (PILE - left) + " items");
            return true;
        });
        checks.await("merges, pile: the client sees what is left", LIMIT, this::isShownToClient);
    }

    /** As vanilla has it: the larger item stays itself, with the longer delay and the lower age. Owners stay apart. */
    private void scheduleAttributes(TickedChecks checks) {
        UUID owner = new UUID(1, 2);
        checks.then("merges, attributes: add three items", () -> {
            this.clear();
            ItemEntity large = this.add(PAIR, LARGE);
            large.setTarget(owner);
            ItemEntity small = this.add(PAIR.add(BESIDE), SMALL);
            small.setTarget(owner);
            small.setPickUpDelay(LONGER_DELAY);
            small.setExtendedLifetime();
            this.add(PAIR, SMALL);
            this.items.forEach(this.merges()::ask);
        });
        checks.await("merges, attributes: two of them merge", LIMIT, () -> {
            this.checkTotal();
            if (this.present().size() == 3) {
                return false;
            }

            check(this.small().isRemoved(), "the smaller item of the same owner is still there");
            this.checkCount(this.large(), LARGE + SMALL);
            this.checkCount(this.items.getLast(), SMALL);
            ItemEntityAccess access = (ItemEntityAccess) this.large();
            check(access.vanadium$pickupDelay() > DELAY, "the longer pickup delay was lost");
            check(this.large().getAge() < 0, "the lower age was lost");
            check(owner.equals(access.vanadium$target()), "the owner was lost");
            return true;
        });
        checks.await("merges, attributes: the client sees the two", LIMIT, this::isShownToClient);
    }

    /**
     * The live item changes after the turn has reserved it. Nothing merges in that tick, and nothing is lost.
     *
     * @param left what the changed item has after the change
     */
    private void scheduleStale(TickedChecks checks, String name, int left, Runnable change) {
        checks.then("merges, " + name + ": add a pair", () -> {
            this.tries = 0;
            this.beginStale(change);
        });
        checks.await("merges, " + name + ": the merge is refused", LIMIT, () -> {
            if (!this.interfered) {
                this.checkTotal();
                if (this.present().size() < 2) {
                    // The worker was too late for the start of the tick, but not for the merges.
                    this.tryAgain(name);
                    this.beginStale(change);
                }
                return false;
            }
            this.expected = SMALL + left;
            this.checkTotal();
            if (this.progress().refused() == this.before.refused()) {
                return false;
            }

            this.checkCount(this.small(), SMALL);
            check(left == 0 ? this.large().isRemoved() : this.large().getItem().getCount() == left,
                    () -> this.large() + " has changed in the tick of the refusal");
            return true;
        });
        checks.await("merges, " + name + ": those that still can merge do", LIMIT, () -> {
            this.checkTotal();
            return this.hasSettled() && this.isShownToClient();
        });
    }

    private void beginStale(Runnable change) {
        this.clear();
        this.addPair(PAIR).forEach(this.merges()::ask);
        this.interfered = false;
        this.interference = change;
    }

    private void tryAgain(String name) {
        this.tries++;
        check(this.tries < MAX_TRIES, () -> name + ": no try of " + MAX_TRIES + " was about it");
    }

    /**
     * The player touches both items, and their merge is asked for while the pickups are open. Each side works out its
     * own result, and only one can be right. Whoever wins, the player has every item in the end.
     */
    private void schedulePickup(TickedChecks checks) {
        checks.then("merges, pickup: add a pair", () -> {
            this.tries = 0;
            this.beginPickup();
        });
        checks.await("merges, pickup: a race ends with all items at the player", LIMIT, () -> {
            this.checkTotal();
            if (!this.raced && this.pickups().submitted() > this.pickupsBefore.submitted()) {
                this.present().forEach(this.merges()::ask);
                this.raced = true;
            }
            if (!this.present().isEmpty()) {
                return false;
            }

            this.checkTaken();
            boolean collided = this.progress().refused() > this.before.refused()
                    || this.pickups().discarded() > this.pickupsBefore.discarded();
            if (!collided) {
                this.tryAgain("pickup");
                this.beginPickup();
            }
            return collided;
        });
        checks.await("merges, pickup: the client sees both go", LIMIT, () -> {
            if (!this.isShownToClient()) {
                return false;
            }
            int taken = 0;
            for (ItemTaken item : this.view.since(this.mark, ItemTaken.class)) {
                if (this.items.stream().anyMatch(entity -> entity.getId() == item.item())) {
                    taken += item.amount();
                }
            }
            int heard = taken;
            check(heard == this.expected, () -> "the client heard of " + heard + " items instead of " + this.expected);
            return true;
        });
    }

    private void beginPickup() {
        this.player.getInventory().clearContent();
        this.clear();
        this.addPair(AT_PLAYER).forEach(ItemEntity::setNoPickUpDelay);
        this.pickupsBefore = this.pickups();
        this.raced = false;
    }

    private void checkTaken() {
        int count = this.player.getInventory().countItem(ITEM);
        check(count == this.expected, () -> "the player has " + count + " of " + this.expected + " items");
    }

    /** One worker is held with the merge of a pair. The pair beside it, in the same chunks, doesn't wait for it. */
    private void scheduleHeldTurn(TickedChecks checks) {
        checks.then("merges, held turn: add the item that is found", () -> {
            this.player.getInventory().clearContent();
            this.clear();
            this.heldPair = List.of(this.add(PAIR, LARGE));
            this.merges().ask(this.heldPair.getFirst());
        });
        checks.await("merges, held turn: its own search is over", LIMIT, () ->
                this.progress().answered() == this.progress().submitted());
        checks.then("merges, held turn: hold the other's search", () -> {
            ItemEntity asker = this.add(PAIR.add(BESIDE), SMALL);
            this.heldPair = List.of(this.heldPair.getFirst(), asker);
            this.hold = new HeldMerge(asker.getUUID());
            this.merges().setGate(this.hold);
            this.merges().ask(asker);
        });
        checks.await("merges, held turn: it is held", LIMIT, () -> this.hold().held.get() != null);
        checks.then("merges, held turn: add a pair beside it", () -> {
            this.checkHeld();
            this.nearPair = this.addPair(NEAR_PAIR);
            this.nearPair.forEach(this.merges()::ask);
        });
        checks.await("merges, held turn: that pair merges", LIMIT, () -> {
            this.checkTotal();
            if (this.nearPair.stream().noneMatch(Entity::isRemoved)) {
                return false;
            }
            this.checkHeld();
            return true;
        });
        checks.then("merges, held turn: release it", () -> {
            this.checkHeld();
            this.merges().setGate(MergeGate.OPEN);
            this.release();
        });
        checks.await("merges, held turn: the held pair has merged once", LIMIT, () -> {
            this.checkTotal();
            return this.heldPair.stream().anyMatch(Entity::isRemoved)
                    && this.progress().answered() == this.progress().submitted() && this.isShownToClient();
        });
        checks.then("merges, held turn: remove what is left", this::clear);
    }

    /**
     * A search has chosen the larger item and is held before it reserves it. A hopper takes that item in its own tick.
     * Then the search finds it gone, and the smaller one is left whole for a merge that lands.
     */
    private void scheduleHopper(TickedChecks checks) {
        checks.then("merges, hopper: add the item that it will take", () -> {
            this.clear();
            this.add(ABOVE_HOPPER, LARGE);
            this.merges().ask(this.large());
        });
        checks.await("merges, hopper: its own search is over", LIMIT, () -> {
            this.keepFromSearching(this.large());
            return this.progress().answered() == this.progress().submitted();
        });
        checks.then("merges, hopper: hold the other's search", () -> {
            this.keepFromSearching(this.large());
            ItemEntity asker = this.add(BESIDE_HOPPER, SMALL);
            this.hold = new HeldMerge(asker.getUUID());
            this.merges().setGate(this.hold);
            this.merges().ask(asker);
        });
        checks.await("merges, hopper: it is held", LIMIT, () -> {
            this.keepFromSearching(this.large());
            return this.hold().held.get() != null;
        });
        checks.then("merges, hopper: put it under the larger item", () -> {
            this.keepFromSearching(this.large());
            BlockPos pos = BlockPos.containing(this.onGround(ABOVE_HOPPER)).below();
            this.ground = this.level.getBlockState(pos);
            this.level.setBlockAndUpdate(pos, Blocks.HOPPER.defaultBlockState());
            check(this.level.getBlockEntity(pos) instanceof HopperBlockEntity, "the hopper was not placed");
            this.hopper = (HopperBlockEntity) this.level.getBlockEntity(pos);
        });
        checks.await("merges, hopper: it takes that item", LIMIT, () -> {
            this.checkTotal();
            this.checkHeld();
            if (!this.large().isRemoved()) {
                this.keepFromSearching(this.large());
                return false;
            }

            this.checkInHopper();
            this.checkCount(this.small(), SMALL);
            this.merges().setGate(MergeGate.OPEN);
            this.release();
            return true;
        });
        checks.await("merges, hopper: the released search doesn't get it", LIMIT, () -> {
            this.checkTotal();
            this.checkInHopper();
            this.checkCount(this.small(), SMALL);
            check(this.progress().landed() == this.before.landed(), "a merge with the taken item landed");
            return this.progress().retried() > this.before.retried()
                    && this.progress().answered() == this.progress().submitted();
        });
        checks.then("merges, hopper: add another one beside the one that is left", () ->
                this.merges().ask(this.add(FAR_FROM_HOPPER, SMALL)));
        checks.await("merges, hopper: those two merge", LIMIT, () -> {
            this.checkTotal();
            this.checkInHopper();
            if (this.present().size() > 1) {
                return false;
            }

            this.checkCount(this.present().getFirst(), 2 * SMALL);
            check(this.progress().landed() > this.before.landed(), "the items merged without a turn");
            return true;
        });
        checks.await("merges, hopper: the client sees what is left", LIMIT, this::isShownToClient);
        checks.then("merges, hopper: remove it", () -> {
            HopperBlockEntity placed = Objects.requireNonNull(this.hopper);
            this.hopper = null;
            // Or it would drop them.
            placed.clearContent();
            this.level.setBlockAndUpdate(placed.getBlockPos(), this.ground);
            this.clear();
        });
    }

    /** An item asks by itself when its age in ticks is a multiple of 40, or of 2 while it moves. It is 1 next. */
    private void keepFromSearching(ItemEntity item) {
        item.tickCount = 0;
    }

    private void checkInHopper() {
        int count = Objects.requireNonNull(this.hopper).countItem(ITEM);
        check(count == LARGE, () -> "the hopper has " + count + " items instead of " + LARGE);
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        Thread worker = this.hold().held.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(this.hold().released.getCount() == 1, "the turn was released");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the merge isn't held in a turn");
    }

    private HeldMerge hold() {
        return Objects.requireNonNull(this.hold);
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    /** Before the level carries out what the turns have decided. */
    private void startLevelTick(ServerLevel level) {
        if (level == this.level && this.interference != null
                && this.progress().decided() > this.before.decided()
                && this.progress().landed() == this.before.landed()) {
            this.interference.run();
            this.interference = null;
            this.interfered = true;
        }
    }

    /** Removes the items of the last step, and begins to count again. */
    private void clear() {
        this.interference = null;
        this.present().forEach(Entity::discard);
        this.items.clear();
        this.expected = 0;
        this.mark = this.view.mark();
        this.before = this.progress();
    }

    /** The larger one first. */
    private List<ItemEntity> addPair(Vec3 spot) {
        return List.of(this.add(spot, LARGE), this.add(spot.add(BESIDE), SMALL));
    }

    /** An item that lies still and that nobody can pick up yet. */
    private ItemEntity add(Vec3 spot, int count) {
        Vec3 at = this.onGround(spot);
        ItemEntity item = new ItemEntity(this.level, at.x, at.y, at.z, new ItemStack(ITEM, count), 0, 0, 0);
        item.setPickUpDelay(DELAY);
        check(this.level.addFreshEntity(item), "an item was not added");
        this.items.add(item);
        this.expected += count;
        return item;
    }

    private ItemEntity large() {
        return this.items.getFirst();
    }

    private ItemEntity small() {
        return this.items.get(1);
    }

    private List<ItemEntity> present() {
        return this.items.stream().filter(item -> !item.isRemoved()).toList();
    }

    private void checkTotal() {
        int total = this.player.getInventory().countItem(ITEM);
        if (this.hopper != null) {
            total += this.hopper.countItem(ITEM);
        }
        for (ItemEntity item : this.present()) {
            total += item.getItem().getCount();
        }
        int found = total;
        check(found == this.expected, () -> "there are " + found + " items instead of " + this.expected);
    }

    private void checkCount(ItemEntity item, int count) {
        check(!item.isRemoved() && item.getItem().is(ITEM) && item.getItem().getCount() == count,
                () -> item + " has " + item.getItem() + " instead of " + count);
    }

    /** Whether no item has another one near it that would fit. */
    private boolean hasSettled() {
        List<ItemEntity> left = this.present();
        for (ItemEntity item : left) {
            for (ItemEntity other : left) {
                if (item != other && item.getItem().getCount() + other.getItem().getCount() <= MAX_STACK
                        && item.getBoundingBox().inflate(0.5, 0, 0.5).intersects(other.getBoundingBox())) {
                    return false;
                }
            }
        }
        return true;
    }

    /** Whether the client has every item that is there and none that is gone, each of which went only once. */
    private boolean isShownToClient() {
        this.view.checkConnected();
        for (ItemEntity item : this.items) {
            if ((this.view.entity(item.getId()) == null) != item.isRemoved()) {
                return false;
            }
        }

        List<EntityRemoved> removals = this.view.since(this.mark, EntityRemoved.class);
        for (ItemEntity item : this.items) {
            long heard = removals.stream().filter(removed -> removed.entity() == item.getId()).count();
            check(heard <= 1, () -> "the client heard " + heard + " times that " + item + " went");
        }
        return true;
    }

    private MergeTurns merges() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").merges();
    }

    private MergeProgress progress() {
        return this.merges().progress();
    }

    private PickupProgress pickups() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").pickups().progress();
    }
}
