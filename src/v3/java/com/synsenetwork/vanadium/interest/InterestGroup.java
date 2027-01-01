package com.synsenetwork.vanadium.interest;

import java.util.ArrayList;
import java.util.List;

/**
 * The entities of one chunk that are all {@link InterestMember#shownToAll} or all {@link InterestMember#selective},
 * with the smallest and the largest of their ranges. Server thread.
 */
final class InterestGroup {
    private final int chunkX;
    private final int chunkZ;
    private final List<InterestMember> members = new ArrayList<>();

    /** Of all members, before the server's scaling. Only valid while {@link #knowsRanges}. */
    private int narrowest;
    private int widest;
    private boolean knowsRanges;

    InterestGroup(int chunkX, int chunkZ) {
        this.chunkX = chunkX;
        this.chunkZ = chunkZ;
    }

    int chunkX() {
        return this.chunkX;
    }

    int chunkZ() {
        return this.chunkZ;
    }

    int size() {
        return this.members.size();
    }

    void add(InterestMember member) {
        this.members.add(member);
        this.forgetRanges();
    }

    void remove(InterestMember member) {
        if (!this.members.remove(member)) {
            throw new IllegalStateException("The entity is not in the group of its chunk");
        }
        this.forgetRanges();
    }

    void addAllTo(List<InterestMember> found) {
        found.addAll(this.members);
    }

    /** The next question for a range goes through all members again. */
    void forgetRanges() {
        this.knowsRanges = false;
    }

    /** The smallest range of a member. The group must have one. */
    int narrowest() {
        this.findRanges();
        return this.narrowest;
    }

    /** The largest range of a member. The group must have one. */
    int widest() {
        this.findRanges();
        return this.widest;
    }

    private void findRanges() {
        if (this.knowsRanges) {
            return;
        }

        int narrowest = Integer.MAX_VALUE;
        int widest = 0;
        for (int i = 0; i < this.members.size(); i++) {
            int range = this.members.get(i).range();
            narrowest = Math.min(narrowest, range);
            widest = Math.max(widest, range);
        }
        this.narrowest = narrowest;
        this.widest = widest;
        this.knowsRanges = true;
    }
}
