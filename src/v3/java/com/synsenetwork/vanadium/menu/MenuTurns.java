package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.mixin.world.CompoundContainerAccessor;
import com.synsenetwork.vanadium.mixin.world.inventory.AbstractContainerMenuAccessor;
import com.synsenetwork.vanadium.trade.TradeTurns;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.network.protocol.game.ServerboundSelectTradePacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.CompoundContainer;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.TrappedChestBlockEntity;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lets the players of one level click in chests and barrels in turns of their own. A click copies the menu into
 * published state where that isn't current, a worker works out which slots get what on top of all other clicks that are
 * open there, and {@link #settle} has vanilla's handler do that to the live slots once, if those the click is about are
 * still as the turn had them. Otherwise vanilla works the click out itself.
 *
 * <p>Covers left and right clicks and those with shift, in the menus of single and double chests, trapped ones too, and
 * barrels. Everything else is vanilla's, after the player's open clicks: dragging, double clicks, number keys,
 * dropping, bundles and other menus. {@link TradeTurns} has the trades with merchants, and a player's open ones end
 * wherever their open clicks do. Like all players' turns, these also run during {@code /tick freeze}. One per level,
 * which closes it. Server thread, except {@link #progress}.
 */
public final class MenuTurns implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final ServerLevel level;
    private final PublishedMenus published;
    private final ItemIdentities identities = new ItemIdentities();
    private final TradeTurns trades;

    /** Those who clicked in a chest since they came. By object: a player who respawns is another one. */
    private final Map<ServerPlayer, ViewerTurn> viewers = new IdentityHashMap<>();

    private boolean warnedOfFullPool;
    private boolean closed;

    /** @param dimension the server's number for this level in the keys of its slots */
    public MenuTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.published = new PublishedMenus(dimension, server.publications(), server.hostPublisher(), server.turns());
        this.trades = new TradeTurns(server, level, dimension);
    }

    public TradeTurns trades() {
        return this.trades;
    }

    /** For tests: every click from now on passes this gate. */
    public void setGate(MenuGate gate) {
        this.checkHost();
        this.published.setGate(gate);
    }

    /**
     * In place of vanilla's handler. False if that has to handle the click now, after all earlier ones of the player.
     *
     * @param vanilla handles the packet as vanilla does. Called once at most, and only after true
     */
    public boolean click(ServerPlayer player, ServerboundContainerClickPacket packet, Runnable vanilla) {
        this.checkHost();
        if (this.closed) {
            return false;
        }
        if (this.trades.take(player, packet, vanilla) || this.open(player, packet, vanilla)) {
            return true;
        }

        this.settleAll(player);
        return false;
    }

    /** As {@link #click}, for the offer that the player selects in a merchant's menu. */
    public boolean selectOffer(ServerPlayer player, ServerboundSelectTradePacket packet, Runnable vanilla) {
        this.checkHost();
        if (this.closed) {
            return false;
        }
        if (this.trades.select(player, packet, vanilla)) {
            return true;
        }

        this.settleAll(player);
        return false;
    }

    private boolean open(ServerPlayer player, ServerboundContainerClickPacket packet, Runnable vanilla) {
        MenuClick click = clickOf(packet);
        if (click == null || player.getClass() != ServerPlayer.class || player.isSpectator()
                || player.isDeadOrDying()) {
            return false;
        }
        if (player.containerMenu.getClass() != ChestMenu.class
                || player.containerMenu.containerId != packet.containerId()) {
            return false;
        }
        ChestMenu menu = (ChestMenu) player.containerMenu;
        List<Container> containers = containersOf(menu);
        // During a drag vanilla takes a click for the end of it.
        if (containers.isEmpty() || click.slot() < 0 || click.slot() >= menu.slots.size()
                || ((AbstractContainerMenuAccessor) menu).vanadium$dragStatus() != 0 || !menu.stillValid(player)) {
            return false;
        }

        LiveClick live = new LiveClick(player, menu, packet, click, this.identities, vanilla);
        if (!live.isOrdinary()) {
            return false;
        }

        ViewerTurn viewer = this.viewers.get(player);
        if (viewer == null) {
            viewer = this.published.join(player.getUUID());
            if (viewer == null) {
                if (!this.warnedOfFullPool) {
                    this.warnedOfFullPool = true;
                    LOGGER.warn("No turn available for a player's clicks in chests. Minecraft resolves them until one "
                            + "is free");
                }
                return false;
            }
            this.viewers.put(player, viewer);
        }
        return this.published.submit(viewer, menu, containers, click, live);
    }

    /** Null if {@link ClickRules} don't know it. */
    private static @Nullable MenuClick clickOf(ServerboundContainerClickPacket packet) {
        int button = packet.buttonNum();
        if (button != 0 && button != 1) {
            return null;
        }
        if (packet.containerInput() == ContainerInput.QUICK_MOVE) {
            return new MenuClick(packet.slotNum(), MenuClick.Kind.QUICK_MOVE);
        }
        if (packet.containerInput() != ContainerInput.PICKUP) {
            return null;
        }
        return new MenuClick(packet.slotNum(), button == 0 ? MenuClick.Kind.PRIMARY : MenuClick.Kind.SECONDARY);
    }

    /** The containers of the menu's blocks, in the order of its slots. Empty if one is something else. */
    private static List<Container> containersOf(ChestMenu menu) {
        Container container = menu.getContainer();
        List<Container> containers = List.of(container);
        if (container.getClass() == CompoundContainer.class) {
            CompoundContainerAccessor both = (CompoundContainerAccessor) container;
            containers = List.of(both.vanadium$first(), both.vanadium$second());
        }

        for (Container part : containers) {
            if (!isOrdinary(part)) {
                return List.of();
            }
        }
        boolean showsAll = menu.slots.size() == MenuPart.firstSlot(containers.size()) + MenuPart.INVENTORY_SLOTS;
        return showsAll ? containers : List.of();
    }

    /** Whether it is a chest or a barrel without loot that is still to come. */
    private static boolean isOrdinary(Container container) {
        Class<?> type = container.getClass();
        return (type == ChestBlockEntity.class || type == TrappedChestBlockEntity.class
                || type == BarrelBlockEntity.class)
                && ((RandomizableContainerBlockEntity) container).getLootTable() == null;
    }

    /** Gives the live menus what the turns have decided. Once per tick, before the level's entities move. */
    public void settle() {
        this.checkHost();
        if (!this.closed) {
            this.published.settle();
            this.trades.settle();
        }
    }

    /**
     * Ends the player's open clicks and trades now, decided or not. Before anything else of theirs that depends on
     * them, such as using an item or a save.
     */
    public void settleAll(ServerPlayer player) {
        this.checkHost();
        ViewerTurn viewer = this.viewers.get(player);
        if (viewer != null) {
            this.published.settleAll(viewer);
        }
        this.trades.settleAll(player);
    }

    /**
     * Ends the player's open clicks and trades before their menu closes. Vanilla then drops what is on the live cursor.
     */
    public void closeMenu(ServerPlayer player) {
        this.checkHost();
        ViewerTurn viewer = this.viewers.get(player);
        if (viewer != null) {
            this.published.closeMenu(viewer);
        }
        this.trades.closeMenu(player);
    }

    /** When an entity leaves the level's loaded entities. Only players matter: each click looks at its container. */
    public void remove(Entity entity) {
        this.checkHost();
        if (entity instanceof ServerPlayer player) {
            ViewerTurn viewer = this.viewers.remove(player);
            if (viewer != null) {
                this.published.leave(viewer);
            }
            this.trades.remove(player);
        }
    }

    /** Any thread. The trades have a {@linkplain TradeTurns#progress progress of their own}. */
    public MenuProgress progress() {
        return this.published.progress();
    }

    /**
     * Carries out all open clicks and trades. Before vanilla saves the players and the level, and while the players are
     * still in it. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.checkHost();
        this.closed = true;
        try (this.trades) {
            this.published.close();
        }
        this.viewers.clear();
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch live menus, not "
                    + Thread.currentThread().getName());
        }
    }
}
