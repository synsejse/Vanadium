package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.publication.Slot;

import java.util.List;

/**
 * Which items become one. Published as their reservations, and done to the live ones by the host.
 *
 * @param asker        one of the participants: all others are in its reach
 * @param participants at least two. The first stays and gets all that the others have
 */
record Merge(Slot<MergeItem> asker, List<Slot<MergeItem>> participants) {
}
