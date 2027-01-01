package com.synsenetwork.vanadium.interest;

/** The tracked entities of one chunk. Apart, so that a player in a crowd doesn't have all of it tested one by one. */
record InterestCell(InterestGroup shownToAll, InterestGroup selective) {
    static InterestCell of(int chunkX, int chunkZ) {
        return new InterestCell(new InterestGroup(chunkX, chunkZ), new InterestGroup(chunkX, chunkZ));
    }

    InterestGroup groupOf(InterestMember member) {
        return member.isShownToAll() ? this.shownToAll : this.selective;
    }

    boolean isEmpty() {
        return this.shownToAll.size() == 0 && this.selective.size() == 0;
    }
}
