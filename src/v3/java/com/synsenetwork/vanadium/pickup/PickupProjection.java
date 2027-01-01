package com.synsenetwork.vanadium.pickup;

/** The live side of one pickup. An interface so that tests of {@link PublishedPickups} need no world. */
@FunctionalInterface
interface PickupProjection {
    /** Host. Does to the live player and drop what was published, or returns false and changes nothing. */
    boolean project(PickupTransfer transfer);
}
