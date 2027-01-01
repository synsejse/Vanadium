package com.synsenetwork.vanadium.menu;

import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * What a turn has made of a click, for good. Nobody changes it.
 *
 * @param changes   each slot that it changes or whose exact stack it depends on, once
 * @param search    what else it depends on, or null if that is all
 * @param revisions by part of the menu, the published one that it was worked out on, or {@link #UNTOUCHED}
 */
record ClickResult(List<SlotChange> changes, @Nullable SlotSearch search, long[] revisions) {
    static final long UNTOUCHED = -1;

    /** Host. Whether the click would still do exactly this to the live slots. */
    boolean isCurrent(MenuHost host) {
        for (SlotChange change : this.changes) {
            if (!host.isExactly(change.slot(), change.before())) {
                return false;
            }
        }
        return this.search == null || this.search.isCurrent(this.changes, host);
    }

    boolean changesPart(int part) {
        for (SlotChange change : this.changes) {
            if (change.isChange() && MenuPart.indexOf(change.slot(), this.revisions.length) == part) {
                return true;
            }
        }
        return false;
    }
}
