package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.Observation.CursorChanged;
import com.synsenetwork.vanadium.live.Observation.MenuClosed;
import com.synsenetwork.vanadium.live.Observation.MenuContents;
import com.synsenetwork.vanadium.live.Observation.MenuOpened;
import com.synsenetwork.vanadium.live.Observation.MenuSlotChanged;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.menu.MenuGate;
import com.synsenetwork.vanadium.menu.MenuProgress;
import com.synsenetwork.vanadium.menu.MenuTurns;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.world.WorldSimulation;
import io.netty.channel.Channel;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two players on real connections open one chest and click in it, with right and wrong guesses, an outdated state
 * number, and both for one stack. Then one's turn is held while the other player, a hopper or the chest's end comes
 * first, and at last a third player disconnects with a click open. {@link MenuChecks} looks at the server's side. Here
 * it is about what the clients are told, in which order, and that what they show is what the server has.
 *
 * <p>After the clicks each client gets one more packet, the fence. Once it has that, it has all that the server had to
 * say about them, so the checks can also tell that there was nothing.
 *
 * <p>A turn that is held can't decide its click, and the third time that the level settles its clicks vanilla does it.
 * What changes the chest meanwhile at the start of a level's tick is always in time. The other player's packet may not
 * be, so a try that missed what it is about is repeated, up to {@value #MAX_TRIES} times.
 */
final class MenuNetworkChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. All three reach the chest, and are too far to pick up what it drops. */
    private static final Vec3 MINER = new Vec3(44.5, 0, 32.5);
    private static final Vec3 RIVAL = new Vec3(48.5, 0, 32.5);
    private static final Vec3 LEAVER = new Vec3(46.5, 0, 33.5);
    private static final BlockPos CHEST = new BlockPos(46, 0, 30);

    /** Air that nobody changes, above the chest. */
    private static final int FENCE_HEIGHT = 5;

    private static final String LEAVER_NAME = "MenuLeaver";

    /** Around the chest, for what was dropped. In blocks. */
    private static final double DROP_DISTANCE = 8.0;

    private static final Item ITEM = Items.DIRT;
    private static final int ITEMS = 9;

    private static final int HOPPER_SLOTS = 5;
    private static final int STACK = 64;

    /** All that fit but one, so that the hopper takes exactly one from the chest. */
    private static final int HOPPER_ITEMS = HOPPER_SLOTS * STACK - 1;

    /** Vanilla's state numbers begin again after this one. */
    private static final int MAX_STATE = 32767;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final int PLACE_ALONE = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE;
    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final long CLOSE_SECONDS = 10;

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE =
            Identifier.fromNamespaceAndPath("vanadium_menu_network_checks", "release");

    /** How far a try is. */
    private enum Stage {
        /** The players aren't in their places yet, or have menus open. */
        PREPARING,
        /** They have used the chest. */
        OPENING,
        /** They have clicked. */
        CLICKING,
        /** The server is done with the clicks. */
        LANDED,
        /** The clients show what the server has, and the fences are on their way. */
        FENCED
    }

    /** One player with both ends of their connection, and what to give back at the end. */
    private static final class Viewer {
        private final TestClient client;
        private final ClientView view;
        private final ServerPlayer player;

        /** Where they click. */
        private final Vec3 spot;
        private final Vec3 home;

        /** Copies of all slots. */
        private final List<ItemStack> items = new ArrayList<>();
        private final int selected;

        /** What the client is asked about came after this. */
        private long mark;

        /** The number of the use of the chest. */
        private int opening;

        /** The chest's menu, and the client's state number in it before the clicks. */
        private int menu;
        private int stateBefore;

        /** The fence came after this. */
        private long fenceMark;
        private boolean hasLeft;

        private Viewer(MinecraftServer server, TestClient client, Vec3 spot) {
            this.client = client;
            this.view = client.view();
            this.spot = spot;
            int id = this.view.player();
            this.player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            this.home = this.player.position();
            for (int i = 0; i < this.player.getInventory().getContainerSize(); i++) {
                this.items.add(this.player.getInventory().getItem(i).copy());
            }
            this.selected = this.player.getInventory().getSelectedSlot();
        }

        private void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
            this.player.getInventory().setSelectedSlot(this.selected);
        }

        private void goTo(Vec3 place) {
            check(this.player.teleportTo(this.player.level(), place.x, place.y, place.z, Set.of(),
                    this.player.getYRot(), this.player.getXRot(), false), () -> this.player + " was not placed");
        }

        private boolean isAt(Vec3 place) {
            this.view.checkConnected();
            return this.view.status() == ClientView.Status.READY
                    && this.view.placement().position().distanceTo(place) < SAME_PLACE
                    && this.player.position().distanceTo(place) < SAME_PLACE;
        }

        private boolean hasClosedMenu() {
            return this.player.containerMenu == this.player.inventoryMenu;
        }

        private void closeMenu() {
            if (!this.hasClosedMenu()) {
                this.player.closeContainer();
            }
        }

        private int carried() {
            return countOf(this.player.containerMenu.getCarried());
        }

        /** With those on the cursor. */
        private int count() {
            return this.player.getInventory().countItem(ITEM) + this.carried();
        }

        /** Whether client and server have the same menu with the same state, or both none. */
        private boolean agrees() {
            this.view.checkConnected();
            ClientView.Menu seen = this.view.menu();
            if (seen == null || this.hasClosedMenu()) {
                return seen == null && this.hasClosedMenu();
            }
            AbstractContainerMenu live = this.player.containerMenu;
            if (seen.id() != live.containerId || seen.state() != live.getStateId()
                    || seen.slots().size() != live.slots.size()
                    || !ItemStack.matches(seen.cursor(), live.getCarried())) {
                return false;
            }
            for (int i = 0; i < live.slots.size(); i++) {
                if (!ItemStack.matches(seen.slots().get(i), live.getSlot(i).getItem())) {
                    return false;
                }
            }
            return true;
        }

        /** Takes the whole stack from the first slot, and expects just that. */
        private void take() {
            this.client.click(this.stateBefore, 0, 0, ContainerInput.PICKUP,
                    Int2ObjectMaps.singleton(0, ItemStack.EMPTY), new ItemStack(ITEM, ITEMS));
        }

        /** Clicks with the left button, and expects that nothing happens. */
        private void clickUnaware(int slot) {
            this.client.click(this.stateBefore, slot, 0, ContainerInput.PICKUP, Int2ObjectMaps.emptyMap(),
                    ItemStack.EMPTY);
        }

        /** All that the client was told of the chest's menu and the cursor since the mark, in its order. */
        private List<String> told() {
            List<String> told = new ArrayList<>();
            for (Observation observation : this.view.since(this.mark, Observation.class)) {
                switch (observation) {
                    case MenuOpened opened when opened.menu() == this.menu ->
                            told.add(opened.type() == MenuType.GENERIC_9x3 ? "opened" : "opened " + opened.type());
                    case MenuContents contents when contents.menu() == this.menu ->
                            told.add("contents, cursor=" + countOf(contents.cursor()));
                    case MenuSlotChanged change when change.menu() == this.menu ->
                            told.add("slot " + change.slot() + "=" + countOf(change.stack()));
                    case CursorChanged change -> told.add("cursor=" + countOf(change.stack()));
                    case MenuClosed closed when closed.menu() == this.menu -> told.add("closed");
                    default -> {
                    }
                }
            }
            return told;
        }

        private void checkTold(String... expected) {
            List<String> told = this.told();
            check(told.equals(List.of(expected)), () -> this.player + " was told " + told + " instead of "
                    + List.of(expected));
        }

        /** The guess was wrong in the end, and the last that the client heard is that its cursor has nothing. */
        private void checkToldOfLoss() {
            List<String> told = this.told();
            check(!told.isEmpty() && told.getLast().endsWith("cursor=0"),
                    () -> this.player + " lost the stack and was told " + told);
        }

        /** Each change has the number after the last one's, so none is missing, doubled or out of order. */
        private void checkStates() {
            int last = this.stateBefore;
            for (Observation observation : this.view.since(this.mark, Observation.class)) {
                int state;
                if (observation instanceof MenuSlotChanged change && change.menu() == this.menu) {
                    state = change.state();
                } else if (observation instanceof MenuContents contents && contents.menu() == this.menu) {
                    state = contents.state();
                } else {
                    continue;
                }
                int before = last;
                check(state == (before + 1 & MAX_STATE), () -> this.player + " got state " + state + " after "
                        + before);
                last = state;
            }
        }
    }

    /** Names a {@link #viewer} in a {@link Trial}, which is put together before the players are there. */
    private enum Role {
        MINER, RIVAL, LEAVER
    }

    /**
     * @param viewers who opens the chest. Its first slot has the only items, and they have nothing
     * @param held    whose first click a turn doesn't get past, or null
     * @param clicks  sends the clicks over the connections
     * @param count   how many clicks these are
     * @param change  what happens at the start of the level's tick once a click is open, or null
     * @param outcome checks the items and what the clients were told. False if the try missed what it is about
     */
    private record Trial(String name, List<Role> viewers, @Nullable Role held, Runnable clicks, int count,
                         @Nullable Runnable change, BooleanSupplier outcome) {
    }

    private static final List<Role> BOTH = List.of(Role.MINER, Role.RIVAL);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;
    private final BlockPos chest;
    private final BlockPos fence;

    /** From {@link #begin} on. */
    private Viewer miner;
    private Viewer rival;

    /** What is below the chest when no hopper is. */
    private BlockState floor;

    /** From {@link #scheduleLeaver}'s steps on. */
    private @Nullable TestClient leavingClient;
    private @Nullable Viewer leaver;

    /** Of the current try. */
    private Stage stage = Stage.PREPARING;
    private int tries;

    /** How far the level's clicks were before those of the try. */
    private MenuProgress before = new MenuProgress(0, 0, 0, 0, 0, 0);

    /** What happens at the start of the level's tick once a click is open, or null. */
    private @Nullable Runnable interference;
    private @Nullable HeldClick hold;

    /** @param independence has two of the players */
    MenuNetworkChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.chest = CHEST.above(this.groundY);
        this.fence = this.chest.above(FENCE_HEIGHT);

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.release());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> {
            if (this.leavingClient != null) {
                this.leavingClient.close();
            }
        });
    }

    /** Needs room for one more player. */
    void schedule(TickedChecks checks) {
        checks.then("menu packets: begin", this::begin);
        this.scheduleClicks(checks);
        this.scheduleHeldClicks(checks);
        this.scheduleLeaver(checks);
        checks.then("menu packets: give the players back what they had", this::end);
        checks.await("menu packets: the players are back", LIMIT, () -> this.miner.isAt(this.miner.home)
                && this.rival.isAt(this.rival.home) && this.miner.agrees() && this.rival.agrees());
        checks.then("menu packets: the clients forget about menus", () -> {
            this.miner.client.ignoreMenus();
            this.rival.client.ignoreMenus();
        });
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.floor = this.level.getBlockState(this.chest.below());
        check(this.level.getBlockState(this.chest).isAir() && this.level.getBlockState(this.fence).isAir(),
                "there is something in the place of the chest");
        this.miner = this.join(clients.get(0), MINER);
        this.rival = this.join(clients.get(1), RIVAL);
    }

    private Viewer join(TestClient client, Vec3 spot) {
        Viewer viewer = new Viewer(this.server, client, spot.add(0, this.groundY, 0));
        check(viewer.player.level() == this.level && viewer.player.gameMode.isSurvival(),
                () -> viewer.player + " is not in survival mode in the overworld");
        client.watchMenus();
        return viewer;
    }

    private void end() {
        this.menus().setGate(MenuGate.OPEN);
        for (Viewer viewer : List.of(this.miner, this.rival)) {
            viewer.closeMenu();
            viewer.restoreItems();
            viewer.goTo(viewer.home);
        }
        if (this.level.getBlockEntity(this.chest) instanceof Container container) {
            container.clearContent();
        }
        this.level.removeBlock(this.chest, false);
        this.removeHopper();
        this.discardDrops();
    }

    /** No turn is held, and nothing else changes the chest. */
    private void scheduleClicks(TickedChecks checks) {
        this.scheduleTrial(checks, new Trial("right guess", BOTH, null, () -> this.miner.take(), 1, null, () -> {
            this.checkTaken(this.miner, ITEMS);
            // Silence is vanilla's receipt for a click that did what the client expected.
            this.miner.checkTold();
            this.rival.checkTold("slot 0=0");
            return true;
        }));
        this.scheduleTrial(checks, new Trial("wrong guess", BOTH, null, () -> this.miner.clickUnaware(0), 1, null,
                () -> {
            this.checkTaken(this.miner, ITEMS);
            this.miner.checkTold("slot 0=0", "cursor=" + ITEMS);
            this.rival.checkTold("slot 0=0");
            return true;
        }));
        // The correction of the first click changes the state, so the second one's number is outdated.
        this.scheduleTrial(checks, new Trial("outdated state", BOTH, null, () -> {
            this.miner.clickUnaware(0);
            this.miner.clickUnaware(1);
        }, 2, null, () -> {
            check(this.itemsAt(0) == 0 && this.itemsAt(1) == ITEMS, "the second click did not place the stack");
            this.miner.checkTold("slot 0=0", "cursor=" + ITEMS, "contents, cursor=0");
            this.rival.checkTold("slot 0=0", "slot 1=" + ITEMS);
            return true;
        }));
        this.scheduleTrial(checks, new Trial("one stack for two", BOTH, null, () -> {
            this.miner.take();
            this.rival.take();
        }, 2, null, () -> {
            Viewer winner = this.miner.carried() > 0 ? this.miner : this.rival;
            this.checkTaken(winner, ITEMS);
            winner.checkTold();
            (winner == this.miner ? this.rival : this.miner).checkToldOfLoss();
            return true;
        }));
        this.scheduleTrial(checks, new Trial("menu closed behind a click", BOTH, null, () -> {
            this.miner.take();
            this.miner.client.closeMenu();
        }, 1, null, () -> {
            if (!this.miner.hasClosedMenu()) {
                // The second packet came ticks later.
                return false;
            }
            check(this.itemsAt(0) == 0 && this.miner.player.getInventory().countItem(ITEM) == ITEMS,
                    "the stack on the cursor did not get into the inventory");
            this.miner.checkTold();
            this.rival.checkTold("slot 0=0");
            // The client has no menu of the chest any more, so it hears of its own inventory.
            return this.miner.view.find(this.miner.mark, MenuSlotChanged.class, change ->
                    change.menu() == 0 && countOf(change.stack()) == ITEMS) != null;
        }));
    }

    /** The miner's turn is stuck on its worker, and something else gets to the stack before vanilla does the click. */
    private void scheduleHeldClicks(TickedChecks checks) {
        this.scheduleTrial(checks, new Trial("held, the rival comes first", BOTH, Role.MINER, () -> {
            this.miner.take();
            this.rival.take();
        }, 2, null, () -> {
            if (this.rival.carried() == 0) {
                // The rival's packet was late.
                this.checkTaken(this.miner, ITEMS);
                this.rival.checkToldOfLoss();
                return false;
            }
            this.checkTaken(this.rival, ITEMS);
            check(this.miner.count() == 0, "both have the stack");
            this.rival.checkTold();
            this.miner.checkToldOfLoss();
            return this.isHeld();
        }));
        this.scheduleTrial(checks, new Trial("held, a hopper takes an item", BOTH, Role.MINER, () ->
                this.miner.take(), 1, this::placeHopper, () -> {
            this.checkTaken(this.miner, ITEMS - 1);
            check(this.inHopper() == 1, "the hopper did not take one item");
            // The hopper's change reaches the client while its click is open, which outdates the click's state.
            this.miner.checkTold("slot 0=" + (ITEMS - 1), "contents, cursor=" + (ITEMS - 1));
            this.rival.checkTold("slot 0=" + (ITEMS - 1), "slot 0=0");
            return this.isHeld();
        }));
        this.scheduleTrial(checks, new Trial("held, the chest breaks", BOTH, Role.MINER, () -> this.miner.take(), 1,
                () -> check(this.level.destroyBlock(this.chest, false), "the chest did not break"), () -> {
            check(this.miner.hasClosedMenu() && this.rival.hasClosedMenu(), "a menu of the broken chest is open");
            check(this.miner.carried() == 0, "the miner has the stack of a chest that is gone");
            this.miner.checkTold("slot 0=0", "closed");
            this.rival.checkTold("slot 0=0", "closed");
            return this.isHeld();
        }));
    }

    /** A third player's connection ends while their click is open. The others stay for the checks after these. */
    private void scheduleLeaver(TickedChecks checks) {
        checks.then("menu packets: connect a third player", () -> this.leavingClient =
                TestClient.connect(LEAVER_NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("menu packets: the third player is in the game", LIMIT, () -> {
            ClientView view = Objects.requireNonNull(this.leavingClient).view();
            view.checkConnected();
            return view.status() == ClientView.Status.READY;
        });
        checks.then("menu packets: the third player joins in", () ->
                this.leaver = this.join(Objects.requireNonNull(this.leavingClient), LEAVER));

        this.scheduleTrial(checks, new Trial("held, the player disconnects", List.of(Role.LEAVER, Role.RIVAL),
                Role.LEAVER, () -> this.viewer(Role.LEAVER).take(), 1, this::disconnectLeaver, () -> {
            // The click came before the end of the connection, so it counts. Vanilla drops what is on the cursor.
            check(this.menus().progress().dropped() == this.before.dropped(), "the click was dropped");
            check(this.itemsAt(0) == 0 && this.viewer(Role.LEAVER).count() == 0,
                    "the stack is still in the chest or with the player who left");
            this.rival.checkTold("slot 0=0");
            return true;
        }));
    }

    private void scheduleTrial(TickedChecks checks, Trial trial) {
        checks.then("menu packets, " + trial.name() + ": begin", () -> {
            this.tries = 0;
            this.prepare();
        });
        checks.await("menu packets, " + trial.name() + ": a try that is about it ends well", LIMIT, () ->
                this.advance(trial));
    }

    /** Takes the try a stage further if it is ready for that. True once a try was about what it should be about. */
    private boolean advance(Trial trial) {
        switch (this.stage) {
            case PREPARING -> {
                if (this.isPrepared()) {
                    this.open(trial);
                }
            }
            case OPENING -> {
                boolean opened = true;
                for (Role role : trial.viewers()) {
                    opened &= this.hasOpened(this.viewer(role));
                }
                if (opened) {
                    this.click(trial);
                }
            }
            case CLICKING -> {
                MenuProgress now = this.menus().progress();
                if (now.submitted() == this.before.submitted() + trial.count()
                        && now.finished() == now.submitted()) {
                    this.stage = Stage.LANDED;
                }
            }
            case LANDED -> {
                // A whole tick of the players has passed, in which the server compared their menus.
                if (this.doAgree(trial)) {
                    this.sendFences(trial);
                }
            }
            case FENCED -> {
                if (this.haveFences(trial)) {
                    return this.finish(trial);
                }
            }
        }
        return false;
    }

    /** Closes all menus and brings everybody to their places. */
    private void prepare() {
        this.stage = Stage.PREPARING;
        for (Viewer viewer : this.everyone()) {
            viewer.closeMenu();
            if (!viewer.isAt(viewer.spot)) {
                viewer.goTo(viewer.spot);
            }
        }
    }

    private boolean isPrepared() {
        for (Viewer viewer : this.everyone()) {
            if (!viewer.isAt(viewer.spot) || !viewer.agrees()) {
                return false;
            }
        }
        return this.level.isPositionEntityTicking(this.chest);
    }

    /** Puts the items into the chest, and has the clients use it. */
    private void open(Trial trial) {
        this.removeHopper();
        if (!this.level.getBlockState(this.chest).is(Blocks.CHEST)) {
            check(this.level.setBlock(this.chest, Blocks.CHEST.defaultBlockState(), PLACE_ALONE),
                    "the chest was not placed");
        }
        this.discardDrops();
        for (Viewer viewer : this.everyone()) {
            viewer.player.getInventory().clearContent();
        }
        this.containerAt(this.chest).clearContent();
        this.containerAt(this.chest).setItem(0, new ItemStack(ITEM, ITEMS));

        this.stage = Stage.OPENING;
        for (Role role : trial.viewers()) {
            Viewer viewer = this.viewer(role);
            viewer.mark = viewer.view.mark();
            viewer.opening = viewer.client.useItemOn(this.chest, Direction.UP);
        }
    }

    /** The acknowledgement of the use comes behind what it has led to. */
    private boolean hasOpened(Viewer viewer) {
        boolean hasContents = false;
        for (Observation observation : viewer.view.since(viewer.mark, Observation.class)) {
            if (observation instanceof MenuContents contents && contents.menu() != 0) {
                hasContents = true;
            } else if (observation instanceof ActionsAcknowledged ack && ack.sequence() >= viewer.opening) {
                check(hasContents, () -> viewer.player + " got the acknowledgement before the chest's contents");
                return viewer.agrees();
            }
        }
        viewer.view.checkConnected();
        return false;
    }

    private void click(Trial trial) {
        for (Role role : trial.viewers()) {
            Viewer viewer = this.viewer(role);
            ClientView.Menu menu = Objects.requireNonNull(viewer.view.menu(), "the chest's menu is closed again");
            viewer.menu = menu.id();
            viewer.checkTold("opened", "contents, cursor=0");
            viewer.stateBefore = menu.state();
            viewer.mark = viewer.view.mark();
        }
        this.checkTotal();

        this.before = this.menus().progress();
        check(this.before.finished() == this.before.submitted(), "there are open clicks before the first one");
        if (trial.held() != null) {
            this.hold = new HeldClick(this.viewer(trial.held()).player.getUUID());
            this.menus().setGate(this.hold);
        }
        this.interference = trial.change();
        this.stage = Stage.CLICKING;
        trial.clicks().run();
    }

    /** Behind the packets, and before the level's clicks are settled. */
    private void startLevelTick(ServerLevel ticked) {
        if (ticked != this.level || this.stage != Stage.CLICKING || this.interference == null) {
            return;
        }
        MenuProgress now = this.menus().progress();
        if (now.submitted() > now.finished()) {
            Runnable change = this.interference;
            this.interference = null;
            change.run();
        }
    }

    private boolean doAgree(Trial trial) {
        for (Role role : trial.viewers()) {
            Viewer viewer = this.viewer(role);
            if (viewer.hasLeft) {
                if (this.server.getPlayerList().getPlayer(viewer.player.getUUID()) != null) {
                    return false;
                }
            } else if (!viewer.agrees()) {
                return false;
            }
        }
        return true;
    }

    private void sendFences(Trial trial) {
        this.stage = Stage.FENCED;
        for (Role role : trial.viewers()) {
            Viewer viewer = this.viewer(role);
            if (!viewer.hasLeft) {
                viewer.fenceMark = viewer.view.mark();
                viewer.player.connection.send(
                        new ClientboundBlockUpdatePacket(this.fence, this.level.getBlockState(this.fence)));
            }
        }
    }

    private boolean haveFences(Trial trial) {
        for (Role role : trial.viewers()) {
            Viewer viewer = this.viewer(role);
            if (viewer.hasLeft) {
                continue;
            }
            viewer.view.checkConnected();
            if (viewer.view.find(viewer.fenceMark, BlockChanged.class, change ->
                    change.block().equals(this.fence)) == null) {
                return false;
            }
        }
        return true;
    }

    private boolean finish(Trial trial) {
        check(this.doAgree(trial), "a client no longer shows what the server has");
        for (Role role : trial.viewers()) {
            this.viewer(role).checkStates();
        }
        this.checkTotal();
        boolean wasAboutIt = this.interference == null && trial.outcome().getAsBoolean();

        this.interference = null;
        this.menus().setGate(MenuGate.OPEN);
        this.release();
        this.tries++;
        if (!wasAboutIt) {
            check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was about '" + trial.name() + "'");
            this.prepare();
        }
        return wasAboutIt;
    }

    /** Whether the turn is at the gate. Otherwise its worker was late, and vanilla had the click before. */
    private boolean isHeld() {
        HeldClick held = Objects.requireNonNull(this.hold);
        return held.held.get() != null && held.released.getCount() == 1;
    }

    private void release() {
        if (this.hold != null) {
            this.hold.released.countDown();
        }
    }

    /**
     * Ends the client's side and waits until the server's event loop has noticed, which needs no tick. Connections tick
     * after the levels, so the server removes the player in this very tick, before vanilla would do the held click.
     */
    private void disconnectLeaver() {
        Viewer viewer = this.viewer(Role.LEAVER);
        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), viewer.player.connection);
        Channel channel = ((ConnectionChannelAccessor) connection).vanadium$channel();
        viewer.client.close();
        viewer.hasLeft = true;
        check(channel.closeFuture().awaitUninterruptibly(CLOSE_SECONDS, TimeUnit.SECONDS),
                "the server did not notice the end of the connection");
    }

    /** It takes an item in the tick in which it is placed, when the level comes to its block entities. */
    private void placeHopper() {
        BlockPos below = this.chest.below();
        check(this.level.setBlock(below, Blocks.HOPPER.defaultBlockState(), PLACE_ALONE), "no hopper was placed");
        Container hopper = this.containerAt(below);
        for (int i = 0; i < HOPPER_SLOTS; i++) {
            hopper.setItem(i, new ItemStack(ITEM, i == HOPPER_SLOTS - 1 ? STACK - 1 : STACK));
        }
    }

    private void removeHopper() {
        BlockPos below = this.chest.below();
        if (this.level.getBlockEntity(below) instanceof Container hopper) {
            hopper.clearContent();
            this.level.setBlock(below, this.floor, PLACE_ALONE);
        }
    }

    /** How many items the hopper has taken. 0 if there is none. */
    private int inHopper() {
        return this.level.getBlockEntity(this.chest.below()) instanceof Container hopper
                ? hopper.countItem(ITEM) - HOPPER_ITEMS : 0;
    }

    private Viewer viewer(Role role) {
        return switch (role) {
            case MINER -> this.miner;
            case RIVAL -> this.rival;
            case LEAVER -> Objects.requireNonNull(this.leaver, "the third player has not joined");
        };
    }

    private List<Viewer> everyone() {
        return this.leaver == null ? List.of(this.miner, this.rival)
                : List.of(this.miner, this.rival, this.leaver);
    }

    private Container containerAt(BlockPos pos) {
        if (this.level.getBlockEntity(pos) instanceof Container container) {
            return container;
        }
        throw new AssertionError("no container at " + pos);
    }

    private static int countOf(ItemStack stack) {
        return stack.is(ITEM) ? stack.getCount() : 0;
    }

    private int itemsAt(int slot) {
        return countOf(this.containerAt(this.chest).getItem(slot));
    }

    /** The first slot is empty, and the viewer has so many items on the cursor. */
    private void checkTaken(Viewer viewer, int expected) {
        int left = this.itemsAt(0);
        check(left == 0 && viewer.carried() == expected, () -> viewer.player + " carries " + viewer.carried()
                + " items instead of " + expected + ", and the chest has " + left);
    }

    /** Whatever happened, the items are all there, and once. */
    private void checkTotal() {
        int inChest = this.level.getBlockEntity(this.chest) instanceof Container container
                ? container.countItem(ITEM) : 0;
        int dropped = 0;
        for (ItemEntity drop : this.drops()) {
            dropped += countOf(drop.getItem());
        }
        int withPlayers = 0;
        for (Viewer viewer : this.everyone()) {
            withPlayers += viewer.count();
        }

        String counted = inChest + " items in the chest, " + this.inHopper() + " in the hopper, " + dropped
                + " on the ground and " + withPlayers + " with the players";
        check(inChest + this.inHopper() + dropped + withPlayers == ITEMS, () -> counted + " instead of " + ITEMS);
    }

    private List<ItemEntity> drops() {
        return this.level.getEntitiesOfClass(ItemEntity.class, new AABB(this.chest).inflate(DROP_DISTANCE));
    }

    private void discardDrops() {
        this.drops().forEach(Entity::discard);
    }

    private MenuTurns menus() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level").menus();
    }
}
