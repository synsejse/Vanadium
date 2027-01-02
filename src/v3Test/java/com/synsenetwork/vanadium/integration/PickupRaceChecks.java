package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.pickup.PickupProgress;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.Container;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.storage.LevelData;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Partial pickups against a hopper and against the player's death. Two players with little room touch one drop that
 * lies in a hopper. The hopper takes the rest after both, or some or all of it while their turns can't answer. Then a
 * player dies with a pickup open, and in the second round even respawns and takes the same drop before the turn of the
 * old life runs. At the end of every tick all items are there once, and the counts show which pickups turns moved.
 *
 * <p>Pickups have no gate, so {@link HeldWorkers} takes all workers before the drop is there. The touch copies the
 * player and the drop on the server thread. So the late turn answers from copies that the hopper or the death has made
 * wrong meanwhile, however fast the machine is.
 */
final class PickupRaceChecks {
    private static final String NAME = "Mortal";

    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, in the chunk 2, 2. Both players reach the drop between them. */
    private static final BlockPos PLACE = new BlockPos(40, 0, 40);
    private static final BlockPos HOPPER = new BlockPos(41, 0, 40);
    private static final BlockPos RIVAL_PLACE = new BlockPos(42, 0, 40);

    /** Switches the hopper off while there is a redstone block. */
    private static final BlockPos POWER = HOPPER.south();

    /** From the bottom of the hopper's block to the floor of its bowl. */
    private static final double BOWL_HEIGHT = 11.0 / 16.0;

    /** Around the drop, for everything that lies there. In blocks. */
    private static final double SCENE_RADIUS = 8.0;

    private static final Item ITEM = Items.CLAY_BALL;
    private static final Item FILLER = Items.COBBLESTONE;
    private static final int MAX_STACK = 64;

    /** The two have room for less than the drop, and what the hopper leaves in one round is just enough for them. */
    private static final int DROPPED = 5;
    private static final int MINER_ROOM = 1;
    private static final int WATCHER_ROOM = 2;
    private static final int REST = DROPPED - MINER_ROOM - WATCHER_ROOM;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    /** More than the steps take that run meanwhile. After it the turns fail, and with them the server. */
    private static final long MAX_HOLD_SECONDS = 120;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turns. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_pickup_race_checks", "release");

    /** Keeps every worker of the pool in a turn until the release, so that no other turn begins. */
    private static final class HeldWorkers implements Turn {
        private final TurnPool pool;
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldWorkers(TurnPool pool) {
            this.pool = pool;
        }

        /** Server thread, once. */
        private void begin() {
            for (int i = 0; i < this.pool.workerCount(); i++) {
                TurnHandle handle = this.pool.admit(TurnPriority.PLAYER, i, this);
                check(handle != null, "the pool has no room for a turn that holds a worker");
                check(handle.signal(), "a turn that holds a worker can't begin");
            }
        }

        @Override
        public void run(TurnHandle handle, int worker) {
            handle.retire();
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held workers were not released");
            } catch (InterruptedException e) {
                throw new AssertionError("a held worker was interrupted", e);
            }
        }

