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
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.ChestMenu;
import net.minecraft.world.inventory.ClickAction;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.jspecify.annotations.Nullable;

/**
 * The vanilla objects of one click. They stay the authority on who has what. Vanilla's own handler carries the click
 * out, with its checks of the menu, the distance and the state number, its corrections for the client, advancements and
 * comparators. Only the work on the slots can come from a turn. Server thread.
 */
public final class LiveClick implements MenuHost {
    /** Whether an item's class leaves clicks on its stacks to the menu. A bundle's doesn't, and a mod's may not. */
    private static final ClassValue<Boolean> LEAVES_CLICKS_TO_MENU = new ClassValue<>() {
        @Override
        protected Boolean computeValue(Class<?> type) {
            try {
                return type.getMethod("overrideStackedOnOther", ItemStack.class, Slot.class, ClickAction.class,
                                Player.class).getDeclaringClass() == Item.class
                        && type.getMethod("overrideOtherStackedOnMe", ItemStack.class, ItemStack.class, Slot.class,
                                ClickAction.class, Player.class, SlotAccess.class).getDeclaringClass() == Item.class;
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("items no longer hear of clicks on them as they did", e);
            }
        }
    };

    private final ServerPlayer player;
    private final ServerGamePacketListenerImpl connection;
    private final ChestMenu menu;
    private final ServerboundContainerClickPacket packet;
    private final MenuClick click;
    private final ItemIdentities identities;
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
        this.identities = identities;
        this.vanilla = vanilla;
    }

    private ItemStack get(int slot) {
        return slot == this.menu.slots.size() ? this.menu.getCarried() : this.menu.getSlot(slot).getItem();
    }

    /** Whether {@link ClickRules} know what this click does to the stacks that are there now. */
    boolean isOrdinary() {
        ItemStack there = this.get(this.click.slot());
        if (this.click.kind() == MenuClick.Kind.QUICK_MOVE) {
            return isOrdinarySize(there);
        }
        ItemStack carried = this.menu.getCarried();
        return isOrdinarySize(there) && isOrdinarySize(carried)
                && LEAVES_CLICKS_TO_MENU.get(there.getItem().getClass())
                && LEAVES_CLICKS_TO_MENU.get(carried.getItem().getClass());
    }

    private static boolean isOrdinarySize(ItemStack stack) {
        return stack.getCount() <= stack.getMaxStackSize();
    }

    @Override
    public boolean isExactly(int slot, @Nullable HeldStack stack) {
        ItemStack live = this.get(slot);
        if (stack == null || live.isEmpty()) {
            return stack == null && live.isEmpty();
        }
        return live.getCount() == stack.count() && live.getItem() == stack.item().item()
                && live.getComponentsPatch().equals(stack.item().components());
    }

    @Override
    public boolean hasRoomFor(int slot, ItemIdentity item) {
        ItemStack live = this.get(slot);
        return live.getItem() == item.item() && live.getCount() < item.maxCount()
                && live.getComponentsPatch().equals(item.components());
    }

    @Override
    public @Nullable HeldStack hold(int slot) {
        return this.identities.hold(this.get(slot));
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

    /**
     * In place of {@code AbstractContainerMenu.clicked}. False if the click would do something else by now, and then it
     * has touched nothing.
     */
    public boolean install() {
        ClickResult result = this.result;
        if (result == null || !this.isOrdinary() || !result.isCurrent(this)) {
            return false;
        }

        // Before the first change, whose consequences could ask.
        this.installed = true;
        for (SlotChange change : result.changes()) {
            if (change.isChange()) {
                this.set(change);
            }
        }
        return true;
    }

    /** Keeps the stack that is there if only its count changes, as vanilla does. */
    private void set(SlotChange change) {
        HeldStack before = change.before();
        HeldStack after = change.after();
        ItemStack live = this.get(change.slot());
        boolean sameItem = before != null && after != null && before.item() == after.item();
        if (sameItem) {
            live.setCount(after.count());
        }

        if (change.slot() == this.menu.slots.size()) {
            if (!sameItem) {
                this.menu.setCarried(after == null ? ItemStack.EMPTY : after.toItemStack());
            }
        } else if (sameItem) {
            this.menu.getSlot(change.slot()).setChanged();
        } else {
            this.menu.getSlot(change.slot()).setByPlayer(after == null ? ItemStack.EMPTY : after.toItemStack());
        }
    }
}
