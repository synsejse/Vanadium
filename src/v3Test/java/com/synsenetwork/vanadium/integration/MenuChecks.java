package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.menu.MenuGate;
import com.synsenetwork.vanadium.menu.MenuParity;
import com.synsenetwork.vanadium.menu.MenuProgress;
import com.synsenetwork.vanadium.menu.MenuTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerGamePacketListener;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClosePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.phys.AABB;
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
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players click in a chest, a double chest and a barrel: alone, and both for one stack. Between a click
 * and its landing a slot changes, the chest breaks, or the player moves away, drops the item or closes the menu. Each
 * time all items are in exactly one place. At last one player's turn is held on its worker while the other's click
 * lands.
 *
 * <p>The test client has no menus. So the packets begin where its event loop would leave them, in the server's queue,
 * and go through the connection's own handler from there.
 *
 * <p>Packets are handled before the level's tick and clicks land during it, so what {@link #interference} does at the
 * start of the level's tick always comes between the two. Whether a worker answers in time is not for the checks to
 * say. Every try has to end well, and is repeated up to {@value #MAX_TRIES} times until one was about it.
 */
final class MenuChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Both players reach all containers, and nothing from the last place. */
    private static final Vec3 MINER = new Vec3(45.5, 0, 32.5);
    private static final Vec3 RIVAL = new Vec3(47.5, 0, 32.5);
    private static final Vec3 OUT_OF_REACH = new Vec3(45.5, 0, 46.5);
    private static final BlockPos CHEST = new BlockPos(44, 0, 30);

    /** The half with the menu's first slots. The other is east of it. */
    private static final BlockPos DOUBLE_CHEST = new BlockPos(46, 0, 30);
    private static final BlockPos BARREL = new BlockPos(49, 0, 30);

    /** Around the containers and the players, for what was dropped. In blocks. */
    private static final double DROP_DISTANCE = 8.0;

    private static final Item ITEM = Items.DIRT;

    /** Only takes up slots, and isn't counted. */
    private static final Item OTHER_ITEM = Items.COBBLESTONE;

    /** Odd, so that the halves differ. */
    private static final int ITEMS = 9;
    private static final int TAKEN_HALF = 5;

    /** Of every container here, and of half a double chest. */
    private static final int CONTAINER_SLOTS = 27;

    /** The inventory's number of its first slot behind the hotbar, which is the first one in a menu. */
    private static final int MAIN_INVENTORY = 9;
    private static final int LAST_HOTBAR = 8;

    private static final int PARITY_SEEDS = 20;
    private static final int PARITY_CLICKS = 200;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_menu_checks", "release");

    /** How far a try is. */
    private enum Stage {
        /** The players aren't in their places yet. */
        PREPARING,
        /** The packets are in the server's queue. */
        CLICKING,
        /** They have been handled, and the level's tick has begun. */
        ARRIVED
    }

    /** Holds the first click that a turn works out for one viewer, and lets all others pass. */
    private static final class HeldClick implements MenuGate {
        private final UUID viewer;
        private final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldClick(UUID viewer) {
            this.viewer = viewer;
        }

        @Override
        public void decided(UUID viewer) {
            if (!viewer.equals(this.viewer) || !this.held.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held click was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held click was interrupted", e);
            }
        }
    }

    /**
     * A connected player, and what to give back at the end.
     *
     * @param items copies of all slots
     */
    private record Viewer(ServerPlayer player, ClientView view, Vec3 home, List<ItemStack> items, int selected) {
        static Viewer of(MinecraftServer server, TestClient client) {
            int id = client.view().player();
            ServerPlayer player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                items.add(player.getInventory().getItem(i).copy());
            }
            return new Viewer(player, client.view(), player.position(), items,
                    player.getInventory().getSelectedSlot());
        }

        void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
            this.player.getInventory().setSelectedSlot(this.selected);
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

        ItemStack carried() {
            return this.player.containerMenu.getCarried();
        }

        /** With those on the cursor. */
        int count() {
            ItemStack carried = this.carried();
            return this.player.getInventory().countItem(ITEM) + (carried.is(ITEM) ? carried.getCount() : 0);
        }

        boolean hasClosedMenu() {
            return this.player.containerMenu == this.player.inventoryMenu;
        }
    }

    /**
     * @param block   the container that both players open. Its first slot has the only items, and they have nothing
     * @param arrange changes that before they open it, or null
     * @param clicks  sends the packets, all in one tick
     * @param change  what happens while a click is open, or null
     * @param outcome checks the items once all clicks have ended. False if the try missed what it is about
     */
    private record Trial(String name, BlockPos block, @Nullable Runnable arrange, Runnable clicks,
                         @Nullable Runnable change, BooleanSupplier outcome) {
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on. */
    private Viewer miner;
    private Viewer rival;

    /** Of the current try. */
    private Stage stage = Stage.PREPARING;
    private int tries;

    /** How far the level's clicks, and the miner's menu, were before the packets. */
    private MenuProgress before = new MenuProgress(0, 0, 0, 0, 0, 0);
    private int stateBefore;

    /** Whether two clicks were open when the level's tick began. */
    private boolean openTogether;

    /** What happens at the start of the level's tick if a click is open, or null. */
    private @Nullable Runnable interference;

    private @Nullable HeldClick hold;

    /** @param independence has the players */
    MenuChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
    }

    void schedule(TickedChecks checks) {
        checks.then("menus: bring the players to the chests", this::begin);
        checks.await("menus: the players are there", LIMIT, this::areInPlace);
        checks.then("menus: a turn's rules are vanilla's", () -> {
            for (int seed = 0; seed < PARITY_SEEDS; seed++) {
                MenuParity.compare(this.miner.player(), seed, PARITY_CLICKS);
            }
        });

        this.scheduleClicks(checks);
        this.scheduleInterference(checks);
        this.scheduleHeldTurn(checks);

        checks.then("menus: give the players back what they had", this::end);
        checks.await("menus: the players are back", LIMIT, () -> this.miner.isAt(this.miner.home())
                && this.rival.isAt(this.rival.home()));
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.miner = Viewer.of(this.server, clients.get(0));
        this.rival = Viewer.of(this.server, clients.get(1));
        for (Viewer viewer : List.of(this.miner, this.rival)) {
            check(viewer.player().level() == this.level && viewer.player().gameMode.isSurvival(),
                    () -> viewer.player() + " is not in survival mode in the overworld");
        }
        this.miner.goTo(this.onGround(MINER));
        this.rival.goTo(this.onGround(RIVAL));
    }

    private void end() {
        this.menus().setGate(MenuGate.OPEN);
        for (Viewer viewer : List.of(this.miner, this.rival)) {
            viewer.player().closeContainer();
            viewer.restoreItems();
            viewer.goTo(viewer.home());
        }
        for (BlockPos block : List.of(CHEST, DOUBLE_CHEST, DOUBLE_CHEST.east(), BARREL)) {
            this.containerAt(block).clearContent();
            this.level.removeBlock(this.onGround(block), false);
        }
        this.discardDrops();
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private BlockPos onGround(BlockPos block) {
        return block.above(this.groundY);
    }

    private boolean areInPlace() {
        return this.miner.isAt(this.onGround(MINER)) && this.rival.isAt(this.onGround(RIVAL))
                && this.level.isPositionEntityTicking(this.onGround(CHEST))
                && this.level.isPositionEntityTicking(this.onGround(BARREL));
    }

    private void scheduleClicks(TickedChecks checks) {
        this.scheduleTrial(checks, new Trial("whole stack", CHEST, null, () -> this.take(this.miner), null, () -> {
            this.checkSlot(CHEST, 0, 0);
            this.checkCarried(this.miner, ITEMS);
            // The client had guessed that nothing would happen.
            check(this.miner.player().containerMenu.getStateId() != this.stateBefore, "the slot was not corrected");
            return this.haveInstalled(1);
        }));
        this.scheduleTrial(checks, new Trial("right guess", CHEST, null, () -> this.click(this.miner, 0, 0,
                ContainerInput.PICKUP, Int2ObjectMaps.singleton(0, HashedStack.EMPTY)), null, () -> {
            this.checkCarried(this.miner, ITEMS);
            check(this.miner.player().containerMenu.getStateId() == this.stateBefore, "a right slot was corrected");
            return this.haveInstalled(1);
        }));
        this.scheduleTrial(checks, new Trial("half a stack", CHEST, null, () ->
                this.click(this.miner, 0, 1, ContainerInput.PICKUP), null, () -> {
            this.checkSlot(CHEST, 0, ITEMS - TAKEN_HALF);
            this.checkCarried(this.miner, TAKEN_HALF);
            return this.haveInstalled(1);
        }));
        this.scheduleTrial(checks, new Trial("shift-click to the player", CHEST, null, () ->
                this.click(this.miner, 0, 0, ContainerInput.QUICK_MOVE), null, () -> {
            this.checkInventory(this.miner, LAST_HOTBAR, ITEMS);
            return this.haveInstalled(1);
        }));
        this.scheduleTrial(checks, new Trial("shift-click to a barrel", BARREL, () -> {
            this.containerAt(BARREL).clearContent();
            this.miner.player().getInventory().setItem(MAIN_INVENTORY, new ItemStack(ITEM, ITEMS));
        }, () -> this.click(this.miner, CONTAINER_SLOTS, 0, ContainerInput.QUICK_MOVE), null, () -> {
            this.checkSlot(BARREL, 0, ITEMS);
            return this.haveInstalled(1);
        }));
        this.scheduleTrial(checks, new Trial("both halves of a double chest", DOUBLE_CHEST, null, () -> {
            this.take(this.miner);
            this.click(this.miner, 2 * CONTAINER_SLOTS - 1, 0, ContainerInput.PICKUP);
        }, null, () -> {
            check(this.miner.carried().isEmpty(), "the second click did not place the stack");
            this.checkSlot(DOUBLE_CHEST, 0, 0);
            this.checkSlot(DOUBLE_CHEST.east(), CONTAINER_SLOTS - 1, ITEMS);
            return this.haveInstalled(2);
        }));
        this.scheduleTrial(checks, new Trial("one stack for two", CHEST, null, () -> {
            this.take(this.miner);
            this.take(this.rival);
        }, null, () -> {
            this.checkSlot(CHEST, 0, 0);
            int minerHas = this.miner.count();
            int rivalHas = this.rival.count();
            check(Math.max(minerHas, rivalHas) == ITEMS && Math.min(minerHas, rivalHas) == 0,
                    () -> "the miner has " + minerHas + " items and the rival " + rivalHas);
            return this.openTogether && this.haveInstalled(2);
        }));
    }

    /** In each of these something else comes between the click and its landing. */
    private void scheduleInterference(TickedChecks checks) {
        this.scheduleTrial(checks, new Trial("slot changed as by a hopper", CHEST, null, () -> this.take(this.miner),
                () -> {
            Container chest = this.containerAt(CHEST);
            chest.setItem(CONTAINER_SLOTS - 1, chest.removeItem(0, 1));
        }, () -> {
            this.checkSlot(CHEST, 0, 0);
            this.checkSlot(CHEST, CONTAINER_SLOTS - 1, 1);
            this.checkCarried(this.miner, ITEMS - 1);
            return this.wasHandedOver();
        }));
        // The stack was to go into the second slot, and no slot that the click changes is different.
        this.scheduleTrial(checks, new Trial("shift-click when an earlier slot gets free", BARREL, () -> {
            this.containerAt(BARREL).setItem(0, new ItemStack(OTHER_ITEM));
            this.miner.player().getInventory().setItem(MAIN_INVENTORY, new ItemStack(ITEM, ITEMS));
        }, () -> this.click(this.miner, CONTAINER_SLOTS, 0, ContainerInput.QUICK_MOVE),
                () -> this.containerAt(BARREL).setItem(0, ItemStack.EMPTY), () -> {
            this.checkSlot(BARREL, 0, ITEMS);
            return this.wasHandedOver();
        }));
        this.scheduleTrial(checks, new Trial("shift-click when a full inventory gets room", CHEST, () -> {
            for (int i = 0; i < Inventory.INVENTORY_SIZE; i++) {
                this.miner.player().getInventory().setItem(i, new ItemStack(OTHER_ITEM));
            }
        }, () -> this.click(this.miner, 0, 0, ContainerInput.QUICK_MOVE), () ->
                this.miner.player().getInventory().setItem(MAIN_INVENTORY, ItemStack.EMPTY), () -> {
            this.checkSlot(CHEST, 0, 0);
            this.checkInventory(this.miner, MAIN_INVENTORY, ITEMS);
            return this.wasHandedOver();
        }));
        this.scheduleTrial(checks, new Trial("broken chest", CHEST, null, () -> this.take(this.miner), () ->
                this.level.destroyBlock(this.onGround(CHEST), false), () -> {
            check(this.miner.count() == 0, "the miner has items of a chest that is gone");
            check(this.countDrops() == ITEMS, "the chest did not drop its items");
            return this.wasHandedOver();
        }));
        this.scheduleTrial(checks, new Trial("player out of reach", CHEST, null, () -> this.take(this.miner), () ->
                this.miner.player().setPos(this.onGround(OUT_OF_REACH)), () -> {
            this.checkSlot(CHEST, 0, ITEMS);
            check(this.miner.count() == 0, "the miner took items from afar");
            return this.wasHandedOver();
        }));
        // It was in reach when the click came, so that ends first. The stack comes along.
        this.scheduleTrial(checks, new Trial("teleported player", CHEST, null, () -> this.take(this.miner), () ->
                this.miner.goTo(this.onGround(OUT_OF_REACH)), () -> {
            this.checkSlot(CHEST, 0, 0);
            check(this.miner.count() == ITEMS, "the miner lost the stack on the way");
            return true;
        }));
        this.scheduleTrial(checks, new Trial("menu closed behind a click", CHEST, null, () -> {
            this.take(this.miner);
            this.send(this.miner, new ServerboundContainerClosePacket(this.miner.player().containerMenu.containerId));
        }, null, () -> {
            this.checkSlot(CHEST, 0, 0);
            check(this.miner.hasClosedMenu(), "the menu is still open");
            check(this.miner.player().getInventory().countItem(ITEM) == ITEMS,
                    "the stack on the cursor did not get into the inventory");
            return this.haveEnded(1);
        }));
        this.scheduleTrial(checks, new Trial("dropped behind a click", CHEST, () ->
                this.miner.player().getInventory().setSelectedSlot(LAST_HOTBAR), () -> {
            this.click(this.miner, 0, 0, ContainerInput.QUICK_MOVE);
            this.send(this.miner, new ServerboundPlayerActionPacket(
                    ServerboundPlayerActionPacket.Action.DROP_ALL_ITEMS, BlockPos.ZERO, Direction.DOWN));
        }, null, () -> {
            this.checkSlot(CHEST, 0, 0);
            check(this.miner.count() == 0 && this.countDrops() == ITEMS, "the miner did not drop the stack");
            return this.haveEnded(1);
        }));
    }

    /** One worker is held with the miner's click, and nobody waits for it: neither that click nor the rival. */
    private void scheduleHeldTurn(TickedChecks checks) {
        checks.then("menus, held turn: hold the miner's next one", () -> {
            this.hold = new HeldClick(this.miner.player().getUUID());
            this.menus().setGate(this.hold);
        });
        this.scheduleTrial(checks, new Trial("held turn", CHEST, null, () -> this.take(this.miner), null, () -> {
            this.checkCarried(this.miner, ITEMS);
            if (Objects.requireNonNull(this.hold).held.get() == null) {
                // Vanilla had the click before a worker came to it.
                return false;
            }
            this.checkHeld();
            return this.wasHandedOver();
        }));
        // The gate lets everybody else pass.
        this.scheduleTrial(checks, new Trial("another player during a held turn", CHEST, null, () ->
                this.take(this.rival), null, () -> {
            this.checkCarried(this.rival, ITEMS);
            this.checkHeld();
            return this.haveInstalled(1);
        }));

        checks.then("menus, held turn: release it", () -> {
            this.checkHeld();
            this.before = this.menus().progress();
            this.release();
        });
        checks.await("menus, held turn: it finds that its click has ended", LIMIT, () ->
                this.menus().progress().retried() > this.before.retried());
        checks.then("menus, held turn: the late click moved nothing", () -> {
            MenuProgress now = this.menus().progress();
            check(now.decided() == this.before.decided() && now.finished() == this.before.finished(),
                    () -> "the late click was published: " + this.before + " became " + now);
            this.checkCarried(this.rival, ITEMS);
            check(this.miner.count() == 0, "the late click gave the miner items");
            this.checkTotal();
        });
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    private void checkHeld() {
        HeldClick hold = Objects.requireNonNull(this.hold);
        Thread worker = hold.held.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(hold.released.getCount() == 1, "the turn was released");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the click isn't held in a turn");
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    private void scheduleTrial(TickedChecks checks, Trial trial) {
        checks.then("menus, " + trial.name() + ": begin", () -> {
            this.tries = 0;
            this.prepare();
        });
        checks.await("menus, " + trial.name() + ": a try that is about it ends well", LIMIT, () ->
                this.advance(trial));
    }

    /** Takes the try a stage further if it is ready for that. True once a try was about what it should be about. */
    private boolean advance(Trial trial) {
        switch (this.stage) {
            case PREPARING -> {
                if (this.areInPlace()) {
                    this.arrange(trial);
                }
            }
            case CLICKING -> {
                // The level has not ticked since.
            }
            case ARRIVED -> {
                MenuProgress now = this.menus().progress();
                if (now.finished() == now.submitted()) {
                    return this.finish(trial);
                }
            }
        }
        return false;
    }

    /** Closes the menus and brings back whoever a try has moved. */
    private void prepare() {
        this.stage = Stage.PREPARING;
        this.miner.player().closeContainer();
        this.rival.player().closeContainer();
        if (!this.miner.isAt(this.onGround(MINER))) {
            this.miner.goTo(this.onGround(MINER));
        }
    }

    /** Puts the items into the container, opens it for both, and clicks. */
    private void arrange(Trial trial) {
        this.placeContainers();
        this.discardDrops();
        this.miner.player().getInventory().clearContent();
        this.rival.player().getInventory().clearContent();
        this.containerAt(trial.block()).setItem(0, new ItemStack(ITEM, ITEMS));
        if (trial.arrange() != null) {
            trial.arrange().run();
        }

        BlockPos block = this.onGround(trial.block());
        for (Viewer viewer : List.of(this.miner, this.rival)) {
            viewer.player().openMenu(this.level.getBlockState(block).getMenuProvider(this.level, block));
            check(!viewer.hasClosedMenu(), () -> viewer.player() + " could not open the menu");
        }
        this.checkTotal();

        this.before = this.menus().progress();
        this.stateBefore = this.miner.player().containerMenu.getStateId();
        this.openTogether = false;
        this.interference = trial.change();
        this.stage = Stage.CLICKING;
        trial.clicks().run();
    }

    private boolean finish(Trial trial) {
        this.checkTotal();
        // A click that was never open had nothing happen to it. Vanilla did it at once.
        boolean wasAboutIt = this.interference == null && trial.outcome().getAsBoolean();
        this.interference = null;
        this.tries++;
        if (!wasAboutIt) {
            check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was about '" + trial.name() + "'");
            this.prepare();
        }
        return wasAboutIt;
    }

    /** Behind the packets, and before the level's clicks are settled. */
    private void startLevelTick(ServerLevel ticked) {
        if (ticked != this.level || this.stage != Stage.CLICKING) {
            return;
        }
        this.stage = Stage.ARRIVED;
        MenuProgress now = this.menus().progress();
        long open = now.submitted() - now.finished();
        this.openTogether = open == 2;
        if (open > 0 && this.interference != null) {
            this.interference.run();
            this.interference = null;
        }
    }

    /** All of them empty. What is known to fit together needs no updates of its shape. */
    private void placeContainers() {
        BlockState half = Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.SOUTH);
        this.placeContainer(CHEST, Blocks.CHEST.defaultBlockState());
        this.placeContainer(DOUBLE_CHEST, half.setValue(ChestBlock.TYPE, ChestType.RIGHT));
        this.placeContainer(DOUBLE_CHEST.east(), half.setValue(ChestBlock.TYPE, ChestType.LEFT));
        this.placeContainer(BARREL, Blocks.BARREL.defaultBlockState());
    }

    private void placeContainer(BlockPos block, BlockState state) {
        BlockPos at = this.onGround(block);
        if (!this.level.getBlockState(at).is(state.getBlock())) {
            check(this.level.setBlock(at, state, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE),
                    () -> "no container at " + at);
        }
        this.containerAt(block).clearContent();
    }

    /** @param block in blocks from the floor */
    private Container containerAt(BlockPos block) {
        return (Container) Objects.requireNonNull(this.level.getBlockEntity(this.onGround(block)),
                () -> "no container at " + block);
    }

    /** All of the stack in the first slot. */
    private void take(Viewer viewer) {
        this.click(viewer, 0, 0, ContainerInput.PICKUP);
    }

    /** From a client that guesses that nothing happens. */
    private void click(Viewer viewer, int slot, int button, ContainerInput input) {
        this.click(viewer, slot, button, input, Int2ObjectMaps.emptyMap());
    }

    private void click(Viewer viewer, int slot, int button, ContainerInput input, Int2ObjectMap<HashedStack> guessed) {
        this.send(viewer, new ServerboundContainerClickPacket(viewer.player().containerMenu.containerId,
                viewer.player().containerMenu.getStateId(), (short) slot, (byte) button, input, guessed,
                HashedStack.EMPTY));
    }

    private void send(Viewer viewer, Packet<ServerGamePacketListener> packet) {
        this.server.packetProcessor().scheduleIfPossible(viewer.player().connection, packet);
    }

    private boolean haveInstalled(int clicks) {
        return this.menus().progress().installed() == this.before.installed() + clicks;
    }

    private boolean wasHandedOver() {
        return this.menus().progress().handedOver() == this.before.handedOver() + 1;
    }

    /** Whether so many clicks went to a turn, whoever did them in the end. */
    private boolean haveEnded(int clicks) {
        return this.menus().progress().finished() == this.before.finished() + clicks;
    }

    private int itemsAt(BlockPos block, int slot) {
        ItemStack stack = this.containerAt(block).getItem(slot);
        return stack.is(ITEM) ? stack.getCount() : 0;
    }

    private void checkSlot(BlockPos block, int slot, int expected) {
        int count = this.itemsAt(block, slot);
        check(count == expected, () -> "slot " + slot + " at " + block + " has " + count + " items instead of "
                + expected);
    }

    private void checkInventory(Viewer viewer, int slot, int expected) {
        ItemStack stack = viewer.player().getInventory().getItem(slot);
        check(stack.is(ITEM) && stack.getCount() == expected, () -> viewer.player() + " has " + stack
                + " in slot " + slot + " instead of " + expected + " items");
    }

    private void checkCarried(Viewer viewer, int expected) {
        ItemStack carried = viewer.carried();
        check(carried.is(ITEM) && carried.getCount() == expected, () -> viewer.player() + " carries " + carried
                + " instead of " + expected + " items");
    }

    /** Whatever happened, the items are all there, and once. */
    private void checkTotal() {
        int inContainers = 0;
        for (BlockPos block : List.of(CHEST, DOUBLE_CHEST, DOUBLE_CHEST.east(), BARREL)) {
            inContainers += this.countIn(block);
        }
        String counted = inContainers + " items in containers, " + this.countDrops() + " on the ground, "
                + this.miner.count() + " with the miner and " + this.rival.count() + " with the rival";
        int total = inContainers + this.countDrops() + this.miner.count() + this.rival.count();
        check(total == ITEMS, () -> counted + " instead of " + ITEMS);
    }

    /** 0 if there is no container any more. */
    private int countIn(BlockPos block) {
        return this.level.getBlockEntity(this.onGround(block)) instanceof Container container
                ? container.countItem(ITEM) : 0;
    }

    private List<ItemEntity> drops() {
        AABB area = new AABB(this.onGround(CHEST)).minmax(new AABB(this.onGround(BARREL))).inflate(DROP_DISTANCE);
        return this.level.getEntitiesOfClass(ItemEntity.class, area);
    }

    private int countDrops() {
        int count = 0;
        for (ItemEntity drop : this.drops()) {
            count += drop.getItem().is(ITEM) ? drop.getItem().getCount() : 0;
        }
        return count;
    }

    private void discardDrops() {
        this.drops().forEach(Entity::discard);
    }

    private MenuTurns menus() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level").menus();
    }
}