        private boolean hasAll() {
            long held = this.pool.runningTurns().stream().filter(turn -> turn.handle().turn() == this).count();
            return this.released.getCount() > 0 && held == this.pool.workerCount();
        }
    }

    /**
     * One of the two players that other checks use, too.
     *
     * @param room  for how many of the items
     * @param place in blocks from the floor
     * @param items copies of all slots, to give back at the end
     */
    private record Picker(ServerPlayer player, ClientView view, int room, BlockPos place, Vec3 home,
                          List<ItemStack> items) {
        void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on. */
    private List<Picker> pickers = List.of();

    private @Nullable HeldWorkers hold;

    /** Of the current round, and how things were before it. */
    private ItemEntity drop;
    private PickupProgress before = new PickupProgress(0, 0, 0, 0, 0);
    private final int[] takenBefore = new int[2];
    private int expected;

    /** The player of the deaths, who is another object after each respawn. */
    private @Nullable TestClient client;
    private @Nullable ServerPlayer dead;
    private int mortalTakenBefore;

    /** @param independence has the two players at the hopper */
    PickupRaceChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.client != null) {
                this.client.close();
            }
        });
    }

    /** After the steps of {@link PickupChecks}, in the same place. */
    void schedule(TickedChecks checks) {
        checks.then("pickup races: bring two players to the hopper", this::begin);
        checks.await("pickup races: both are there", LIMIT, () -> this.pickers.stream().allMatch(picker ->
                this.isAt(picker.player(), picker.view(), this.standingAt(picker.place())))
                && this.level.isPositionEntityTicking(HOPPER.above(this.groundY)));
        this.scheduleRest(checks);
        this.scheduleLateAnswers(checks, "hopper takes some", REST);
        this.scheduleLateAnswers(checks, "hopper takes all", DROPPED);
        checks.then("pickup races: give the two back what they had", this::end);
        checks.await("pickup races: both are back", LIMIT, () -> this.pickers.stream().allMatch(picker ->
                this.isAt(picker.player(), picker.view(), picker.home())));

        checks.then("pickup races: connect a player who will die", () -> this.client =
                TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("pickup races: the player is in the game", LIMIT, this::canDie);
        this.scheduleLateAnswerToDead(checks);
        this.scheduleLateAnswerToRespawned(checks);
        checks.then("pickup races: disconnect", () -> this.client().close());
        checks.await("pickup races: the player is gone", LIMIT, () ->
                this.server.getPlayerList().getPlayerByName(NAME) == null);
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.pickers = List.of(this.picker(clients.get(0), MINER_ROOM, PLACE),
                this.picker(clients.get(1), WATCHER_ROOM, RIVAL_PLACE));
        for (Picker picker : this.pickers) {
            check(picker.player().level() == this.level && !picker.player().hasInfiniteMaterials(),
                    () -> picker.player() + " is not in survival mode in the overworld");
            this.goTo(picker.player(), this.standingAt(picker.place()));
        }
    }

    private Picker picker(TestClient client, int room, BlockPos place) {
        int id = client.view().player();
        ServerPlayer player = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
        List<ItemStack> items = new ArrayList<>();
        for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
            items.add(player.getInventory().getItem(i).copy());
        }
        return new Picker(player, client.view(), room, place, player.position(), items);
    }

    private void end() {
        this.clearHopper();
        for (Picker picker : this.pickers) {
            picker.restoreItems();
            this.goTo(picker.player(), picker.home());
        }
    }

    /**
     * Both answers are on their way, or installed, when the hopper is switched on. In the level's tick they come before
     * the hopper. So both players get their part, and the hopper what is left.
     */
    private void scheduleRest(TickedChecks checks) {
        String name = "hopper takes the rest";
        checks.then(name + ": add the drop", () -> {
            this.arrangeHopper(REST);
            this.addDrop(BOWL_HEIGHT);
        });
        checks.await(name + ": switch the hopper on after both answers", LIMIT, () -> {
            this.checkTotal();
            if (this.progress().settled() < this.before.settled() + 2) {
                return false;
            }
            this.switchHopperOn();
            return true;
        });
        checks.await(name + ": it does", LIMIT, () -> {
            this.checkTotal();
            return this.hopperCount() == MAX_STACK;
        });
        checks.then(name + ": both players had their part before", () -> {
            this.checkProgress(2, 2, 0);
            this.checkPickersTook(true);
            check(this.drop.isRemoved(), "the drop is still there without items");
        });
    }

    /**
     * The hopper takes items while the turns of both players can't run. Both late answers begin with a stack that is no
     * longer there, the second on top of the first. None may move anything. Later touches share what is left.
     *
     * @param taken for how many of the items the hopper has room
     */
    private void scheduleLateAnswers(TickedChecks checks, String name, int taken) {
        int left = DROPPED - taken;
        checks.then(name + ": hold all workers", () -> {
            this.arrangeHopper(taken);
            this.holdWorkers();
        });
        checks.await(name + ": no turn can begin", LIMIT, this::areWorkersHeld);
        checks.then(name + ": add the drop", () -> this.addDrop(BOWL_HEIGHT));
        checks.await(name + ": switch the hopper on after both touches", LIMIT, () -> {
            this.checkTotal();
            if (this.progress().submitted() < this.before.submitted() + 2) {
                return false;
            }
            this.checkNothingAnswered(2);
            this.switchHopperOn();
            return true;
        });
        checks.await(name + ": it does, and the turns go on", LIMIT, () -> {
            this.checkTotal();
            if (this.hopperCount() != MAX_STACK) {
                return false;
            }

            this.checkNothingAnswered(2);
            this.checkPickersTook(false);
            check(this.drop.isRemoved() == (left == 0), "the hopper left the wrong drop behind");
            check(left == 0 || this.drop.getItem().getCount() == left, () -> "the hopper left " + this.drop.getItem());
            this.release();
            return true;
        });

        int takenAgain = left == 0 ? 0 : 2;
        checks.await(name + ": the late answers are discarded", LIMIT, () -> {
            this.checkTotal();
            PickupProgress now = this.progress();
            return now.discarded() >= this.before.discarded() + 2 && now.settled() == now.submitted()
                    && now.projected() == this.before.projected() + takenAgain;
        });
        checks.then(name + ": every item went to one of them", () -> {
            if (left == 0) {
                // With something left, a player can touch it again before the other's late answer is there.
                this.checkProgress(2, 0, 2);
            }
            this.checkPickersTook(left > 0);
            check(this.drop.isRemoved(), "the drop is still there without items");
        });
    }

    /** The answer comes to a dead player, whose own items lie around already. The next life gets the whole drop. */
    private void scheduleLateAnswerToDead(TickedChecks checks) {
        String name = "death before the answer";
        this.scheduleDeath(checks, name);
        checks.then(name + ": let the turns go on", this::release);
        checks.await(name + ": the answer is discarded", LIMIT, () -> {
            this.checkMortalHas(0);
            this.checkOnGround(DROPPED);
            return this.progress().discarded() > this.before.discarded();
        });
        checks.then(name + ": respawn beside the drop", () -> {
            this.checkProgress(1, 0, 1);
            check(this.mortal() == this.dead, "the player respawned without asking");
            this.client().respawn();
        });
        checks.await(name + ": the next life takes it in a turn", LIMIT, () -> this.hasTakenDrop(0));
        checks.then(name + ": once", () -> {
            check(this.mortal() != this.dead, "the dead player took the drop");
            this.checkProgress(2, 1, 1);
        });
    }

    /**
     * The player has another life before the turn of the old one runs. That life has no turns yet, so Minecraft gives
     * it the drop. The late turn then has neither the player nor the drop.
     */
    private void scheduleLateAnswerToRespawned(TickedChecks checks) {
        String name = "respawn before the answer";
        this.scheduleDeath(checks, name);
        checks.then(name + ": respawn beside the drop", () -> this.client().respawn());
        checks.await(name + ": Minecraft gives the next life the drop", LIMIT, () -> {
            this.checkNothingAnswered(1);
            return this.hasTakenDrop(0);
        });
        checks.then(name + ": let the turns go on", () -> {
            this.checkNothingAnswered(1);
            check(this.mortal() != this.dead, "the dead player took the drop");
            this.release();
        });
        checks.await(name + ": the old life's turn runs", LIMIT, () -> {
            this.checkMortalHas(DROPPED);
            this.checkOnGround(0);
            return this.progress().settled() > this.before.settled();
        });
        // The next drop can go through a turn only once the server has retired the old life.
        checks.then(name + ": it moves nothing, and another drop is there", () -> {
            this.checkProgress(1, 0, 0);
            this.checkMortalHas(DROPPED);
            this.addDrop(0);
        });
        checks.await(name + ": the next life has turns again", LIMIT, () -> this.hasTakenDrop(DROPPED));
        checks.then(name + ": which took the other drop", () -> this.checkProgress(1, 1, 0));
    }

    /** Up to the end of the tick in which the player died, with a pickup of one item open and all workers held. */
    private void scheduleDeath(TickedChecks checks, String name) {
        checks.await(name + ": the client has loaded", LIMIT, this::canDie);
        checks.then(name + ": go to the place of the drop", () ->
                this.goTo(this.mortal(), this.standingAt(PLACE)));
        checks.await(name + ": the player is there", LIMIT, () -> this.canDie()
                && this.isAt(this.mortal(), this.client().view(), this.standingAt(PLACE))
                && this.level.isPositionEntityTicking(HOPPER.above(this.groundY)));
        checks.then(name + ": hold all workers", () -> {
            check(this.mortal().gameMode.isSurvival(), "the player is not in survival mode");
            leaveRoom(this.mortal(), MINER_ROOM);
            this.holdWorkers();
        });
        checks.await(name + ": no turn can begin", LIMIT, this::areWorkersHeld);
        checks.then(name + ": add the drop", () -> {
            this.mortalTakenBefore = pickedUp(this.mortal());
            this.addDrop(0);
        });
        checks.await(name + ": the player dies after the touch", LIMIT, () -> {
            if (this.progress().submitted() == this.before.submitted()) {
                return false;
            }
            this.checkNothingAnswered(1);
            this.die();
            return true;
        });
    }

    /** What the player had lies there once, and is taken away, so that the next life meets only the drop. */
    private void die() {
        ServerPlayer player = this.mortal();
        player.setRespawnPosition(new ServerPlayer.RespawnConfig(LevelData.RespawnData.of(this.level.dimension(),
                PLACE.above(this.groundY), 0, 0), true), false);
        player.kill(this.level);
        check(player.isDeadOrDying() && player.getInventory().isEmpty(), "the player lives or has kept something");
        this.dead = player;

        int items = 0;
        int fillers = 0;
        for (ItemEntity lying : this.onGround()) {
            if (lying == this.drop) {
                continue;
            }
            ItemStack stack = lying.getItem();
            items += stack.is(ITEM) ? stack.getCount() : 0;
            fillers += stack.is(FILLER) ? stack.getCount() : 0;
            lying.discard();
        }
        int droppedItems = items;
        int droppedFillers = fillers;
        check(droppedItems == MAX_STACK - MINER_ROOM && droppedFillers == (Inventory.INVENTORY_SIZE - 1) * MAX_STACK,
                () -> "the dead player left " + droppedItems + " " + ITEM + " and " + droppedFillers + " " + FILLER);
        this.checkOnGround(DROPPED);
    }

    /** Whether the player has all of the drop, or still nothing of it. */
    private boolean hasTakenDrop(int had) {
        if (!this.drop.isRemoved()) {
            this.checkMortalHas(had);
            this.checkOnGround(DROPPED);
            return false;
        }
        this.checkMortalHas(had + DROPPED);
        this.checkOnGround(0);
        return true;
    }

    /** The statistic has every pickup since the player was prepared, also those whose items are gone. */
    private void checkMortalHas(int count) {
        ServerPlayer player = this.mortal();
        int has = player.getInventory().countItem(ITEM);
        int picked = pickedUp(player) - this.mortalTakenBefore;
        check(has == count && picked == count, () -> "the player has " + has + " items and picked up " + picked
                + " instead of " + count);
    }

    /** Room for exactly this many items, and for nothing else. */
    private static void leaveRoom(ServerPlayer player, int room) {
        Inventory inventory = player.getInventory();
        inventory.clearContent();
        inventory.setItem(0, new ItemStack(ITEM, MAX_STACK - room));
        for (int i = 1; i < Inventory.INVENTORY_SIZE; i++) {
            inventory.setItem(i, new ItemStack(FILLER, MAX_STACK));
        }
    }

    /** A hopper that is switched off and has room for so many items, between two players with room for a few. */
    private void arrangeHopper(int room) {
        this.clearHopper();
        // First, so that the hopper is never on.
        this.place(POWER, Blocks.REDSTONE_BLOCK);
        this.place(HOPPER, Blocks.HOPPER);
        check(!this.isHopperOn(), "the hopper is on beside a redstone block");
        Container hopper = this.hopper();
        hopper.setItem(0, new ItemStack(ITEM, MAX_STACK - room));
        for (int i = 1; i < hopper.getContainerSize(); i++) {
            hopper.setItem(i, new ItemStack(FILLER, MAX_STACK));
        }

        this.expected = hopper.countItem(ITEM) + DROPPED;
        for (int i = 0; i < this.pickers.size(); i++) {
            Picker picker = this.pickers.get(i);
            leaveRoom(picker.player(), picker.room());
            this.takenBefore[i] = pickedUp(picker.player());
            this.expected += MAX_STACK - picker.room();
        }
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos.above(this.groundY), block.defaultBlockState()),
                () -> block + " was not placed");
    }

    /** The contents first, or the block would drop them. */
    private void clearHopper() {
        BlockPos pos = HOPPER.above(this.groundY);
        if (this.level.getBlockEntity(pos) instanceof Container container) {
            container.clearContent();
        }
        this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        this.level.setBlockAndUpdate(POWER.above(this.groundY), Blocks.AIR.defaultBlockState());
    }

    private void switchHopperOn() {
        this.place(POWER, Blocks.AIR);
        check(this.isHopperOn(), "the hopper is still off");
    }

    private boolean isHopperOn() {
        return this.level.getBlockState(HOPPER.above(this.groundY)).getValue(HopperBlock.ENABLED);
    }

    private Container hopper() {
        if (this.level.getBlockEntity(HOPPER.above(this.groundY)) instanceof Container container) {
            return container;
        }
        throw new AssertionError("the hopper is gone");
    }

    private int hopperCount() {
        return this.hopper().countItem(ITEM);
    }

    /** Players touch it in the next tick, after the level's. */
    private void addDrop(double height) {
        check(this.onGround().isEmpty(), "something lies at the place of the drop");
        this.before = this.progress();
        Vec3 spot = this.standingAt(HOPPER).add(0, height, 0);
        this.drop = new ItemEntity(this.level, spot.x, spot.y, spot.z, new ItemStack(ITEM, DROPPED), 0, 0, 0);
        check(this.level.addFreshEntity(this.drop), "the drop was not added");
    }

    private List<ItemEntity> onGround() {
        return this.level.getEntitiesOfClass(ItemEntity.class,
                new AABB(HOPPER.above(this.groundY)).inflate(SCENE_RADIUS), item -> !item.isRemoved());
    }

    private int groundCount() {
        int count = 0;
        for (ItemEntity lying : this.onGround()) {
            count += lying.getItem().is(ITEM) ? lying.getItem().getCount() : 0;
        }
        return count;
    }

    private void checkOnGround(int count) {
        int lying = this.groundCount();
        check(lying == count, () -> lying + " items lie on the ground instead of " + count);
    }

    /** No item of a round at the hopper is lost or doubled, whoever has it. */
    private void checkTotal() {
        int inHopper = this.hopperCount();
        int lying = this.groundCount();
        int carried = 0;
        for (Picker picker : this.pickers) {
            picker.view().checkConnected();
            carried += picker.player().getInventory().countItem(ITEM);
        }
        int withPlayers = carried;
        check(inHopper + lying + withPlayers == this.expected, () -> "the hopper has " + inHopper + " items, "
                + lying + " lie on the ground and the players have " + withPlayers + ", instead of " + this.expected
                + " together");
    }

    /** @param filled whether each has exactly what there was room for, or nothing of the drop */
    private void checkPickersTook(boolean filled) {
        for (int i = 0; i < this.pickers.size(); i++) {
            Picker picker = this.pickers.get(i);
            int wanted = filled ? picker.room() : 0;
            int has = picker.player().getInventory().countItem(ITEM) - (MAX_STACK - picker.room());
            int picked = pickedUp(picker.player()) - this.takenBefore[i];
            check(has == wanted && picked == wanted, () -> picker.player() + " got " + has + " items and picked up "
                    + picked + " instead of " + wanted);
        }
    }

    private static int pickedUp(ServerPlayer player) {
        return player.getStats().getValue(Stats.ITEM_PICKED_UP, ITEM);
    }

    /** All touches wait for a worker, and there is none. */
    private void checkNothingAnswered(int touches) {
        check(this.areWorkersHeld(), "a worker is free before the release");
        this.checkProgress(touches, 0, 0);
        check(this.progress().settled() == this.before.settled(), "a turn answered while all workers were held");
    }

    /** What has happened since {@link #before}. Without these counts, vanilla's own pickup could pass the checks. */
    private void checkProgress(int submitted, int projected, int discarded) {
        PickupProgress now = this.progress();
        check(now.submitted() == this.before.submitted() + submitted
                        && now.projected() == this.before.projected() + projected
                        && now.discarded() == this.before.discarded() + discarded,
                () -> submitted + " pickups should have been submitted, " + projected + " projected and " + discarded
                        + " discarded: from " + this.before + " to " + now);
    }

    private PickupProgress progress() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").pickups().progress();
    }

    private void holdWorkers() {
        this.hold = new HeldWorkers(Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server")
                .turns());
        this.hold.begin();
    }

    private boolean areWorkersHeld() {
        return this.hold != null && this.hold.hasAll();
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    private Vec3 standingAt(BlockPos pos) {
        return Vec3.atBottomCenterOf(pos.above(this.groundY));
    }

    private void goTo(ServerPlayer player, Vec3 spot) {
        check(player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), player.getYRot(), player.getXRot(),
                false), () -> player + " was not placed");
    }

    private boolean isAt(ServerPlayer player, ClientView view, Vec3 spot) {
        view.checkConnected();
        return view.status() == ClientView.Status.READY && view.placement().position().distanceTo(spot) < SAME_PLACE
                && player.position().distanceTo(spot) < SAME_PLACE;
    }

    private TestClient client() {
        return Objects.requireNonNull(this.client, "nobody has connected");
    }

    private ServerPlayer mortal() {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
    }

    /** Nothing hurts a player before their client says that it has loaded. */
    private boolean canDie() {
        ClientView view = this.client().view();
        view.checkConnected();
        ServerPlayer player = this.server.getPlayerList().getPlayerByName(NAME);
        return view.status() == ClientView.Status.READY && player != null && player.isAlive()
                && player.connection.hasClientLoaded();
    }
}
