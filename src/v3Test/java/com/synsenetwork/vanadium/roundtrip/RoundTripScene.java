package com.synsenetwork.vanadium.roundtrip;

import java.util.Map;

/**
 * What the unmodified server builds in a world of its own, and what {@link RoundTripChecks} changes of it on Vanadium.
 * Needs nothing but the JDK, as the unmodified server's side has no Minecraft. Positions are blocks in the Overworld,
 * written as in a command.
 *
 * <p>The scene is a walled pen on a block of stone, far above the terrain. Four chunks meet in its middle, each of
 * another region file, and all of them have negative coordinates.
 */
final class RoundTripScene {
    /** The chunks on the near and the far side of the border, along x as along z. */
    static final int FIRST_CHUNK = -33;
    static final int LAST_CHUNK = -32;

    /** The stone with its walls, and the room inside them. Thick, as animals look for a way above solid blocks. */
    static final String STONE = "-520 273 -520 -505 284 -505";
    static final String ROOM = "-519 281 -519 -506 284 -506";

    /** Within the walls, along x as along z. */
    static final int ROOM_START = -519;
    static final int ROOM_END = -505;

    /** One block in each chunk, around the corner that they share, by its position. */
    static final Map<String, String> CORNER_BLOCKS = Map.of(
            "-513 281 -513", "minecraft:red_glazed_terracotta[facing=north]",
            "-512 281 -513", "minecraft:blue_glazed_terracotta[facing=east]",
            "-513 281 -512", "minecraft:lime_glazed_terracotta[facing=south]",
            "-512 281 -512", "minecraft:pink_glazed_terracotta[facing=west]");

    /** A lever, seven wires and a lamp in a row along x, across the border. Vanadium pulls the lever. */
    static final String LEVER = "-516 281 -510";
    static final String FIRST_WIRE = "-515 281 -510";
    static final String LAST_WIRE = "-509 281 -510";
    static final String LAMP = "-508 281 -510";
    static final int LAST_POWER = 9;

    /** Has diamonds from the start. The hopper that Vanadium puts on it adds the gold. */
    static final String BARREL = "-517 281 -517";
    static final String HOPPER = "-517 282 -517";
    static final int DIAMOND_SLOT = 5;
    static final int DIAMONDS = 9;
    static final String DIAMOND_NAME = "Kept gem";
    static final int GOLD = 3;

    static final String COW = "-508.5 281 -516.5";
    static final String COW_TAG = "round_trip_cow";

    /** The cow's UUID, in the two ways in which Minecraft writes one. */
    static final String COW_INTS = "1,2,3,4";
    static final String COW_ID = "00000001-0000-0002-0000-000300000004";

    /** Walks along the top of the wall, where the cow can't be in the way, and puts a block on it. */
    static final String PLAYER = "RoundTripPlayer";
    static final double PLAYER_X = -510.5;
    static final double PLAYER_Y = 285;
    static final double PLAYER_Z = -519.5;

    /** Where the player goes on Vanadium, in the next chunk. */
    static final double WALKED_X = -514.5;
    static final String PLACED = "-517 285 -520";

    static final int LEVEL = 17;
    static final String ADVANCEMENT = "minecraft:story/root";

    /** In the hotbar, where the first slot is selected, and in the ender chest. */
    static final int COBBLESTONE_SLOT = 0;
    static final int COBBLESTONE = 5;
    static final int PICKAXE_SLOT = 2;
    static final int PICKAXE_DAMAGE = 7;
    static final int EMERALD_SLOT = 11;
    static final int EMERALDS = 12;

    static final String STORAGE = "minecraft:round_trip";
    static final String STORED = "{kept:1234}";

    private RoundTripScene() {
    }
}
