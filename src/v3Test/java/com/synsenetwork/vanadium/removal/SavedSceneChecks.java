package com.synsenetwork.vanadium.removal;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Looks for the {@link SavedScene}: in the files before the unmodified server has changed any, on that server, which
 * also has to go on with what was pending, and in the files that it leaves. {@link VanillaServerChecks} calls each
 * step once, in this order.
 */
final class SavedSceneChecks {
    private static final String OVERWORLD = "overworld";
    private static final String IN_NETHER = "in minecraft:the_nether ";
    private static final String MAP_ID = "minecraft:map_id";

    /** What a block of the scene is, for {@code /execute if block}. */
    private record SceneBlock(String position, String block) {
    }

    private static final List<SceneBlock> BLOCKS = List.of(
            new SceneBlock(SavedScene.LEVER, "minecraft:lever[powered=true]"),
            new SceneBlock(SavedScene.FIRST_WIRE, "minecraft:redstone_wire[power=" + SavedScene.FIRST_POWER + "]"),
            new SceneBlock(SavedScene.LAST_WIRE, "minecraft:redstone_wire[power=" + SavedScene.LAST_POWER + "]"),
            new SceneBlock(SavedScene.CIRCUIT_LAMP, "minecraft:redstone_lamp[lit=true]"),
            new SceneBlock(SavedScene.LECTERN, "minecraft:lectern"),
            new SceneBlock(SavedScene.GLOWSTONE, "minecraft:glowstone"),
            new SceneBlock(SavedScene.LAMP, "minecraft:redstone_lamp[lit=true]"),
            new SceneBlock(SavedScene.SPRING, "minecraft:water[level=0]"),
            new SceneBlock(SavedScene.BELOW_SPRING, "minecraft:air"));

    /** The first rider's wool is red. */
    private static final List<String> RIDERS = List.of(
            "{id:\"minecraft:sheep\",Color:14b,Health:" + SavedScene.SHEEP_HEALTH + ".0f}",
            "{id:\"minecraft:chicken\"}");

    private final SavedWorld world;

    SavedSceneChecks(SavedWorld world) {
        this.world = world;
    }

    /** What vanilla would repair or overlook without a word. */
    void checkFiles() throws IOException {
        List<String> foreign = this.world.foreignContents();
        check(foreign.isEmpty(), () -> "Minecraft would not have written " + foreign);

        Map<String, Object> chunk =
                this.world.readChunk(OVERWORLD, "region", SavedScene.CHUNK_X, SavedScene.CHUNK_Z);
        Object lit = chunk.get("isLightOn");
        check(Byte.valueOf((byte) 1).equals(lit), "the scene was saved without its light, which vanilla computes anew");
        // The entire bottom section is in the fill. The one above it is only partly in it.
        boolean saved = false;
        for (Object entry : (List<?>) chunk.get("sections")) {
            Map<?, ?> section = (Map<?, ?>) entry;
            if (((Number) section.get("Y")).intValue() == (int) chunk.get("yPos")) {
                Map<?, ?> biomes = (Map<?, ?>) section.get("biomes");
                saved = List.of(SavedScene.BIOME).equals(biomes.get("palette"));
                break;
            }
        }
        check(saved, "the bottom section was saved without the chosen biome");
        check(this.freeTickets() == 0, "the villager's job site was saved as free");
        this.checkMap();
    }

    /** Before anything in the scene is changed. */
    void checkServer(ServerConsole console) throws IOException {
        console.send("forceload add " + column(SavedScene.LECTERN));
        console.await("Marked ");
        console.send("execute " + IN_NETHER + "run forceload add " + column(SavedScene.DISPENSER));
        console.await("Marked ");
        while (!console.passes("loaded " + SavedScene.LECTERN)
                || !console.test(IN_NETHER + "if loaded " + SavedScene.DISPENSER)) {
            // Entities load in the background; the server answers once a tick.
        }

        for (SceneBlock expected : BLOCKS) {
            check(console.passes("block " + expected.position() + " " + expected.block()),
                    () -> "vanilla does not find " + expected);
        }
        // At the lectern, a block from the border, Minecraft can choose a sample from the next chunk.
        check(console.passes("biome " + SavedScene.LIT_ROOM + " " + SavedScene.BIOME), "the biome is another one");
        check(console.test("positioned " + SavedScene.LIT_ROOM + " if predicate {type:\"minecraft:location_check\","
                + "predicate:{light:{light:" + SavedScene.ROOM_LIGHT + "}}}"), "the closed room has another light");
        check(console.test(IN_NETHER + "if items block " + SavedScene.DISPENSER + " container."
                + SavedScene.DISPENSER_SLOT + " minecraft:diamond[count=" + SavedScene.DIAMONDS + "]"),
                "the diamonds in the Nether are gone");

        for (String rider : RIDERS) {
            check(console.passes("data entity @e[type=minecraft:oak_boat,tag=" + SavedScene.BOAT_TAG
                    + ",limit=1] Passengers[" + rider + "]"), () -> "the boat is without its rider " + rider);
        }
        check(console.passes("entity @e[type=minecraft:villager,tag=" + SavedScene.VILLAGER_TAG + "]"),
                "the villager is gone");

        check(console.passes("score " + SavedScene.SCORE_HOLDER + " " + SavedScene.OBJECTIVE + " matches "
                + SavedScene.SCORE), "the score is gone");
        check(console.passes("data storage " + SavedScene.STORAGE + " {" + SavedScene.STORAGE_KEY + ":"
                + SavedScene.STORED + "}"), "the command storage is empty");
        console.send("gamerule minecraft:spawn_mobs");
        check(console.await("Game rule ").endsWith("false"), "the fixture's game rule is back at its default");
    }

