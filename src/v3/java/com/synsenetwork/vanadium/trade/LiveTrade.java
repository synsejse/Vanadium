package com.synsenetwork.vanadium.trade;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.menu.LandingClick;
import com.synsenetwork.vanadium.menu.LiveSlots;
import com.synsenetwork.vanadium.menu.MenuPacketsAccess;
import com.synsenetwork.vanadium.menu.SlotChange;
import com.synsenetwork.vanadium.mixin.world.inventory.MerchantContainerAccessor;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.inventory.MerchantContainer;
import net.minecraft.world.inventory.MerchantMenu;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.trading.ItemCost;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.item.trading.MerchantOffers;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * The vanilla objects of one request. They stay the authority on who has what. Vanilla's own handler carries the
 * request out, with its checks of the menu, the merchant's life and the distance and its corrections for the client. A
 * turn says how often is traded and what goes where. Vanilla's result slot then takes each payment, and with it come
 * the uses, the experience, the merchant's next level and memory of the player, the statistics and the advancements.
 * Server thread.
 */
final class LiveTrade implements TradeHost, LandingClick {
    private final ServerPlayer player;
    private final ServerGamePacketListenerImpl connection;
    private final MerchantMenu menu;
    private final MerchantContainer counter;
    private final TradeRequest request;
    private final boolean rightButton;
    private final ItemIdentities identities;
    private final LiveSlots slots;
    private final Runnable vanilla;

    /** While it lands. */
    private @Nullable TradeResult result;
    private boolean installed;

    /**
     * @param rightButton whether the result is taken with that one, which only the statistics show
     * @param vanilla     handles the packet as vanilla does
     */
    LiveTrade(ServerPlayer player, MerchantMenu menu, TradeRequest request, boolean rightButton,
              ItemIdentities identities, Runnable vanilla) {
        this.player = player;
        this.connection = player.connection;
        this.menu = menu;
        this.counter = (MerchantContainer) menu.getSlot(TradeTable.RESULT).container;
        this.request = request;
        this.rightButton = rightButton;
        this.identities = identities;
        this.slots = new LiveSlots(menu, identities);
        this.vanilla = vanilla;
    }

    /** Whether {@link TradeRules} know all offers: those that ask for items with certain components are vanilla's. */
    boolean isOrdinary() {
        MerchantOffers offers = this.menu.getOffers();
        for (MerchantOffer offer : offers) {
            if (!isOrdinary(offer)) {
                return false;
            }
        }
        return !offers.isEmpty();
    }

    private static boolean isOrdinary(MerchantOffer offer) {
        ItemStack result = offer.getResult();
        ItemCost second = offer.getItemCostB().orElse(null);
        return offer.getItemCostA().components().isEmpty() && (second == null || second.components().isEmpty())
                && !result.isEmpty() && result.getCount() <= result.getMaxStackSize();
    }

    private TradeOffer termsOf(MerchantOffer offer) {
        ItemCost second = offer.getItemCostB().orElse(null);
        Item secondItem = second == null ? null : second.item().value();
        return new TradeOffer(offer.getItemCostA().item().value(), offer.getCostA().getCount(), secondItem,
                second == null ? 0 : second.count(), Objects.requireNonNull(this.identities.hold(offer.getResult())),
                offer.getUses(), offer.getMaxUses());
    }

    private int selectedOffer() {
        return ((MerchantContainerAccessor) this.counter).vanadium$selectedOffer();
    }

    @Override
    public TradeTable table(@Nullable TradeTable published) {
        HeldSlots current = published == null ? HeldSlots.empty(TradeTable.SIZE) : published.slots();
        for (int slot = 0; slot < TradeTable.SIZE; slot++) {
            if (slot != TradeTable.RESULT && !this.slots.isExactly(slot, current.get(slot))) {
                current = current.with(slot, this.slots.hold(slot));
            }
        }
        int selected = this.selectedOffer();
        return published != null && current == published.slots() && selected == published.selected()
                ? published : new TradeTable(current, selected);
    }

    @Override
    public MerchantStock stock() {
        List<TradeOffer> offers = new ArrayList<>();
        for (MerchantOffer offer : this.menu.getOffers()) {
            offers.add(this.termsOf(offer));
        }
        return new MerchantStock(offers);
    }

