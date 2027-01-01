package com.synsenetwork.vanadium.structure;

import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * Which pieces one attempt at a stronghold can still get. Vanilla has this in static fields, where two strongholds
 * that are assembled at the same time mix up theirs. It belongs to the attempt's start piece, and so goes along when
 * another thread continues the attempt. One thread at a time.
 */
public final class StrongholdChoices {
    /** In vanilla's order, which the random choice depends on. Vanilla takes out what has reached its limit. */
    private final List<PieceWeightAccess> available;

    /** The kind that the next piece has to be if it fits, or null. */
    private @Nullable Class<?> imposed;

    /** Of all available kinds, as of the last {@link #weigh}. */
    private int totalWeight;

    /** @param weights vanilla's entries, which stay as they are */
    public StrongholdChoices(List<?> weights) {
        this.available = new ArrayList<>(weights.size());
        for (Object weight : weights) {
            this.available.add(((PieceWeightAccess) weight).vanadium$copy());
        }
    }

    /** Adds up the weights, as vanilla does before each piece. Whether any kind with a limit is left. */
    public boolean weigh() {
        boolean isAnyBelowLimit = false;
        this.totalWeight = 0;
        for (PieceWeightAccess weight : this.available) {
            isAnyBelowLimit |= weight.vanadium$isBelowLimit();
            this.totalWeight += weight.vanadium$weight();
        }
        return isAnyBelowLimit;
    }

    public int totalWeight() {
        return this.totalWeight;
    }

    /** The list itself: vanilla removes entries from it. */
    public List<?> available() {
        return this.available;
    }

    public @Nullable Class<?> imposed() {
        return this.imposed;
    }

    public void impose(@Nullable Class<?> kind) {
        this.imposed = kind;
    }
}
