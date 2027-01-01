package com.synsenetwork.vanadium.entity;

/**
 * Whether there is an item that makes its wearer easier to see, so that a mob may see them beyond its range. Only data
 * packs and commands make such items.
 *
 * <p>Static, as items belong to no server: data packs are read before there is one, and clients read items too. Once
 * there has been one, there may be more, so nobody takes it back but the tests.
 */
public final class ConspicuousItems {
    private static volatile boolean exist;

    private ConspicuousItems() {
    }

    public static boolean exist() {
        return exist;
    }

    public static void setExist(boolean exist) {
        ConspicuousItems.exist = exist;
    }
}
