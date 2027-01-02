package com.synsenetwork.vanadium.roundtrip;

import com.synsenetwork.vanadium.removal.PlayerConnection;
import com.synsenetwork.vanadium.removal.SavedWorld;
import com.synsenetwork.vanadium.removal.ServerConsole;
import com.synsenetwork.vanadium.removal.VanillaServerChecks;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The first part of the round trip: the unmodified server creates an ordinary world, and the {@link RoundTripScene}
 * in it over its console. No mod has seen the files yet. Needs nothing but the JDK itself.
 */
public final class VanillaWorldCreation {
    private static final Path WORLD = Path.of("world");

    private VanillaWorldCreation() {
    }

    /** @param args what the server's JVM is started with, in the working directory */
    public static void main(String[] args) throws IOException, InterruptedException {
        FileChannel turn = VanillaServerChecks.takeTurn();
        check(Files.notExists(WORLD), "there is a world already, which the unmodified server may not have created");

        VanillaServerChecks.runServer(args, (console, port, protocolVersion) -> {
            build(console);
            addPlayer(console, port, protocolVersion);
            new RoundTripSceneChecks(new SavedWorld(WORLD)).checkCreated(console);
        });
        // Also shows that the search for foreign contents accepts a world of vanilla's.
        new RoundTripSceneChecks(new SavedWorld(WORLD)).checkFiles(List.of("vanilla"));
        turn.close();
        System.out.println("Minecraft created the world; evidence retained in " + Path.of("").toAbsolutePath());
    }

    private static void build(ServerConsole console) throws IOException {
        // Nothing but the scene's own changes may happen to it: no snow, no lightning and no monsters.
        for (String rule : List.of("advance_weather false", "spawn_mobs false", "random_tick_speed 0")) {
            run(console, "gamerule minecraft:" + rule, "Game rule ");
        }

        String corner = RoundTripScene.ROOM_START + " " + RoundTripScene.ROOM_START;
        String oppositeCorner = RoundTripScene.ROOM_END + " " + RoundTripScene.ROOM_END;
        run(console, "forceload add " + corner + " " + oppositeCorner, "Marked 4 chunks ");
        RoundTripSceneChecks.awaitLoaded(console);

        run(console, "fill " + RoundTripScene.STONE + " minecraft:stone", "Successfully filled ");
        run(console, "fill " + RoundTripScene.ROOM + " minecraft:air", "Successfully filled ");
        for (Map.Entry<String, String> block : RoundTripScene.CORNER_BLOCKS.entrySet()) {
            place(console, block.getKey(), block.getValue());
        }

        run(console, "fill " + RoundTripScene.FIRST_WIRE + " " + RoundTripScene.LAST_WIRE + " minecraft:redstone_wire",
                "Successfully filled ");
        place(console, RoundTripScene.LAMP, "minecraft:redstone_lamp");
        place(console, RoundTripScene.LEVER, "minecraft:lever[face=floor]");

        place(console, RoundTripScene.BARREL, "minecraft:barrel[facing=up]");
        run(console, "item replace block " + RoundTripScene.BARREL + " container." + RoundTripScene.DIAMOND_SLOT
                + " with minecraft:diamond[custom_name=\"" + RoundTripScene.DIAMOND_NAME + "\"] "
                + RoundTripScene.DIAMONDS, "Replaced ");
        run(console, "summon minecraft:cow " + RoundTripScene.COW + " {UUID:[I;" + RoundTripScene.COW_INTS
                + "],PersistenceRequired:1b,Tags:[\"" + RoundTripScene.COW_TAG + "\"]}", "Summoned ");
        run(console, "data merge storage " + RoundTripScene.STORAGE + " " + RoundTripScene.STORED,
                "Modified storage ");
    }

    /** The server writes the three files of the player when they leave. */
    private static void addPlayer(ServerConsole console, int port, int protocolVersion) throws IOException {
        String name = RoundTripScene.PLAYER;
        PlayerConnection player = PlayerConnection.join(name, port, protocolVersion);
        try {
            console.await(name + " joined the game");
            run(console, "tp " + name + " " + RoundTripScene.PLAYER_X + " " + RoundTripScene.PLAYER_Y + " "
                    + RoundTripScene.PLAYER_Z, "Teleported ");
            run(console, "experience set " + name + " " + RoundTripScene.LEVEL + " levels", "Set ");
            run(console, "advancement grant " + name + " only " + RoundTripScene.ADVANCEMENT, "Granted ");

            String replace = "item replace entity " + name + " ";
            run(console, replace + "hotbar." + RoundTripScene.COBBLESTONE_SLOT + " with minecraft:cobblestone "
                    + RoundTripScene.COBBLESTONE, "Replaced ");
            run(console, replace + "hotbar." + RoundTripScene.PICKAXE_SLOT + " with minecraft:diamond_pickaxe[damage="
                    + RoundTripScene.PICKAXE_DAMAGE + "]", "Replaced ");
            run(console, replace + "enderchest." + RoundTripScene.EMERALD_SLOT + " with minecraft:emerald "
                    + RoundTripScene.EMERALDS, "Replaced ");
        } finally {
            player.close();
        }
        console.await(name + " left the game");
    }

    private static void place(ServerConsole console, String position, String block) throws IOException {
        run(console, "setblock " + position + " " + block, "Changed the block ");
    }

    /** @param answer how the server's answer begins once it has done that */
    private static void run(ServerConsole console, String command, String answer) throws IOException {
        console.send(command);
        console.await(answer);
    }
}
