package com.synsenetwork.vanadium.roundtrip;

import com.synsenetwork.vanadium.removal.PlayerConnection;
import com.synsenetwork.vanadium.removal.SavedWorld;
import com.synsenetwork.vanadium.removal.ServerConsole;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Looks for the {@link RoundTripScene} in the files of a world that no server has open, and on an unmodified server
 * over its console.
 */
final class RoundTripSceneChecks {
    private static final String OVERWORLD = "overworld";

    /** What nobody changes apart from the blocks in the corners, for {@code /execute if}. */
    private static final List<String> KEPT = List.of(
            "items block " + RoundTripScene.BARREL + " container." + RoundTripScene.DIAMOND_SLOT
                    + " minecraft:diamond[count=" + RoundTripScene.DIAMONDS + ",custom_name=\""
                    + RoundTripScene.DIAMOND_NAME + "\"]",
            "entity @e[type=minecraft:cow,tag=" + RoundTripScene.COW_TAG + "]",
            "data storage " + RoundTripScene.STORAGE + " " + RoundTripScene.STORED);

    /** What Vanadium has added. */
    private static final List<String> ADDED = List.of(
            "block " + RoundTripScene.PLACED + " minecraft:cobblestone",
            "block " + RoundTripScene.HOPPER + " minecraft:hopper",
            "items block " + RoundTripScene.BARREL + " container.* minecraft:gold_ingot[count="
                    + RoundTripScene.GOLD + "]");

    private static final List<String> POWERED = List.of(
            "block " + RoundTripScene.LEVER + " minecraft:lever[powered=true]",
            "block " + RoundTripScene.LAST_WIRE + " minecraft:redstone_wire[power=" + RoundTripScene.LAST_POWER + "]",
            "block " + RoundTripScene.LAMP + " minecraft:redstone_lamp[lit=true]");

    private static final String LAMP_OFF = "block " + RoundTripScene.LAMP + " minecraft:redstone_lamp[lit=false]";
    private static final List<String> UNPOWERED = List.of(
            "block " + RoundTripScene.LAST_WIRE + " minecraft:redstone_wire[power=0]", LAMP_OFF);

    /** Only ends a run that is stuck. */
    private static final Duration LAMP_LIMIT = Duration.ofSeconds(30);

    private final SavedWorld world;

    RoundTripSceneChecks(SavedWorld world) {
        this.world = world;
    }

    /** @param brands of all servers that have had the world so far */
    void checkFiles(List<String> brands) throws IOException {
        List<String> foreign = this.world.foreignContents();
        check(foreign.isEmpty(), () -> "Minecraft would not have written " + foreign);

        Map<?, ?> level = (Map<?, ?>) this.world.read("level.dat").get("Data");
        check(brands.equals(level.get("ServerBrands")),
                () -> "the world was open on " + level.get("ServerBrands") + " instead of " + brands);

        for (int chunkX = RoundTripScene.FIRST_CHUNK; chunkX <= RoundTripScene.LAST_CHUNK; chunkX++) {
            for (int chunkZ = RoundTripScene.FIRST_CHUNK; chunkZ <= RoundTripScene.LAST_CHUNK; chunkZ++) {
                Map<String, Object> chunk = this.world.readChunk(OVERWORLD, "region", chunkX, chunkZ);
                check("minecraft:full".equals(chunk.get("Status")),
                        () -> "a chunk was saved as " + chunk.get("Status"));
            }
        }
        this.checkCow();

        byte[] offlineName = ("OfflinePlayer:" + RoundTripScene.PLAYER).getBytes(StandardCharsets.UTF_8);
        Map<String, Object> player =
                this.world.read("players/data/" + UUID.nameUUIDFromBytes(offlineName) + ".dat");
        check(Integer.valueOf(RoundTripScene.LEVEL).equals(player.get("XpLevel")),
                () -> "the player was saved with the level " + player.get("XpLevel"));
    }

    /** A cow that changes its chunk while the world is saved must be neither lost nor in both. */
    private void checkCow() throws IOException {
        List<Map<?, ?>> cows = new ArrayList<>();
        for (int chunkX = RoundTripScene.FIRST_CHUNK; chunkX <= RoundTripScene.LAST_CHUNK; chunkX++) {
            for (int chunkZ = RoundTripScene.FIRST_CHUNK; chunkZ <= RoundTripScene.LAST_CHUNK; chunkZ++) {
                Map<String, Object> chunk = this.world.findChunk(OVERWORLD, "entities", chunkX, chunkZ);
                if (chunk == null) {
                    continue;
                }
                for (Object entry : (List<?>) chunk.get("Entities")) {
                    Map<?, ?> entity = (Map<?, ?>) entry;
                    if (entity.get("Tags") instanceof List<?> tags && tags.contains(RoundTripScene.COW_TAG)) {
                        cows.add(entity);
                    }
                }
            }
        }

        check(cows.size() == 1, () -> "the cow was saved " + cows.size() + " times");
        Map<?, ?> cow = cows.getFirst();
        int[] id = Stream.of(RoundTripScene.COW_INTS.split(",")).mapToInt(Integer::parseInt).toArray();
        check(Arrays.equals(id, (int[]) cow.get("UUID")), "the cow has another UUID");
        List<?> position = (List<?>) cow.get("Pos");
        check(isInRoom((Double) position.get(0)) && isInRoom((Double) position.get(2)),
                () -> "the cow was saved outside its pen, at " + position);
    }

