package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.inventory.ItemIdentity;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * The vanilla objects of one click. They stay the authority on who has what. Vanilla's own handler carries the click
 * out, with its checks of the menu, the distance and the state number, its corrections for the client, advancements and
 * comparators. Only the work on the slots can come from a turn. Server thread.
 */
public final class LiveClick implements MenuHost, LandingClick {
    private final ServerPlayer player;
    private final ServerGamePacketListenerImpl connection;
    private final ChestMenu menu;
    private final ServerboundContainerClickPacket packet;
    private final MenuClick click;
    private final LiveSlots slots;
    private final Runnable vanilla;

    /** While it lands. */
    private @Nullable ClickResult result;
    private boolean installed;

    /** @param vanilla handles the packet as vanilla does */
    LiveClick(ServerPlayer player, ChestMenu menu, ServerboundContainerClickPacket packet, MenuClick click,
              ItemIdentities identities, Runnable vanilla) {
        this.player = player;
        this.connection = player.connection;
        this.menu = menu;
        this.packet = packet;
        this.click = click;
        this.slots = new LiveSlots(menu, identities);
        this.vanilla = vanilla;
    }

    /** Whether {@link ClickRules} know what this click does to the stacks that are there now. */
    boolean isOrdinary() {
        ItemStack there = this.slots.get(this.click.slot());
        if (this.click.kind() == MenuClick.Kind.QUICK_MOVE) {
            return isOrdinarySize(there);
        }
        ItemStack carried = this.menu.getCarried();
        return isOrdinarySize(there) && isOrdinarySize(carried)
                && this.slots.leavesClicksToMenu(this.click.slot())
                && this.slots.leavesClicksToMenu(this.menu.slots.size());
    }

    private static boolean isOrdinarySize(ItemStack stack) {
        return stack.getCount() <= stack.getMaxStackSize();
    }

    @Override
    public boolean isExactly(int slot, @Nullable HeldStack stack) {
        return this.slots.isExactly(slot, stack);
    }

    @Override
    public boolean hasRoomFor(int slot, ItemIdentity item) {
        ItemStack live = this.slots.get(slot);
        return live.getItem() == item.item() && live.getCount() < item.maxCount()
                && live.getComponentsPatch().equals(item.components());
    }

    @Override
    public @Nullable HeldStack hold(int slot) {
        return this.slots.hold(slot);
    }

    @Override
    public boolean land(@Nullable ClickResult result) {
        if (this.player.containerMenu == this.menu && !this.menu.stillValid(this.player)) {
            this.noteGuess();
        }

        MenuPacketsAccess handler = (MenuPacketsAccess) this.connection;
        this.result = result;
        handler.vanadium$setLandingClick(result == null ? null : this);
        try {
            this.vanilla.run();
        } finally {
            handler.vanadium$setLandingClick(null);
        }
        return this.installed;
    }

    /**
     * Vanilla ignores a click in a menu that is out of reach by now, and the client keeps what it has guessed. Noted
     * here, the next comparison of the slots corrects it. The player's inventory takes the note over when this closes.
     */
    private void noteGuess() {
        for (Int2ObjectMap.Entry<HashedStack> slot : Int2ObjectMaps.fastIterable(this.packet.changedSlots())) {
            this.menu.setRemoteSlotUnsafe(slot.getIntKey(), slot.getValue());
        }
        this.menu.setRemoteCarried(this.packet.carriedItem());
    }

    /** In place of {@code AbstractContainerMenu.clicked}. False if the click would do something else by now. */
    @Override
    public boolean install() {
        ClickResult result = this.result;
        if (result == null || !this.isOrdinary() || !result.isCurrent(this)) {
            return false;
        }

        // Before the first change, whose consequences could ask.
        this.installed = true;
        for (SlotChange change : result.changes()) {
            if (change.isChange()) {
                this.slots.set(change);
            }
        }
        return true;
    }
}
