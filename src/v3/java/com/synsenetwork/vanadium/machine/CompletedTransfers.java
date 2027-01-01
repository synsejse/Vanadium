package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.publication.Kind;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * The transfers of one hopper that the server thread may not have installed yet, oldest first and never empty.
 * Each is published here together with the containers' images that it made. Nobody changes it: a change is a copy.
 */
record CompletedTransfers(List<CompletedTransfer> transfers) {
    static final Kind<CompletedTransfers> KIND = Kind.inMemory(302, "completed transfers");

    /**
     * How many a hopper can have before it has to wait for the server thread. At 20 slots a second it goes on for more
     * than six seconds alone. Each holds up to three inventories, and a refusal drops all that follow. Chosen, not
     * measured.
     */
    static final int MAX = 16;

    /** @param before null if there are none yet */
    static CompletedTransfers append(@Nullable CompletedTransfers before, CompletedTransfer transfer) {
        if (before == null) {
            return new CompletedTransfers(List.of(transfer));
        }
        if (before.isFull()) {
            throw new IllegalStateException("a hopper has at most " + MAX + " completed transfers");
        }

        List<CompletedTransfer> transfers = new ArrayList<>(before.size() + 1);
        transfers.addAll(before.transfers);
        transfers.add(transfer);
        return new CompletedTransfers(List.copyOf(transfers));
    }

    int size() {
        return this.transfers.size();
    }

    boolean isFull() {
        return this.size() >= MAX;
    }

    CompletedTransfer get(int index) {
        return this.transfers.get(index);
    }

    /** The index after this very transfer, or 0 if it isn't here any more. */
    int indexAfter(@Nullable CompletedTransfer installed) {
        for (int i = 0; i < this.size(); i++) {
            if (this.get(i) == installed) {
                return i + 1;
            }
        }
        return 0;
    }

    /** Without those before the index, which is less than {@link #size}. */
    CompletedTransfers from(int index) {
        return new CompletedTransfers(List.copyOf(this.transfers.subList(index, this.size())));
    }
}
