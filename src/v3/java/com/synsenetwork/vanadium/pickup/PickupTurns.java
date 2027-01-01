package com.synsenetwork.vanadium.pickup;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.inventory.DroppedStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.PlayerInventory;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Lets the players of one level pick items up in turns of their own. A touch copies the player and the drop into
 * published state, a worker works out which slots get how much, and {@link #pump} does that to the live ones, if they
 * are still as they were copied. Otherwise it is discarded, and the next touch begins again.
 *
 * <p>The server thread still moves players and items, finds the touches and owns what both have. So a pickup shows only
 * once that thread gets to {@link #pump}. A part of a drop that has room counts as picked up, where vanilla moves it
 * without telling statistics or clients.
 *
 * <p>Unlike a mob's, these turns also run during {@code /tick freeze}, which exempts players. One per level, which
 * closes it. Server thread, except {@link #progress}.
 */
public final class PickupTurns implements AutoCloseable {
    private final ServerLevel level;
    private final PublishedPickups published;
    private final ItemIdentities identities = new ItemIdentities();

    /** Those who touched something since they came. By object: a player who respawns is another one. */
    private final Map<ServerPlayer, PlayerPickups> players = new IdentityHashMap<>();

    private boolean closed;

    /**
     * @param dimension the server's number for this level in the keys of its slots. The copies of inventories have it,
     *                  too, so that those of two levels are never the same slot
     */
    public PickupTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.published = new PublishedPickups(dimension, server.publications(), server.hostPublisher(),
                server.turns());
    }

    /**
     * In place of {@link ItemEntity#playerTouch}. False if vanilla has to do it: where there is nothing to pick up, for
     * other classes of players and items, which mods have, and when there is no room for another owner of turns.
     */
    public boolean touch(ItemEntity entity, Player toucher) {
        this.checkHost();
        if (this.closed || entity.getClass() != ItemEntity.class || toucher.getClass() != ServerPlayer.class) {
            return false;
        }
        ServerPlayer player = (ServerPlayer) toucher;
        LivePickup pickup = new LivePickup(this.level, player, player.connection, entity);
        if (!pickup.isPossible() || !hasRoom(player, entity.getItem())) {
            return false;
        }

        PlayerPickups pickups = this.players.get(player);
        if (pickups != null && pickups.mustWaitFor(entity.getUUID())) {
            return true;
        }
        PickerBody body = new PickerBody(LivePickup.reachOf(player), true, player.hasInfiniteMaterials());
        if (pickups == null) {
            pickups = this.published.join(player.getUUID(), body,
                    PlayerInventory.of(player.getInventory(), this.identities));
            if (pickups == null) {
                return false;
            }
            this.players.put(player, pickups);
        } else {
            this.refresh(pickups, body, player.getInventory());
        }

        long gameTime = this.level.getGameTime();
        PublishedDrop drop = this.published.drop(entity.getUUID());
        if (drop == null) {
            DroppedStack stack = new DroppedStack(
                    Objects.requireNonNull(this.identities.hold(entity.getItem())),
                    DroppedStack.pickupAt(0, gameTime), ((ItemEntityAccess) entity).vanadium$target());
            drop = this.published.offer(entity.getUUID(), stack, new DropBody(entity.getBoundingBox()));
        }
        this.published.submit(pickups, drop, gameTime, pickup);
        return true;
    }

    /** Spares a player with a full inventory the copies, for each drop around them in each tick. */
    private static boolean hasRoom(ServerPlayer player, ItemStack stack) {
        Inventory inventory = player.getInventory();
        return !stack.isEmpty() && (player.hasInfiniteMaterials()
                || inventory.getFreeSlot() != Inventory.NOT_FOUND_INDEX
                || inventory.getSlotWithRemainingSpace(stack) != Inventory.NOT_FOUND_INDEX);
    }

    private void refresh(PlayerPickups pickups, PickerBody body, Inventory inventory) {
        this.published.updateBody(pickups, body);
        // While something is open the copy is ahead of the live inventory. If that changed, it is found out later.
        if (pickups.open.isEmpty() && !LivePickup.hasExactly(inventory, this.published.inventory(pickups))) {
            this.published.replaceInventory(pickups, PlayerInventory.of(inventory, this.identities));
        }
    }

    /** Gives the live players what the turns have settled. Once per tick, before the level's entities move. */
    public void pump() {
        this.checkHost();
        if (!this.closed) {
            this.published.settle();
        }
    }

    /** When an entity leaves the level's loaded entities. Only players matter: a drop is looked at when it is taken. */
    public void remove(Entity entity) {
        this.checkHost();
        if (entity instanceof ServerPlayer player) {
            PlayerPickups pickups = this.players.remove(player);
            if (pickups != null) {
                this.published.leave(pickups);
            }
        }
    }

    /** Any thread. */
    public PickupProgress progress() {
        return this.published.progress();
    }

    /**
     * Gives out what is settled, and drops the rest: those items stay on the ground. Before vanilla saves the players
     * and the level, and while the players are still in it. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.checkHost();
        if (this.closed) {
            return;
        }
        this.closed = true;
        try {
            this.published.settle();
        } finally {
            this.players.clear();
            this.published.close();
        }
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch live players and items, not "
                    + Thread.currentThread().getName());
        }
    }
}
