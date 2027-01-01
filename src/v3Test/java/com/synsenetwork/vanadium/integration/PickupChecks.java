package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.ItemTaken;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.pickup.PickupProgress;
import com.synsenetwork.vanadium.pickup.PickupTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players pick items up in turns of their own: part of a drop, a drop that changes while its pickup is
 * on the way, and one that both touch in the same tick. Each time the live inventories and the drop have every item
 * once, and both clients hear of exactly what was taken, before the drop goes.
 *
 * <p>Steps run at the end of a tick. Players touch drops in the tick's connection phase before that, and the level's
 * next tick is the first that can give them what a turn settled. So what a step changes in the tick of a touch always
 * comes between the two, however fast the worker is.
 */
final class PickupChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor, in the chunk 2, 2. The miner reaches the drop, but not where it is moved to. */
    private static final Vec3 MINER = new Vec3(40.5, 0, 40.5);
    private static final Vec3 DROP = new Vec3(41.5, 0, 40.5);
    private static final Vec3 OUT_OF_REACH = new Vec3(41.5, 0, 45.5);

    /** The watcher sees the drop from one and reaches it from the other. */
    private static final Vec3 WATCHER = new Vec3(47.5, 0, 40.5);
    private static final Vec3 RIVAL = new Vec3(42.5, 0, 40.5);

    private static final Item ITEM = Items.CLAY_BALL;
    private static final Item OTHER_ITEM = Items.COBBLESTONE;
    private static final int DROPPED = 5;
    private static final int LESS_DROPPED = 3;
    private static final int MAX_STACK = 64;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /**
     * A connected player, and what to give back at the end.
     *
     * @param items copies of all slots
     */
    private record Picker(ServerPlayer player, ClientView view, Vec3 home, List<ItemStack> items) {
        static Picker of(MinecraftServer server, TestClient client) {
            int id = client.view().player();
            ServerPlayer player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                items.add(player.getInventory().getItem(i).copy());
            }
            return new Picker(player, client.view(), player.position(), items);
        }

        void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
        }

        void goTo(Vec3 spot) {
            check(this.player.teleportTo(this.player.level(), spot.x, spot.y, spot.z, Set.of(),
                    this.player.getYRot(), this.player.getXRot(), false), () -> this.player + " was not placed");
        }

        boolean isAt(Vec3 spot) {
            this.view.checkConnected();
            return this.view.status() == ClientView.Status.READY
                    && this.view.placement().position().distanceTo(spot) < SAME_PLACE
                    && this.player.position().distanceTo(spot) < SAME_PLACE;
        }

        int count() {
            return this.player.getInventory().countItem(ITEM);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on. */
    private Picker miner;
    private Picker watcher;
    private List<Picker> pickers = List.of();

    /** The drop of the current pickup, and how far the level's pickups were before anybody could take it. */
    private ItemEntity drop;
    private PickupProgress before;

    /** What the clients are asked about came after these, in the order of {@link #pickers}. */
    private final long[] marks = new long[2];

    PickupChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
    }

    void schedule(TickedChecks checks) {
        checks.then("bring the players to the drops", this::begin);
        checks.await("the players are at the drops", LIMIT, () -> this.miner.isAt(this.onGround(MINER))
                && this.watcher.isAt(this.onGround(WATCHER))
                && this.level.isPositionEntityTicking(BlockPos.containing(this.onGround(DROP))));

        this.schedulePart(checks);
        this.scheduleMovedDrop(checks);
        this.scheduleRemovedDrop(checks);
        this.scheduleSmallerDrop(checks);
        this.scheduleChangedInventory(checks);

        checks.then("bring the watcher to the drop, too", () -> this.watcher.goTo(this.onGround(RIVAL)));
        checks.await("both players reach the drop", LIMIT, () -> this.watcher.isAt(this.onGround(RIVAL)));
        this.scheduleRivals(checks);

        checks.then("give the players back what they had", () -> this.pickers.forEach(picker -> {
            picker.restoreItems();
            picker.goTo(picker.home());
        }));
        checks.await("the players are back", LIMIT, () -> this.miner.isAt(this.miner.home())
                && this.watcher.isAt(this.watcher.home()));
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.miner = Picker.of(this.server, clients.get(0));
        this.watcher = Picker.of(this.server, clients.get(1));
        this.pickers = List.of(this.miner, this.watcher);
        for (Picker picker : this.pickers) {
            check(picker.player().level() == this.level && !picker.player().hasInfiniteMaterials(),
                    () -> picker.player() + " is not in survival mode in the overworld");
        }
        this.miner.goTo(this.onGround(MINER));
        this.watcher.goTo(this.onGround(WATCHER));
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    /** One of five items fits. The rest stays on the ground, in the same entity. */
    private void schedulePart(TickedChecks checks) {
        this.scheduleDrop(checks, "part of a drop", () -> {
            Inventory inventory = this.miner.player().getInventory();
            inventory.setItem(0, new ItemStack(ITEM, MAX_STACK - 1));
            for (int i = 1; i < Inventory.INVENTORY_SIZE; i++) {
                inventory.setItem(i, new ItemStack(OTHER_ITEM, MAX_STACK));
            }
        });
        checks.await("part of a drop: the miner has what fits", LIMIT, () -> {
            if (this.progress().projected() == this.before.projected()) {
                return false;
            }

            this.checkProgress(1, 0);
            this.checkSlot(0, ITEM, MAX_STACK);
            for (int i = 1; i < Inventory.INVENTORY_SIZE; i++) {
                this.checkSlot(i, OTHER_ITEM, MAX_STACK);
            }
            this.checkOnGround(DROPPED - 1);
            return true;
        });
        this.scheduleEnd(checks, "part of a drop", () -> List.of(this.takenByMiner(1)));
    }

    /** The drop leaves the miner's reach. Nobody gets it, and it is still whole. */
    private void scheduleMovedDrop(TickedChecks checks) {
        this.scheduleDrop(checks, "moved drop", () -> { });
        this.scheduleChange(checks, "moved drop", () -> this.drop.setPos(this.onGround(OUT_OF_REACH)));
        checks.await("moved drop: the pickup is discarded", LIMIT, () -> {
            if (!this.wasDiscarded()) {
                return false;
            }
            this.checkOnGround(DROPPED);
            return true;
        });
        this.scheduleEnd(checks, "moved drop", List::of);
    }

    /** Something else removes the drop. The miner gets nothing of it. */
    private void scheduleRemovedDrop(TickedChecks checks) {
        this.scheduleDrop(checks, "removed drop", () -> { });
        this.scheduleChange(checks, "removed drop", () -> this.drop.discard());
        checks.await("removed drop: the pickup is discarded", LIMIT, this::wasDiscarded);
        this.scheduleEnd(checks, "removed drop", List::of);
    }

    /**
     * Something else takes part of the drop. The pickup of the whole drop is discarded, and the next takes the rest.
     */
    private void scheduleSmallerDrop(TickedChecks checks) {
        this.scheduleDrop(checks, "smaller drop", () -> { });
        this.scheduleChange(checks, "smaller drop", () ->
                this.drop.setItem(this.drop.getItem().copyWithCount(LESS_DROPPED)));
        checks.await("smaller drop: the miner has the rest", LIMIT, () -> {
            if (!this.wasTakenAgain(LESS_DROPPED)) {
                return false;
            }
            this.checkSlot(0, ITEM, LESS_DROPPED);
            return true;
        });
        this.scheduleEnd(checks, "smaller drop", () -> List.of(this.takenByMiner(LESS_DROPPED)));
    }

    /**
     * Something else fills the slot that the pickup was worked out for. That stays, and the next takes another slot.
     */
    private void scheduleChangedInventory(TickedChecks checks) {
        this.scheduleDrop(checks, "changed inventory", () -> { });
        this.scheduleChange(checks, "changed inventory", () ->
                this.miner.player().getInventory().setItem(0, new ItemStack(OTHER_ITEM)));
        checks.await("changed inventory: the miner has both", LIMIT, () -> {
            if (!this.wasTakenAgain(DROPPED)) {
                return false;
            }
            this.checkSlot(0, OTHER_ITEM, 1);
            this.checkSlot(1, ITEM, DROPPED);
            return true;
        });
        this.scheduleEnd(checks, "changed inventory", () -> List.of(this.takenByMiner(DROPPED)));
    }

    /** Both touch the drop in the same tick. Either may win, but one gets all of it and the other nothing. */
    private void scheduleRivals(TickedChecks checks) {
        this.scheduleDrop(checks, "one drop for two", () -> { });
        checks.await("one drop for two: both touches are answered", LIMIT, () -> {
            PickupProgress now = this.progress();
            if (now.projected() == this.before.projected() || now.settled() < now.submitted()) {
                return false;
            }

            check(now.submitted() >= this.before.submitted() + 2, "only one player's touch went to a turn");
            this.checkProgress(1, 0);
            check(this.drop.isRemoved(), "the drop is still there after it was taken");
            return true;
        });
        this.scheduleEnd(checks, "one drop for two", () -> {
            int minerHas = this.miner.count();
            int watcherHas = this.watcher.count();
            check(minerHas == DROPPED && watcherHas == 0 || minerHas == 0 && watcherHas == DROPPED,
                    () -> "of " + DROPPED + " items the miner got " + minerHas + " and the watcher " + watcherHas);
            Picker winner = minerHas == DROPPED ? this.miner : this.watcher;
            return List.of(new ItemTaken(this.drop.getId(), winner.player().getId(), DROPPED));
        });
    }

    /**
     * Adds a drop and lets players take it once both clients have it, because only they are told who took it.
     *
     * @param arrange fills the inventories, which are empty before
     */
    private void scheduleDrop(TickedChecks checks, String name, Runnable arrange) {
        checks.then(name + ": add it", () -> {
            this.pickers.forEach(picker -> picker.player().getInventory().clearContent());
            arrange.run();

            Vec3 spot = this.onGround(DROP);
            this.drop = new ItemEntity(this.level, spot.x, spot.y, spot.z, new ItemStack(ITEM, DROPPED), 0, 0, 0);
            this.drop.setNeverPickUp();
            check(this.level.addFreshEntity(this.drop), "the drop was not added");
        });
        checks.await(name + ": both clients see it", LIMIT, () -> {
            boolean seen = true;
            for (Picker picker : this.pickers) {
                picker.view().checkConnected();
                seen &= picker.view().entity(this.drop.getId()) != null;
            }
            return seen;
        });
        checks.then(name + ": let it be taken", () -> {
            for (int i = 0; i < this.marks.length; i++) {
                this.marks[i] = this.pickers.get(i).view().mark();
            }
            this.before = this.progress();
            this.drop.setNoPickUpDelay();
        });
    }

    /** Changes live state in the tick in which the miner touches the drop, before the answer can get there. */
    private void scheduleChange(TickedChecks checks, String name, Runnable change) {
        checks.await(name + ": change it after the touch", LIMIT, () -> {
            if (this.progress().submitted() == this.before.submitted()) {
                return false;
            }

            this.checkProgress(0, 0);
            check(this.miner.count() == 0, "the miner has the drop in the tick of the touch");
            this.checkOnGround(DROPPED);
            change.run();
            return true;
        });
    }

    /**
     * Removes what is left of the drop. Its removal is the last that a client hears of it, so by then the client has
     * heard of everything that was taken.
     *
     * @param expected asked for once the pickup is over, because only then it is known who took the drop
     */
    private void scheduleEnd(TickedChecks checks, String name, Supplier<List<ItemTaken>> expected) {
        checks.then(name + ": remove what is left", () -> {
            if (!this.drop.isRemoved()) {
                this.drop.discard();
            }
        });
        checks.await(name + ": both clients heard what was taken", LIMIT, () -> {
            List<ItemTaken> taken = expected.get();
            boolean all = true;
            for (int i = 0; i < this.marks.length; i++) {
                all &= this.heardOfAll(this.pickers.get(i).view(), this.marks[i], taken);
            }
            return all;
        });
    }

    /** False until the client has heard of the removal. */
    private boolean heardOfAll(ClientView view, long mark, List<ItemTaken> expected) {
        view.checkConnected();
        int id = this.drop.getId();
        List<ItemTaken> taken = new ArrayList<>();
        for (Observation observation : view.since(mark, Observation.class)) {
            if (observation instanceof ItemTaken item && item.item() == id) {
                taken.add(item);
            } else if (observation instanceof EntityRemoved removed && removed.entity() == id) {
                check(taken.equals(expected), () -> "a client heard of " + taken + " instead of " + expected);
                return true;
            }
        }
        return false;
    }

    private ItemTaken takenByMiner(int amount) {
        return new ItemTaken(this.drop.getId(), this.miner.player().getId(), amount);
    }

    /** Whether the only pickup came to nothing, without a trace at the miner. */
    private boolean wasDiscarded() {
        if (this.progress().discarded() == this.before.discarded()) {
            return false;
        }
        this.checkProgress(0, 1);
        check(this.miner.count() == 0, "the miner got something of a pickup that was discarded");
        return true;
    }

    /** Whether a second pickup took the whole drop after the first was discarded. */
    private boolean wasTakenAgain(int count) {
        if (this.progress().projected() == this.before.projected()) {
            return false;
        }
        this.checkProgress(1, 1);
        check(this.miner.count() == count, () -> "the miner has " + this.miner.count() + " items of " + count);
        check(this.drop.isRemoved(), "the drop is still there after it was taken");
        return true;
    }

    /** What has happened since {@link #before}. Without these counts, vanilla's own pickup could pass the checks. */
    private void checkProgress(int projected, int discarded) {
        PickupProgress now = this.progress();
        check(now.projected() == this.before.projected() + projected
                        && now.discarded() == this.before.discarded() + discarded,
                () -> projected + " pickups should have been projected and " + discarded + " discarded: from "
                        + this.before + " to " + now);
    }

    private void checkSlot(int slot, Item item, int count) {
        ItemStack stack = this.miner.player().getInventory().getItem(slot);
        check(stack.is(item) && stack.getCount() == count,
                () -> "the miner's slot " + slot + " has " + stack + " instead of " + count + " " + item);
    }

    private void checkOnGround(int count) {
        ItemStack stack = this.drop.getItem();
        check(!this.drop.isRemoved() && stack.is(ITEM) && stack.getCount() == count,
                () -> "the drop is " + this.drop + " with " + stack + " instead of " + count);
    }

    private PickupProgress progress() {
        PickupTurns pickups = Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").pickups();
        return pickups.progress();
    }
}
