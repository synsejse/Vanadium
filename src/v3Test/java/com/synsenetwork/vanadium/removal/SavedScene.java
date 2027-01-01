package com.synsenetwork.vanadium.removal;

/**
 * What {@code RemovalStateChecks} builds on Vanadium, and {@link SavedSceneChecks} looks for on the unmodified server.
 * Has only compile-time constants: the live fixture's jar comes without this package. Positions are blocks, written as
 * in a command, and in the Overworld unless they say otherwise.
 */
public final class SavedScene {
    /** The chunk of everything here, in both levels. Far from what the other live checks build. */
    public static final int CHUNK_X = 60;
    public static final int CHUNK_Z = -60;

    /** Of all entities in the scene apart from the player. */
    public static final String BOAT_TAG = "removal_boat";
    public static final String VILLAGER_TAG = "removal_villager";
    public static final int SHEEP_HEALTH = 5;

    /** Lit, without power. The tick that will notice is {@link #TICK_DELAY} away. */
    public static final String LAMP = "961 -60 -959";

    /** Water that hasn't begun to fall into the air below it. Its tick is as far away as the lamp's. */
    public static final String SPRING = "961 -58 -955";
    public static final String BELOW_SPRING = "961 -59 -955";

    /** In ticks. At normal speed five minutes, which is as long as a live run may take. */
    public static final int TICK_DELAY = 6_000;

    /** A lever that is on, five wires and a lamp, in a row along x. */
    public static final String LEVER = "965 -60 -959";
    public static final String FIRST_WIRE = "966 -60 -959";
    public static final String LAST_WIRE = "970 -60 -959";
    public static final String CIRCUIT_LAMP = "971 -60 -959";
    public static final int FIRST_POWER = 15;
    public static final int LAST_POWER = 11;

    /** The villager's job site. */
    public static final String LECTERN = "961 -60 -950";

    /** In a closed box of stone, with one block of air beside it. */
    public static final String GLOWSTONE = "966 -59 -955";
    public static final String LIT_ROOM = "967 -59 -955";
    public static final int ROOM_LIGHT = 14;

    /** Of the whole scene, in place of the flat world's plains. */
    public static final String BIOME = "minecraft:cherry_grove";

    /** In the Nether. */
    public static final String DISPENSER = "968 100 -952";
    public static final int DISPENSER_SLOT = 4;
    public static final int DIAMONDS = 9;

    public static final String PLAYER = "RemovalPlayer";
    public static final int LEVEL = 23;
    public static final int JUMPS = 31;
    public static final String ADVANCEMENT = "minecraft:story/root";
    public static final String CRITERION = "crafting_table";

    /** In the hotbar, the rest of the inventory and the ender chest, each counted from 0. */
    public static final int SWORD_SLOT = 3;
    public static final int MAP_SLOT = 1;
    public static final int EMERALD_SLOT = 5;
    public static final String SWORD_NAME = "Kept blade";
    public static final int SWORD_DAMAGE = 7;
    public static final int EMERALDS = 12;

    /** One pixel of the player's map, which is locked and otherwise empty: its index and its packed colour. */
    public static final int MAP_PIXEL = 643;
    public static final int MAP_COLOR = 34;

    public static final String OBJECTIVE = "removal_score";
    public static final String SCORE_HOLDER = "Keeper";
    public static final int SCORE = 42;

    /** In Minecraft's own namespace, as another one is a file of its own. */
    public static final String STORAGE = "minecraft:removal";
    public static final String STORAGE_KEY = "kept";
    public static final int STORED = 1_234;

    private SavedScene() {
    }
}