    @Override
    public boolean land(@Nullable TradeResult result) {
        if (this.player.containerMenu == this.menu && !this.menu.stillValid(this.player)) {
            // Vanilla ignores the request now, and the client keeps what it has guessed. It may have closed the menu
            // already, and then only listens to what its own inventory has.
            this.menu.sendAllDataToRemote();
            this.player.inventoryMenu.sendAllDataToRemote();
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
     * In place of {@code MerchantMenu.tryMoveItems} or {@code AbstractContainerMenu.clicked}. False if already the
     * first step would do something else by now.
     */
    @Override
    public boolean install() {
        if (this.result == null) {
            return false;
        }

        List<TradeStep> steps = this.result.steps();
        int done = 0;
        // Each time anew: a trade can have consequences, such as the merchant's next level or a reward.
        while (done < steps.size() && this.isCurrent(steps.get(done))) {
            this.install(steps.get(done));
            done++;
        }
        if (done == 0) {
            return false;
        }

        this.installed = done == steps.size();
        if (this.request.kind() == TradeRequest.Kind.TAKE_ALL) {
            this.takeRest(steps.get(done - 1).terms().result().toItemStack());
        }
        return true;
    }

    /** Whether vanilla would do just this step now. */
    private boolean isCurrent(TradeStep step) {
        if (this.player.containerMenu != this.menu || !this.menu.stillValid(this.player)) {
            return false;
        }
        MerchantOffers offers = this.menu.getOffers();
        if (step.offer() >= offers.size()) {
            return false;
        }
        MerchantOffer offer = offers.get(step.offer());
        if (!isOrdinary(offer) || !this.termsOf(offer).equals(step.terms())) {
            return false;
        }

        boolean selects = this.request.kind() == TradeRequest.Kind.SELECT;
        // Vanilla has noted the selected offer before it asks for this step.
        if (!selects && (this.selectedOffer() != step.before().selected() || this.counter.getActiveOffer() != offer
                || !this.slots.isExactly(TradeTable.RESULT, step.terms().result()))) {
            return false;
        }

        // Only a trade onto the cursor leaves the inventory alone.
        boolean takesOne = this.request.kind() == TradeRequest.Kind.TAKE;
        if (takesOne && !(this.slots.leavesClicksToMenu(TradeTable.RESULT)
                && this.slots.leavesClicksToMenu(TradeTable.CURSOR))) {
            return false;
        }
        for (int slot = 0; slot < TradeTable.SIZE; slot++) {
            boolean matters = slot != TradeTable.RESULT
                    && !(takesOne && slot >= TradeTable.INVENTORY_START && slot < TradeTable.CURSOR);
            if (matters && !this.slots.isExactly(slot, step.before().get(slot))) {
                return false;
            }
        }
        return true;
    }

    private void install(TradeStep step) {
        switch (this.request.kind()) {
            case SELECT -> this.set(step.changes());
            case TAKE -> this.takeOne();
            case TAKE_ALL -> this.takeIntoInventory(step);
        }
    }

    private void set(List<SlotChange> changes) {
        for (SlotChange change : changes) {
            this.slots.set(change);
        }
    }

    /** The cursor gets the very stack from the slot, which its item may still change as it does when crafted. */
    private void takeOne() {
        Slot resultSlot = this.menu.getSlot(TradeTable.RESULT);
        ItemStack carried = this.menu.getCarried();
        int count = resultSlot.getItem().getCount();
        int asked = this.rightButton && carried.isEmpty() ? (count + 1) / 2 : count;
        int room = carried.isEmpty() ? Integer.MAX_VALUE : carried.getMaxStackSize() - carried.getCount();
        ItemStack taken = resultSlot.tryRemove(asked, room, this.player).orElseThrow(
                () -> new IllegalStateException("a paid result could not be taken"));

        if (carried.isEmpty()) {
            this.menu.setCarried(taken);
        } else {
            carried.grow(taken.getCount());
        }
        resultSlot.onTake(this.player, taken);
        resultSlot.setChanged();
    }

    /** In the order of {@code MerchantMenu.quickMoveStack}, whose sound nobody hears on a server. */
    private void takeIntoInventory(TradeStep step) {
        Slot resultSlot = this.menu.getSlot(TradeTable.RESULT);
        HeldStack sold = step.terms().result();
        this.set(step.changes());
        resultSlot.onQuickCraft(ItemStack.EMPTY, sold.toItemStack());
        resultSlot.setByPlayer(ItemStack.EMPTY);
        resultSlot.onTake(this.player, ItemStack.EMPTY);
    }

    /**
     * Goes on as vanilla does for as long as the slot has the same item. There is something left if the steps ended
     * early. A result without room for all of it ends this before it is paid, see {@link ResultRoom}.
     */
    private void takeRest(ItemStack sold) {
        Slot resultSlot = this.menu.getSlot(TradeTable.RESULT);
        ItemStack taken = sold;
        while (!taken.isEmpty() && ItemStack.isSameItem(resultSlot.getItem(), taken)) {
            taken = this.menu.quickMoveStack(this.player, TradeTable.RESULT);
        }
    }
}
