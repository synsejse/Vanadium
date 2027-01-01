package com.synsenetwork.vanadium.removal;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Opens the world that the integration run saved on the unmodified Minecraft server, in a JVM of its own without Fabric
 * or any class of ours, and asks over its console whether what was saved is there. Needs nothing but the JDK itself.
 */
public final class VanillaServerChecks {
    /** The byte of the live-server lock that belongs to the server, as in the integration run. */
    private static final long SERVER_PART = 1;

    /** The fixture and a margin for the two animals. The test only changes a copy of the world. */
    private static final String PLAYED_AREA = "-16 -16 63 63";

    /**
     * The fixture disables natural spawning and checks the exact UUIDs in the region files at shutdown. Here the
     * stock server has to load the animals, the edit and the items in the barrel.
     */
    private static final List<WorldCheck> WORLD_CHECKS = List.of(
            // ServerIntegrationChecks places it ten blocks above the lowest one.
            new WorldCheck("the placed stone", "0 -54 0", "block 0 -54 0 minecraft:stone"),
            new WorldCheck("the mined grass", "18 -60 20", "block 18 -60 20 minecraft:air"),
            new WorldCheck("the hopper transfer", "17 -60 30", "items block 17 -60 30 container.* minecraft:diamond"),
            new WorldCheck("the pig", "24 -60 24", "entity @e[type=minecraft:pig,limit=1]"),
            new WorldCheck("the cow", "26 -60 24", "entity @e[type=minecraft:cow,limit=1]"));

    /**
     * @param position  the block whose chunk has to be loaded, with its entities; in the overworld and the played area
     * @param condition what follows {@code /execute if}
     */
    private record WorldCheck(String what, String position, String condition) {
    }

    private VanillaServerChecks() {
    }

    /** @param args what the server's JVM is started with, in the working directory */
    public static void main(String[] args) throws IOException, InterruptedException {
        // Held for as long as this process lives, which is longer than the server does.
        FileChannel turn = FileChannel.open(Path.of(System.getProperty("vanadium.live.lock")),
                StandardOpenOption.WRITE);
        turn.lock(SERVER_PART, 1, false);

        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(args));
        Process server = new ProcessBuilder(command).redirectErrorStream(true).start();
        // Also after a failed check, and when the build is cancelled or runs out of time.
        Runtime.getRuntime().addShutdownHook(new Thread(() -> server.destroyForcibly().onExit().join()));

        ServerConsole console = new ServerConsole(server.inputReader(StandardCharsets.UTF_8),
                server.outputWriter(StandardCharsets.UTF_8));
        console.await("Done (");
        checkWorld(console);
        saveAndStop(console);

        int exitCode = server.waitFor();
        check(exitCode == 0, "the server ended with exit code " + exitCode);
        turn.close();
        System.out.println("Minecraft reopened the world without Vanadium; evidence retained in "
                + Path.of("").toAbsolutePath());
    }

    /** Vanilla replaces a chunk that it can't read by a fresh one, which has nothing of what was saved. */
    private static void checkWorld(ServerConsole console) throws IOException {
        console.send("forceload add " + PLAYED_AREA);
        console.await("Marked ");
        for (WorldCheck worldCheck : WORLD_CHECKS) {
            while (!console.passes("loaded " + worldCheck.position())) {
                // Entities load in the background; the server answers once a tick.
            }
            check(console.passes(worldCheck.condition()), "vanilla does not find " + worldCheck.what());
        }
    }

    private static void saveAndStop(ServerConsole console) throws IOException {
        console.send("save-all flush");
        String result = console.await("Saved the game", "Unable to save the game");
        check(result.startsWith("Saved"), "vanilla could not save the world");
        console.send("stop");
        console.awaitEnd();
    }
}
