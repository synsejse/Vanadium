package com.synsenetwork.vanadium.drop;

/** What {@link DropTurns} needs of an item entity that vanilla keeps to itself. Server thread. */
public interface ItemMotionAccess {
    /** In ticks, as {@code ItemEntity.getAge}. */
    void vanadium$setAge(int age);

    /** Has the item look for others that it can merge with, as its own tick does now and then. */
    void vanadium$mergeWithNeighbours();
}
