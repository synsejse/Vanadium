package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.mixin.world.inventory.AbstractContainerMenuAccessor;
import com.synsenetwork.vanadium.mixin.world.inventory.MerchantContainerAccessor;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.entity.npc.wanderingtrader.WanderingTrader;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MerchantContainer;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.item.trading.Merchant;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Lets the players of one level trade with villagers and wandering traders in turns of their own. A request copies the
 * menu and the offers into published state where that isn't current, and a worker works out the payment, the result and
 * the stock that is left on top of the player's earlier requests. {@link #settle} then has vanilla's handler do that to
 * the live menu and merchant once, if they are still as the turn had them. Otherwise vanilla works it out itself.
 *
 * <p>Covers the selection of an offer and the result taken with a click or a click with shift. Everything else in the
 * menu is vanilla's, after the player's open requests: clicks on other slots, number keys, dropping, and merchants with
 * an offer that asks for certain components. {@link com.synsenetwork.vanadium.menu.MenuTurns} has one per level, asks
 * it first and closes it. Server thread, except {@link #progress}.
 */
public final class TradeTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final ServerLevel level;
    private final PublishedTrades published;
    private final ItemIdentities identities = new ItemIdentities();

    /** Those who traded since they came. By object: a player who respawns is another one. */
    private final Map<ServerPlayer, TraderTurn> traders = new IdentityHashMap<>();

    private boolean warnedOfFullPool;

    /** @param dimension the server's number for this level in the keys of its slots */
    public TradeTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.published = new PublishedTrades(dimension, server.publications(), server.hostPublisher(),
                server.turns());
    }

    /** For tests: every request from now on passes this gate. */
    public void setGate(TradeGate gate) {
        this.checkHost();
        this.published.setGate(gate);
    }

    /**
     * In place of vanilla's handler. False if that has to handle the packet, after all earlier ones of the player.
     *
     * @param vanilla handles the packet as vanilla does. Called once at most, and only after true
     */
    public boolean select(ServerPlayer player, ServerboundSelectTradePacket packet, Runnable vanilla) {
        this.checkHost();
        MerchantMenu menu = this.menuOf(player);
        int offer = packet.getItem();
        if (menu == null || offer < 0 || offer >= menu.getOffers().size()) {
            return false;
        }
        return this.open(player, menu, TradeRequest.select(offer), false, vanilla);
    }

    /** As {@link #select}, for a click on the result. */
    public boolean take(ServerPlayer player, ServerboundContainerClickPacket packet, Runnable vanilla) {
        this.checkHost();
        MerchantMenu menu = this.menuOf(player);
        int button = packet.buttonNum();
        // During a drag vanilla takes a click for the end of it.
        if (menu == null || menu.containerId != packet.containerId() || packet.slotNum() != TradeTable.RESULT
                || button != 0 && button != 1
                || ((AbstractContainerMenuAccessor) menu).vanadium$dragStatus() != 0) {
            return false;
        }

        if (packet.containerInput() == ContainerInput.PICKUP) {
            return this.open(player, menu, TradeRequest.TAKE, button == 1, vanilla);
        }
        return packet.containerInput() == ContainerInput.QUICK_MOVE
                && this.open(player, menu, TradeRequest.TAKE_ALL, button == 1, vanilla);
    }

    /** Null if the player doesn't trade with an ordinary merchant in reach. */
    private @Nullable MerchantMenu menuOf(ServerPlayer player) {
        if (player.containerMenu.getClass() != MerchantMenu.class || player.getClass() != ServerPlayer.class
                || player.isSpectator() || player.isDeadOrDying()) {
            return null;
        }
        MerchantMenu menu = (MerchantMenu) player.containerMenu;
        if (menu.slots.size() != TradeTable.CURSOR
                || !(menu.getSlot(TradeTable.RESULT).container instanceof MerchantContainer counter)) {
            return null;
        }
        Merchant merchant = ((MerchantContainerAccessor) counter).vanadium$merchant();
        boolean isOrdinary = merchant.getClass() == Villager.class || merchant.getClass() == WanderingTrader.class;
        return isOrdinary && menu.stillValid(player) ? menu : null;
    }

    private boolean open(ServerPlayer player, MerchantMenu menu, TradeRequest request, boolean rightButton,
                         Runnable vanilla) {
        LiveTrade live = new LiveTrade(player, menu, request, rightButton, this.identities, vanilla);
        if (!live.isOrdinary()) {
            return false;
        }

        TraderTurn trader = this.traders.get(player);
        if (trader == null) {
            trader = this.published.join(player.getUUID());
            if (trader == null) {
                if (!this.warnedOfFullPool) {
                    this.warnedOfFullPool = true;
                    LOGGER.warn("No turn available for a player's trades. Minecraft resolves them until one is free");
                }
                return false;
            }
            this.traders.put(player, trader);
        }
        return this.published.submit(trader, menu, request, live);
    }

    /** Gives the live menus and merchants what the turns have decided. Once per tick, before the entities move. */
    public void settle() {
        this.checkHost();
        this.published.settle();
    }

    /** Ends the player's open requests now, decided or not. Before anything of theirs that depends on them. */
    public void settleAll(ServerPlayer player) {
        this.checkHost();
        TraderTurn trader = this.traders.get(player);
        if (trader != null) {
            this.published.settleAll(trader);
        }
    }

    /** Ends the player's open requests before their menu closes. Vanilla then gives back what was paid. */
    public void closeMenu(ServerPlayer player) {
        this.checkHost();
        TraderTurn trader = this.traders.get(player);
        if (trader != null) {
            this.published.closeMenu(trader);
        }
    }

    /** When a player leaves the level. A merchant needs no notice: each request looks at it when it ends. */
    public void remove(ServerPlayer player) {
        this.checkHost();
        TraderTurn trader = this.traders.remove(player);
        if (trader != null) {
            this.published.leave(trader);
        }
    }

    /** Any thread. */
    public TradeProgress progress() {
        return this.published.progress();
    }

    /** Carries out all open requests, while the players are still in the level. Calling it again does nothing. */
    @Override
    public void close() {
        this.checkHost();
        this.published.close();
        this.traders.clear();
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch live merchants, not "
                    + Thread.currentThread().getName());
        }
    }
}
