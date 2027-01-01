package com.synsenetwork.vanadium.demand;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;

import static com.synsenetwork.vanadium.live.Checks.check;

/** The players' tickets of a level that isn't there. A chunk is ready at once unless the test says otherwise. */
final class CountedTickets implements DemandHost {
    /** By packed chunk position. */
    final LongOpenHashSet present = new LongOpenHashSet();

    /** Chunks that stay on their way for as long as they have a ticket. */
    final LongOpenHashSet slow = new LongOpenHashSet();

    /** Every ticket since the last {@link #forget}, in the order of adding, also those removed since. */
    final LongArrayList added = new LongArrayList();
    int removed;

    void forget() {
        this.added.clear();
        this.removed = 0;
    }

    @Override
    public void addTicket(long chunk) {
        check(this.present.add(chunk), "a chunk got a second ticket");
        this.added.add(chunk);
    }

    @Override
    public void removeTicket(long chunk) {
        check(this.present.remove(chunk), "a ticket was removed that isn't there");
        this.removed++;
    }

    @Override
    public boolean isLoading(long chunk) {
        return this.slow.contains(chunk) && this.present.contains(chunk);
    }
}