    /** Vanilla reads the three files of a player when they log in. Afterwards they have left again. */
    void checkPlayer(ServerConsole console, int port, int protocolVersion) throws IOException {
        String items = "items entity " + SavedScene.PLAYER + " ";
        String predicate = "{type:\"minecraft:entity_properties\",entity:\"this\",predicate:{"
                + "\"minecraft:type_specific/player\":{level:" + SavedScene.LEVEL
                + ",stats:[{type:\"minecraft:custom\",stat:\"minecraft:jump\",value:" + SavedScene.JUMPS + "}]"
                + ",advancements:{\"" + SavedScene.ADVANCEMENT + "\":true}}}}";

        PlayerConnection player = PlayerConnection.join(SavedScene.PLAYER, port, protocolVersion);
        try {
            console.await(SavedScene.PLAYER + " joined the game");
            check(console.test("as " + SavedScene.PLAYER + " if predicate " + predicate),
                    "the player lacks the level, the jumps or the advancement");
            check(console.test("at " + SavedScene.PLAYER + " if biome ~ ~ ~ " + SavedScene.BIOME),
                    "the player is not where they left");
            check(console.passes(items + "hotbar." + SavedScene.SWORD_SLOT + " minecraft:diamond_sword[damage="
                    + SavedScene.SWORD_DAMAGE + ",custom_name=\"" + SavedScene.SWORD_NAME + "\"]"),
                    "the player's sword is gone or another one");
            check(console.passes(items + "inventory." + SavedScene.MAP_SLOT + " minecraft:filled_map[map_id="
                    + this.mapId() + "]"), "the player's map is gone");
            check(console.passes(items + "enderchest." + SavedScene.EMERALD_SLOT + " minecraft:emerald[count="
                    + SavedScene.EMERALDS + "]"), "the player's ender chest lacks the emeralds");
            check(console.passes(items + "armor.head minecraft:golden_helmet"), "the player's helmet is gone");
        } finally {
            player.close();
        }
        console.await(SavedScene.PLAYER + " left the game");
    }

    /** Ends what was at rest or pending: the circuit, the ticks and the villager's claim. */
    void checkProgress(ServerConsole console) throws IOException {
        console.send("setblock " + SavedScene.LEVER + " minecraft:air");
        console.await("Changed the block ");
        check(console.passes("block " + SavedScene.LAST_WIRE + " minecraft:redstone_wire[power=0]"),
                "the dust does not follow its lever");
        console.send("kill @e[tag=" + SavedScene.VILLAGER_TAG + "]");
        console.await("Killed ");

        // The delays count from the loading of the chunk, which was before this.
        console.send("tick sprint " + SavedScene.TICK_DELAY);
        console.await("Sprint completed ");
        check(console.passes("block " + SavedScene.LAMP + " minecraft:redstone_lamp[lit=false]"),
                "the lamp's scheduled tick was lost");
        check(console.passes("block " + SavedScene.BELOW_SPRING + " minecraft:water"),
                "the water's scheduled tick was lost");
        check(console.passes("block " + SavedScene.CIRCUIT_LAMP + " minecraft:redstone_lamp[lit=false]"),
                "the circuit's lamp is still on");
    }

    /** After the server has ended. */
    void checkSavedAgain() throws IOException {
        // Only who has read both the claim and the record gives the ticket back.
        check(this.freeTickets() == 1, "the dead villager's job site is still taken");
        this.checkMap();
        check(Integer.valueOf(SavedScene.LEVEL).equals(this.player().get("XpLevel")),
                "vanilla saved the player with another level");
    }

    private int freeTickets() throws IOException {
        Map<?, ?> sections = (Map<?, ?>) this.world.readChunk(OVERWORLD, "poi", SavedScene.CHUNK_X, SavedScene.CHUNK_Z)
                .get("Sections");
        for (Object section : sections.values()) {
            for (Object entry : (List<?>) ((Map<?, ?>) section).get("Records")) {
                Map<?, ?> record = (Map<?, ?>) entry;
                int[] position = (int[]) record.get("pos");
                if (SavedScene.LECTERN.equals(position[0] + " " + position[1] + " " + position[2])) {
                    check("minecraft:librarian".equals(record.get("type")), () -> "the job site is " + record);
                    // Minecraft leaves a 0 away.
                    return record.get("free_tickets") instanceof Integer free ? free : 0;
                }
            }
        }
        throw new AssertionError("the lectern has no record");
    }

    private void checkMap() throws IOException {
        Map<?, ?> map = (Map<?, ?>) this.world.read("data/minecraft/maps/" + this.mapId() + ".dat").get("data");
        check(((byte[]) map.get("colors"))[SavedScene.MAP_PIXEL] == SavedScene.MAP_COLOR,
                "the player's map has lost its picture");
    }

    /** Of the only map that the player has. */
    private int mapId() throws IOException {
        for (Object entry : (List<?>) this.player().get("Inventory")) {
            Map<?, ?> stack = (Map<?, ?>) entry;
            if (stack.get("components") instanceof Map<?, ?> components
                    && components.get(MAP_ID) instanceof Integer id) {
                return id;
            }
        }
        throw new AssertionError("the player was saved without the map");
    }

    private Map<String, Object> player() throws IOException {
        byte[] offlineName = ("OfflinePlayer:" + SavedScene.PLAYER).getBytes(StandardCharsets.UTF_8);
        return this.world.read("players/data/" + UUID.nameUUIDFromBytes(offlineName) + ".dat");
    }

    /** The position without its height. */
    private static String column(String position) {
        String[] coordinates = position.split(" ");
        return coordinates[0] + " " + coordinates[2];
    }
}
