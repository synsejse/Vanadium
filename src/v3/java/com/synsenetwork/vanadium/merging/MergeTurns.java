package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.inventory.ItemIdentities;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.item.ItemEntity;

/**
 * Lets the items on the ground of one level find each other in turns of their own. Where vanilla searches the level
 * around an item, this copies the item into published state, a worker looks for others there and reserves those that
 * become one stack, and {@link #pump} has vanilla merge the live ones, if they are all still as they were copied.
 * Otherwise nothing happens to them, and they search again.
 *
 * <p>The live items stay the truth. Players and hoppers take from them as if there were no merges, and a save has
 * nothing of this. Up to {@link MergeTurn#MAX_PARTNERS} items go into one at a time, with the longest pickup delay and
 * the lowest age of them. Stacks only merge as a whole.
 *
 * <p>Only items that tick ask, so {@code /tick freeze} and {@code /tick step} hold for merges as in vanilla. One per
 * level, which closes it. Server thread, except {@link #progress}.
 */
public final class MergeTurns implements AutoCloseable {
    private final ServerLevel level;
    private final PublishedMerges<ItemEntity> published;
    private boolean closed;

    /** @param dimension the server's number for this level in the keys of its slots */
    public MergeTurns(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.published = new PublishedMerges<>(dimension, server.publications(), server.hostPublisher(),
                server.turns(), new LiveItems(level, new ItemIdentities()));
    }

    /** For tests: every search that begins from now on passes this gate. */
    public void setGate(MergeGate gate) {
        this.checkHost();
        this.published.setGate(gate);
    }

    /**
     * In place of vanilla's search around an item. False if vanilla has to do it: for other classes of items, which
     * mods have, and for an item that the level doesn't list, because nobody would say when it goes.
     */
    public boolean ask(ItemEntity entity) {
        this.checkHost();
        if (this.closed || entity.getClass() != ItemEntity.class || !MergeItem.fits(entity.getBoundingBox())
                || this.level.getEntity(entity.getId()) != entity) {
            return false;
        }
        this.published.ask(entity);
        return true;
    }

    /** At the end of each tick of an item. */
    public void track(ItemEntity entity) {
        this.checkHost();
        if (!this.closed) {
            this.published.track(entity);
        }
    }

    /** Merges the live items that the turns have decided on. Once per tick, before the level's entities move. */
    public void pump() {
        this.checkHost();
        // What the last tick before a freeze decided waits, too, or the items that are left would go on merging.
        if (!this.closed && this.level.tickRateManager().runsNormally()) {
            this.published.settle();
        }
    }

    /** When an entity leaves the level's loaded entities. */
    public void remove(Entity entity) {
        this.checkHost();
        if (!this.closed && entity instanceof ItemEntity item) {
            this.published.remove(item);
        }
    }

    /** Any thread. */
    public MergeProgress progress() {
        return this.published.progress();
    }

    /**
     * Before the level is saved for the last time. Merges that haven't reached the live items don't happen. Calling it
     * again does nothing.
     */
    @Override
    public void close() {
        this.checkHost();
        this.closed = true;
        this.published.close();
    }

    private void checkHost() {
        if (!this.level.getServer().isSameThread()) {
            throw new IllegalStateException("only the server thread may touch live items, not "
                    + Thread.currentThread().getName());
        }
    }
}
