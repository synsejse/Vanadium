package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.trade.TradeGate;
import com.synsenetwork.vanadium.trade.TradeProgress;
import com.synsenetwork.vanadium.trade.TradeTurns;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.component.DataComponents;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.villager.VillagerProfession;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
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

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two players on real connections use a villager each, select an offer and take its result. Once and with shift,
 * emeralds, bread, stock, experience, statistics and the villager's memory of the player have to agree. A result that
 * only fits into the inventory in part is not paid, in a turn or in Minecraft's own handling. Then a finished
 * trade is held on its worker while the stock, the price, the player's room, the payment, the distance or the
 * villager's life changes, and nobody may pay for what that rules out. At last one player's turn is stuck while the
 * other trades.
 *
 * <p>A request arrives before the level's tick, and lands during it. So at the start of the level's tick
 * {@link #startLevelTick} waits for the worker there, and changes what it has decided on. No check depends on how fast
 * the worker is.
 */
final class TradeChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. Too far apart for one player to reach the other's villager. */
    private static final Vec3 BUYER = new Vec3(44.5, 0, 50.5);
    private static final Vec3 RIVAL = new Vec3(52.5, 0, 50.5);
    private static final Vec3 BESIDE_PLAYER = new Vec3(0, 0, 2);
    private static final Vec3 OUT_OF_REACH = new Vec3(0, 0, 20);

    /** Around a player with the villager, for what was dropped and the experience. Less than half way to the other. */
    private static final double NEAR = 3.5;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    /** Vanilla takes offer 0 for any offer, so the checks use the next one. The first asks for something else. */
    private static final int OFFER = 1;
    private static final Item DECOY = Items.WHEAT;
    private static final int EMERALDS = 20;
    private static final int PRICE = 3;
    private static final int LOAVES = 2;
    private static final int MAX_USES = 4;

    /** All trades together stay below the villager's next level. */
    private static final int VILLAGER_XP = 1;

    private static final int PAYMENT_SLOT = 0;
    private static final int RESULT_SLOT = 2;
    private static final int LEFT_BUTTON = 0;
    private static final int STACK = 64;

    /** In the inventory, and the same slot in the merchant's menu. */
    private static final int BREAD_INDEX = 9;
    private static final int BREAD_SLOT = RESULT_SLOT + 1;

    private static final long MAX_HOLD_SECONDS = 60;
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_trade_checks", "release");

    /** Holds the first request that a turn works out for one player, and lets all others pass. */
    private static final class HeldTrade implements TradeGate {
        private final UUID trader;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldTrade(UUID trader) {
            this.trader = trader;
        }

        @Override
        public void decided(UUID trader) {
            if (!trader.equals(this.trader) || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held trade was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held trade was interrupted", e);
            }
        }
    }

    /** One player with both ends of their connection, their villager, and what to give back at the end. */
    private static final class Trader {
        private final TestClient client;
        private final ClientView view;
        private final ServerPlayer player;
        private final Vec3 spot;
        private final Vec3 home;

        /** Copies of all slots. */
        private final List<ItemStack> items = new ArrayList<>();
        private final int selected;

        /** Another one for each part. */
        private @Nullable Villager villager;

        private int tradesBefore;
        private int craftedBefore;
        private int experienceBefore;

        /** What the player had without a trade. */
        private int loavesBefore;

        private Trader(MinecraftServer server, TestClient client, Vec3 spot) {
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

        private Villager villager() {
            return Objects.requireNonNull(this.villager, "there is no villager yet");
        }

        private MerchantOffer offer() {
            return this.villager().getOffers().get(OFFER);
        }

        private MerchantMenu menu() {
            check(this.player.containerMenu instanceof MerchantMenu, () -> this.player + " has no merchant's menu");
            return (MerchantMenu) this.player.containerMenu;
        }

        private boolean hasClosedMenu() {
            return this.player.containerMenu == this.player.inventoryMenu;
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

        /** Fills the inventory but for so many loaves, which fit onto a stack of them. */
        private void leaveRoomFor(int loaves) {
            List<ItemStack> slots = this.player.getInventory().getNonEquipmentItems();
            for (int i = 0; i < slots.size(); i++) {
                slots.set(i, i == BREAD_INDEX ? new ItemStack(Items.BREAD, STACK - loaves)
                        : new ItemStack(Items.DIRT, STACK));
            }
            this.loavesBefore = STACK - loaves;
        }

        /** With the payment and the cursor. */
        private int count(Item item) {
            int count = this.player.getInventory().countItem(item);
            if (!this.hasClosedMenu()) {
                count += countOf(this.menu().getSlot(PAYMENT_SLOT).getItem(), item)
                        + countOf(this.menu().getSlot(PAYMENT_SLOT + 1).getItem(), item);
            }
            return count + countOf(this.player.containerMenu.getCarried(), item);
        }

        private int trades() {
            return this.player.getStats().getValue(Stats.CUSTOM.get(Stats.TRADED_WITH_VILLAGER));
        }

        private int crafted() {
            return this.player.getStats().getValue(Stats.ITEM_CRAFTED.get(Items.BREAD));
        }

        /** Of the player and in what lies around. */
        private int experience() {
            int points = this.player.totalExperience;
            for (ExperienceOrb orb : this.near(ExperienceOrb.class)) {
                points += orb.getValue();
            }
            return points;
        }

        private <T extends Entity> List<T> near(Class<T> type) {
            return this.player.level().getEntitiesOfClass(type, new AABB(this.spot, this.spot).inflate(NEAR));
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

        private void useVillager() {
            this.client.interact(this.villager().getId(), new Vec3(0, 1, 0));
        }

        private void selectOffer() {
            this.client.selectTrade(OFFER);
        }

        /** The client has no guess of what follows, so the server has to tell it. */
        private void take(ContainerInput input) {
            this.take(input, Int2ObjectMaps.emptyMap());
        }

        /** @param guess what the client expects in the slots that change */
        private void take(ContainerInput input, Int2ObjectMap<ItemStack> guess) {
            ClientView.Menu menu = Objects.requireNonNull(this.view.menu(), "the villager's menu is closed");
            this.client.click(menu.state(), RESULT_SLOT, LEFT_BUTTON, input, guess, ItemStack.EMPTY);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;

    /** From {@link #begin} on. */
    private Trader buyer;
    private Trader rival;

    /** How far the level's trades were before the requests of the current step. */
    private TradeProgress before = new TradeProgress(0, 0, 0, 0, 0, 0);

    /** Requests since then that a turn holds and {@link #startLevelTick} doesn't wait for. */
    private int stuck;

    /** What happens to the buyer's next trade between its decision and the host, or null. */
    private @Nullable Runnable interference;
    private HeldTrade hold = new HeldTrade(new UUID(0, 0));

    /** @param independence has the two players */
    TradeChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        checks.then("trades: begin", this::begin);
        this.schedulePurchase(checks);
        this.scheduleShiftClick(checks);
        this.schedulePartialRoom(checks);
        this.scheduleChanges(checks);
        this.scheduleStuckTurn(checks);
        checks.then("trades: give the players back what they had", this::end);
        checks.await("trades: the players are back", LIMIT, () -> this.buyer.isAt(this.buyer.home)
                && this.rival.isAt(this.rival.home) && this.buyer.agrees() && this.rival.agrees());
        checks.then("trades: the clients forget about menus", () -> {
            this.buyer.client.ignoreMenus();
            this.rival.client.ignoreMenus();
        });
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.buyer = this.join(clients.get(0), BUYER);
        this.rival = this.join(clients.get(1), RIVAL);
    }

    private Trader join(TestClient client, Vec3 spot) {
        Trader trader = new Trader(this.server, client, spot.add(0, this.groundY, 0));
        check(trader.player.level() == this.level && trader.player.gameMode.isSurvival(),
                () -> trader.player + " is not in survival mode in the overworld");
        client.watchMenus();
        return trader;
    }

    private void end() {
        this.trades().setGate(TradeGate.OPEN);
        for (Trader trader : List.of(this.buyer, this.rival)) {
            this.clear(trader);
            for (int i = 0; i < trader.items.size(); i++) {
                trader.player.getInventory().setItem(i, trader.items.get(i));
            }
            trader.player.getInventory().setSelectedSlot(trader.selected);
            trader.goTo(trader.home);
        }
    }

    /** Closes the menu and removes the villager and all that the last part has left. */
    private void clear(Trader trader) {
        // Before the menu gives the payment back, which would otherwise be dropped from a full inventory.
        trader.player.getInventory().clearContent();
        if (!trader.hasClosedMenu()) {
            trader.player.closeContainer();
        }
        trader.player.getInventory().clearContent();
        trader.near(ItemEntity.class).forEach(Entity::discard);
        trader.near(ExperienceOrb.class).forEach(Entity::discard);
        if (trader.villager != null) {
            trader.villager.discard();
        }
    }

    /** All packets from the use of the villager to the result, each with what the server makes of it. */
    private void schedulePurchase(TickedChecks checks) {
        this.openOffer(checks, "purchase");
        this.take(checks, "purchase", ContainerInput.PICKUP);
        checks.then("purchase: paid once, in a turn", () -> {
            this.checkInstalled(1);
            this.checkTraded(this.buyer, 1, EMERALDS - PRICE);
            check(countOf(this.buyer.menu().getCarried(), Items.BREAD) == LOAVES, "the bread is not on the cursor");
        });
        checks.await("purchase: the villager remembers the player", LIMIT, () ->
                this.buyer.villager().getPlayerReputation(this.buyer.player) > 0);
        checks.then("purchase: close the menu", () -> this.buyer.client.closeMenu());
        checks.await("purchase: the rest of the payment and the bread are in the inventory", LIMIT, () ->
                this.buyer.hasClosedMenu()
                        && this.buyer.player.getInventory().countItem(Items.EMERALD) == EMERALDS - PRICE
                        && this.buyer.player.getInventory().countItem(Items.BREAD) == LOAVES);
    }

    private void scheduleShiftClick(TickedChecks checks) {
        this.openOffer(checks, "shift click");
        this.take(checks, "shift click", ContainerInput.QUICK_MOVE);
        checks.then("shift click: paid as often as there was stock", () -> {
            this.checkInstalled(1);
            this.checkTraded(this.buyer, MAX_USES, EMERALDS - MAX_USES * PRICE);
            check(this.buyer.player.getInventory().countItem(Items.BREAD) == MAX_USES * LOAVES,
                    "the bread is not in the inventory");
        });
    }

    /** A result is paid if all of it fits, and the click ends before the first that doesn't. */
    private void schedulePartialRoom(TickedChecks checks) {
        this.openOffer(checks, "room for a part");
        this.leaveRoom(checks, "room for a part", LOAVES - 1);
        checks.then("room for a part: the client guesses that it pays for that", () -> {
            this.mark();
            Int2ObjectMap<ItemStack> guess = new Int2ObjectOpenHashMap<>();
            guess.put(PAYMENT_SLOT, new ItemStack(Items.EMERALD, EMERALDS - PRICE));
            guess.put(BREAD_SLOT, new ItemStack(Items.BREAD, STACK));
            this.buyer.take(ContainerInput.QUICK_MOVE, guess);
        });
        checks.await("room for a part: the server corrects the client", LIMIT, () ->
                this.haveFinished(1) && this.buyer.agrees());
        checks.then("room for a part: nothing was paid", () -> this.checkNothingTraded(EMERALDS));

        this.openOffer(checks, "room for one and a part");
        this.leaveRoom(checks, "room for one and a part", 2 * LOAVES - 1);
        this.take(checks, "room for one and a part", ContainerInput.QUICK_MOVE);
        checks.then("room for one and a part: paid once, in a turn", () -> {
            this.checkInstalled(1);
            this.checkTraded(this.buyer, 1, EMERALDS - PRICE);
        });

        // No turn takes a click if an offer asks for components. As without a free turn, it is Minecraft's alone.
        this.openOffer(checks, "Minecraft's click");
        this.leaveRoom(checks, "Minecraft's click", 2 * LOAVES - 1);
        checks.then("Minecraft's click: take the result", () -> {
            this.buyer.villager().getOffers().add(new MerchantOffer(
                    new ItemCost(DECOY).withComponents(cost -> cost.expect(DataComponents.REPAIR_COST, 1)),
                    new ItemStack(Items.EMERALD), MAX_USES, VILLAGER_XP, 0));
            this.mark();
            this.buyer.take(ContainerInput.QUICK_MOVE);
        });
        checks.await("Minecraft's click: the client shows what came of it", LIMIT, () ->
                this.buyer.trades() > this.buyer.tradesBefore && this.buyer.agrees());
        checks.then("Minecraft's click: paid once, without a turn", () -> {
            check(this.trades().progress().submitted() == this.before.submitted(), "a turn got the click");
            this.checkTraded(this.buyer, 1, EMERALDS - PRICE);
        });
    }

    /** Once the payment is on the table. */
    private void leaveRoom(TickedChecks checks, String part, int loaves) {
        checks.then(part + ": fill the inventory", () -> this.buyer.leaveRoomFor(loaves));
        checks.await(part + ": the client has seen that", LIMIT, () -> this.buyer.agrees());
    }

    /** What the turn has decided no longer holds when it gets to the host. */
    private void scheduleChanges(TickedChecks checks) {
        this.scheduleChange(checks, "sold out", ContainerInput.PICKUP, () -> {
            this.buyer.offer().setToOutOfStock();
            this.buyer.menu().updateSellItem();
        }, () -> {
            check(this.buyer.offer().getUses() == MAX_USES, "the villager sold more than there was");
            this.checkNothingTraded(EMERALDS);
        });
        this.scheduleChange(checks, "price raised", ContainerInput.PICKUP, () -> {
            this.buyer.offer().addToSpecialPriceDiff(EMERALDS - PRICE);
            this.buyer.menu().updateSellItem();
        }, () -> this.checkTraded(this.buyer, 1, 0));
        this.scheduleChange(checks, "payment gone", ContainerInput.PICKUP, () ->
                this.buyer.menu().getSlot(PAYMENT_SLOT).remove(EMERALDS - PRICE + 1), () ->
                this.checkNothingTraded(PRICE - 1));
        this.scheduleChange(checks, "inventory full", ContainerInput.QUICK_MOVE, () ->
                this.buyer.leaveRoomFor(0), () -> this.checkNothingTraded(EMERALDS));
        this.scheduleChange(checks, "room for a part left", ContainerInput.QUICK_MOVE, () ->
                this.buyer.leaveRoomFor(LOAVES - 1), () -> this.checkNothingTraded(EMERALDS));
        this.scheduleChange(checks, "room for one and a part left", ContainerInput.QUICK_MOVE, () ->
                this.buyer.leaveRoomFor(2 * LOAVES - 1), () -> this.checkTraded(this.buyer, 1, EMERALDS - PRICE));
        this.scheduleChange(checks, "out of reach", ContainerInput.PICKUP, () -> {
            Vec3 away = this.buyer.spot.add(OUT_OF_REACH);
            this.buyer.villager().snapTo(away.x, away.y, away.z, 0, 0);
        }, () -> this.checkNothingTraded(EMERALDS));
        this.scheduleChange(checks, "villager dead", ContainerInput.PICKUP, () ->
                this.buyer.villager().kill(this.level), () -> this.checkNothingTraded(EMERALDS));
    }

    private void scheduleChange(TickedChecks checks, String part, ContainerInput input, Runnable change,
                                Runnable outcome) {
        this.openOffer(checks, part);
        checks.then(part + ": hold the next trade", () -> {
            this.holdBuyer();
            this.interference = change;
        });
        this.take(checks, part, input);
        checks.then(part + ": only what still holds has happened", () -> {
            check(this.interference == null, "nothing changed between the decision and the host");
            TradeProgress now = this.trades().progress();
            check(now.decided() == this.before.decided() + 1, "the held trade was not decided");
            check(now.handedOver() == this.before.handedOver() + 1 && now.installed() == this.before.installed(),
                    "an obsolete trade was installed");
            outcome.run();
        });
    }

    /** The rival has the same offer of another villager, and gets it while the buyer's turn is stuck. */
    private void scheduleStuckTurn(TickedChecks checks) {
        this.openOffer(checks, "stuck turn");
        checks.then("stuck turn: the buyer takes the result", () -> {
            this.holdBuyer();
            this.mark();
            this.stuck = 1;
            this.buyer.take(ContainerInput.PICKUP);
        });
        checks.await("stuck turn: the buyer's turn is held", LIMIT, () -> this.hold.worker.get() != null);
        checks.then("stuck turn: the rival takes a result", () -> this.rival.take(ContainerInput.PICKUP));
        checks.await("stuck turn: the rival has traded", LIMIT, () -> this.rival.trades() > this.rival.tradesBefore);
        checks.then("stuck turn: a worker did that while the buyer's was stuck", () -> {
            this.checkStuck();
            check(this.trades().progress().installed() == this.before.installed() + 1,
                    "the rival's trade was not installed from a turn");
            this.checkTraded(this.rival, 1, EMERALDS - PRICE);
        });
        checks.await("stuck turn: Minecraft resolves the buyer's trade", LIMIT, () ->
                this.trades().progress().handedOver() == this.before.handedOver() + 1);
        checks.then("stuck turn: let it go on", () -> {
            this.checkStuck();
            this.checkTraded(this.buyer, 1, EMERALDS - PRICE);
            this.hold.released.countDown();
        });
        checks.await("stuck turn: its late result is refused", LIMIT, () ->
                this.trades().progress().retried() > this.before.retried());
        checks.await("stuck turn: both clients show what the server has", LIMIT, () ->
                this.buyer.agrees() && this.rival.agrees());
        checks.then("stuck turn: everybody has paid once", () -> {
            this.checkTraded(this.buyer, 1, EMERALDS - PRICE);
            this.checkTraded(this.rival, 1, EMERALDS - PRICE);
            this.stuck = 0;
        });

        this.take(checks, "after the stuck turn", ContainerInput.PICKUP);
        checks.then("after the stuck turn: the buyer's turns work again", () -> {
            this.checkInstalled(1);
            this.checkTraded(this.buyer, 2, EMERALDS - 2 * PRICE);
        });
    }

    /** Gives both players emeralds and a villager, and has the clients open the menus and select the offer. */
    private void openOffer(TickedChecks checks, String part) {
        List<Trader> traders = new ArrayList<>();
        checks.then(part + ": bring the players", () -> {
            traders.addAll(List.of(this.buyer, this.rival));
            this.trades().setGate(TradeGate.OPEN);
            for (Trader trader : traders) {
                this.clear(trader);
                trader.goTo(trader.spot);
            }
        });
        checks.await(part + ": they are there", LIMIT, () -> {
            for (Trader trader : traders) {
                if (!trader.isAt(trader.spot) || !trader.agrees()
                        || !this.level.isPositionEntityTicking(trader.player.blockPosition())) {
                    return false;
                }
            }
            return true;
        });
        checks.then(part + ": use the villagers", () -> {
            for (Trader trader : traders) {
                trader.villager = this.addVillager(trader.spot.add(BESIDE_PLAYER));
                trader.player.getInventory().setItem(0, new ItemStack(Items.EMERALD, EMERALDS));
                trader.player.getInventory().setSelectedSlot(1);
                trader.tradesBefore = trader.trades();
                trader.craftedBefore = trader.crafted();
                trader.experienceBefore = trader.experience();
                trader.loavesBefore = 0;
                trader.useVillager();
            }
        });
        checks.await(part + ": the menus are open", LIMIT, () -> {
            for (Trader trader : traders) {
                ClientView.Menu seen = trader.view.menu();
                if (trader.hasClosedMenu() || seen == null || seen.type() != MenuType.MERCHANT || !trader.agrees()) {
                    return false;
                }
            }
            return true;
        });
        checks.then(part + ": select the offer", () -> {
            this.mark();
            traders.forEach(Trader::selectOffer);
        });
        checks.await(part + ": the payments are on the table", LIMIT, () ->
                this.haveFinished(traders.size()) && this.buyer.agrees() && this.rival.agrees());
        checks.then(part + ": turns have put them there", () -> {
            this.checkInstalled(traders.size());
            for (Trader trader : traders) {
                check(countOf(trader.menu().getSlot(PAYMENT_SLOT).getItem(), Items.EMERALD) == EMERALDS
                        && countOf(trader.menu().getSlot(RESULT_SLOT).getItem(), Items.BREAD) == LOAVES,
                        () -> trader.player + " doesn't see the offer for the payment");
                check(trader.trades() == trader.tradesBefore && trader.offer().getUses() == 0,
                        "the selection alone was a trade");
            }
        });
    }

    private void take(TickedChecks checks, String part, ContainerInput input) {
        checks.then(part + ": take the result", () -> {
            this.mark();
            this.buyer.take(input);
        });
        checks.await(part + ": the client shows what came of it", LIMIT, () ->
                this.haveFinished(1) && this.buyer.agrees());
    }

    /** Without a way to walk off, and without a profession that it could change. */
    private Villager addVillager(Vec3 place) {
        Villager villager = Objects.requireNonNull(EntityTypes.VILLAGER.create(this.level, EntitySpawnReason.COMMAND));
        villager.snapTo(place.x, place.y, place.z, 0, 0);
        villager.setVillagerData(villager.getVillagerData()
                .withProfession(this.level.registryAccess(), VillagerProfession.NITWIT));
        Objects.requireNonNull(villager.getAttribute(Attributes.MOVEMENT_SPEED)).setBaseValue(0);

        MerchantOffers offers = new MerchantOffers();
        offers.add(new MerchantOffer(new ItemCost(DECOY), new ItemStack(Items.EMERALD), MAX_USES, VILLAGER_XP, 0));
        offers.add(new MerchantOffer(new ItemCost(Items.EMERALD, PRICE), new ItemStack(Items.BREAD, LOAVES),
                MAX_USES, VILLAGER_XP, 0));
        villager.setOffers(offers);
        check(this.level.addFreshEntity(villager), "a villager was not added");
        return villager;
    }

    private void holdBuyer() {
        this.hold = new HeldTrade(this.buyer.player.getUUID());
        this.trades().setGate(this.hold);
    }

    private void mark() {
        this.before = this.trades().progress();
        check(this.before.finished() == this.before.submitted(), "there are open trades before the first one");
    }

    private boolean haveFinished(int requests) {
        TradeProgress now = this.trades().progress();
        return now.submitted() == this.before.submitted() + requests && now.finished() == now.submitted();
    }

    /** Behind the packets, and before the level's trades are settled. */
    private void startLevelTick(ServerLevel ticked) {
        if (ticked != this.level || WorldSimulation.of(ticked) == null) {
            return;
        }
        TradeProgress now = this.trades().progress();
        long requests = now.submitted() - this.before.submitted();
        if (now.finished() == now.submitted() || requests <= this.stuck) {
            return;
        }

        if (this.interference != null) {
            Threads.await(() -> this.hold.worker.get() != null, "the trade was not held");
            Runnable change = this.interference;
            this.interference = null;
            change.run();
            this.hold.released.countDown();
        }
        Threads.await(() -> this.trades().progress().decided() - this.before.decided() >= requests - this.stuck,
                "a trade was not decided");
    }

    private void checkInstalled(int requests) {
        check(this.trades().progress().installed() == this.before.installed() + requests,
                () -> "not all requests were installed from turns: " + this.before + " became "
                        + this.trades().progress());
    }

    private void checkStuck() {
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(this.hold.released.getCount() == 1 && vanadium.turns().runningTurns().stream()
                .anyMatch(turn -> turn.thread() == this.hold.worker.get()), "the buyer's turn is not held");
    }

    /** @param emeralds what is left of them */
    private void checkTraded(Trader trader, int trades, int emeralds) {
        check(trader.count(Items.EMERALD) == emeralds
                        && trader.count(Items.BREAD) == trader.loavesBefore + trades * LOAVES,
                () -> trader.player + " has " + trader.count(Items.EMERALD) + " emeralds and "
                        + trader.count(Items.BREAD) + " loaves after " + trades + " trades");
        check(trader.near(ItemEntity.class).isEmpty(), "something was dropped");
        check(trader.offer().getUses() == trades && trader.villager().getVillagerXp() == trades * VILLAGER_XP,
                () -> "the villager counts " + trader.offer().getUses() + " uses and "
                        + trader.villager().getVillagerXp() + " experience after " + trades + " trades");
        check(trader.trades() == trader.tradesBefore + trades
                && trader.crafted() == trader.craftedBefore + trades * LOAVES, "the statistics are wrong");
        check(trader.experience() > trader.experienceBefore, "the trade gave no experience");
    }

    private void checkNothingTraded(int emeralds) {
        check(this.buyer.count(Items.EMERALD) == emeralds
                        && this.buyer.count(Items.BREAD) == this.buyer.loavesBefore,
                () -> this.buyer.player + " has " + this.buyer.count(Items.EMERALD) + " emeralds and "
                        + this.buyer.count(Items.BREAD) + " loaves without a trade");
        check(this.buyer.near(ItemEntity.class).isEmpty(), "something was dropped");
        check(this.buyer.trades() == this.buyer.tradesBefore && this.buyer.crafted() == this.buyer.craftedBefore
                && this.buyer.villager().getVillagerXp() == 0, "a trade was counted that did not happen");
    }

    private static int countOf(ItemStack stack, Item item) {
        return stack.is(item) ? stack.getCount() : 0;
    }

    private TradeTurns trades() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .menus().trades();
    }
}