    private static boolean isInRoom(double coordinate) {
        return coordinate > RoundTripScene.ROOM_START && coordinate < RoundTripScene.ROOM_END;
    }

    /** Waits for the four chunks with their entities. Somebody has to have marked them for force loading. */
    static void awaitLoaded(ServerConsole console) throws IOException {
        for (String position : RoundTripScene.CORNER_BLOCKS.keySet()) {
            String[] coordinates = position.split(" ");
            console.send("forceload query " + coordinates[0] + " " + coordinates[2]);
            check(console.await("Chunk at ").endsWith(" is marked for force loading"),
                    () -> "the world has lost the ticket of the chunk at " + position);
            while (!console.passes("loaded " + position)) {
                // Entities load in the background; the server answers once a tick.
            }
        }
    }

    /** Before Vanadium. */
    void checkCreated(ServerConsole console) throws IOException {
        checkKept(console);
        checkAll(console, UNPOWERED);
    }

    /** After Vanadium, as long as the world exists. */
    void checkReturned(ServerConsole console) throws IOException {
        awaitLoaded(console);
        checkKept(console);
        checkAll(console, ADDED);
        check(!console.passes("items block " + RoundTripScene.HOPPER + " container.* *"),
                "the hopper still has some of the gold");
    }

    private static void checkKept(ServerConsole console) throws IOException {
        for (Map.Entry<String, String> block : RoundTripScene.CORNER_BLOCKS.entrySet()) {
            check(console.passes("block " + block.getKey() + " " + block.getValue()),
                    () -> "vanilla does not find " + block);
        }
        checkAll(console, KEPT);
    }

    void checkPowered(ServerConsole console) throws IOException {
        checkAll(console, POWERED);
    }

    void checkUnpowered(ServerConsole console) throws IOException {
        checkAll(console, UNPOWERED);
    }

    /** Vanilla goes on with a circuit that Vanadium has switched on. */
    void breakLever(ServerConsole console) throws IOException {
        console.send("setblock " + RoundTripScene.LEVER + " minecraft:air");
        console.await("Changed the block ");

        long start = System.nanoTime();
        while (!console.passes(LAMP_OFF)) {
            // The lamp goes out with a scheduled tick; the server answers once a tick.
            check(System.nanoTime() - start < LAMP_LIMIT.toNanos(), "the lamp is still on without its lever");
        }
        this.checkUnpowered(console);
    }

    /** As Vanadium saved the player. Afterwards they have left again. */
    void checkPlayer(ServerConsole console, int port, int protocolVersion) throws IOException {
        String name = RoundTripScene.PLAYER;
        String items = "items entity " + name + " ";
        String predicate = "{type:\"minecraft:entity_properties\",entity:\"this\",predicate:{"
                + "\"minecraft:type_specific/player\":{level:" + RoundTripScene.LEVEL
                + ",advancements:{\"" + RoundTripScene.ADVANCEMENT + "\":true}}}}";

        PlayerConnection player = PlayerConnection.join(name, port, protocolVersion);
        try {
            console.await(name + " joined the game");
            check(console.test("as " + name + " if predicate " + predicate),
                    "the player lacks the level or the advancement");
            checkAll(console, List.of(
                    "entity @a[name=" + name + ",x=" + RoundTripScene.WALKED_X + ",y=" + RoundTripScene.PLAYER_Y
                            + ",z=" + RoundTripScene.PLAYER_Z + ",distance=..0.1]",
                    items + "hotbar." + RoundTripScene.COBBLESTONE_SLOT + " minecraft:cobblestone[count="
                            + (RoundTripScene.COBBLESTONE - 1) + "]",
                    items + "hotbar." + RoundTripScene.PICKAXE_SLOT + " minecraft:diamond_pickaxe[damage="
                            + RoundTripScene.PICKAXE_DAMAGE + "]",
                    items + "enderchest." + RoundTripScene.EMERALD_SLOT + " minecraft:emerald[count="
                            + RoundTripScene.EMERALDS + "]"));
        } finally {
            player.close();
        }
        console.await(name + " left the game");
    }

    private static void checkAll(ServerConsole console, List<String> conditions) throws IOException {
        for (String condition : conditions) {
            check(console.passes(condition), () -> "vanilla does not find: " + condition);
        }
    }
}
