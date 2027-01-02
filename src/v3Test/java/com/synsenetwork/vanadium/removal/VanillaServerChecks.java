package com.synsenetwork.vanadium.removal;

import java.io.IOException;
import java.io.InputStream;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipFile;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Looks through the files of the world that the integration run saved. Then opens it on the unmodified Minecraft
 * server, in a JVM of its own without Fabric or any class of ours, and asks over its console whether what was saved is
 * there and goes on. Needs nothing but the JDK itself. The round trip's checks run their servers through it, too.
 */
public final class VanillaServerChecks {
    /** The byte of the live-server lock that belongs to the server, as in the integration run. */
    private static final long SERVER_PART = 1;

    /** In the {@code version.json} of Mojang's jar. */
    private static final Pattern PROTOCOL_VERSION = Pattern.compile("\"protocol_version\"\\s*:\\s*(\\d+)");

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

    /** What to ask a server that has started. It is saved and stopped afterwards. */
    @FunctionalInterface
    public interface Conversation {
        void hold(ServerConsole console, int port, int protocolVersion) throws IOException;
    }

    private VanillaServerChecks() {
    }

    /** @param args what the server's JVM is started with, in the working directory */
    public static void main(String[] args) throws IOException, InterruptedException {
        FileChannel turn = takeTurn();
        SavedSceneChecks scene = new SavedSceneChecks(new SavedWorld(Path.of("world")));
        scene.checkFiles();
        runServer(args, (console, port, protocolVersion) -> {
            checkWorld(console);
            scene.checkServer(console);
            scene.checkPlayer(console, port, protocolVersion);
            scene.checkProgress(console);
        });
        scene.checkSavedAgain();
        turn.close();
        System.out.println("Minecraft reopened the world without Vanadium; evidence retained in "
                + Path.of("").toAbsolutePath());
    }

    /**
     * The server's part of the live-server lock. Whoever takes it closes it after their last server, and not after a
     * failure: then it lasts as long as this process, which is longer than the server does.
     */
    public static FileChannel takeTurn() throws IOException {
        FileChannel turn = FileChannel.open(Path.of(System.getProperty("vanadium.live.lock")),
                StandardOpenOption.WRITE);
        turn.lock(SERVER_PART, 1, false);
        return turn;
    }

    /**
     * Runs the unmodified server in the working directory until it has saved its world and stopped. The caller has
     * {@linkplain #takeTurn the turn}.
     *
     * @param args as for {@link #main}
     */
    public static void runServer(String[] args, Conversation conversation) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>();
        command.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(List.of(args));
        Process server = new ProcessBuilder(command).redirectErrorStream(true).start();
        // Also after a failed check, and when the build is cancelled or runs out of time.
        Thread stop = new Thread(() -> server.destroyForcibly().onExit().join(), "Stop the unmodified server");
        Runtime.getRuntime().addShutdownHook(stop);

        ServerConsole console = new ServerConsole(server.inputReader(StandardCharsets.UTF_8),
                server.outputWriter(StandardCharsets.UTF_8));
        console.await("Done (");
        conversation.hold(console, serverPort(), protocolVersion(args));
        saveAndStop(console);

        int exitCode = server.waitFor();
        Runtime.getRuntime().removeShutdownHook(stop);
        check(exitCode == 0, "the server ended with exit code " + exitCode);
    }

    private static int serverPort() throws IOException {
        Properties properties = new Properties();
        try (InputStream input = Files.newInputStream(Path.of("server.properties"))) {
            properties.load(input);
        }
        return Integer.parseInt(properties.getProperty("server-port"));
    }

    /** @param args as for {@link #main}, with the server's jar behind {@code -jar} */
    private static int protocolVersion(String[] args) throws IOException {
        String jar = args[List.of(args).indexOf("-jar") + 1];
        try (ZipFile files = new ZipFile(jar);
             InputStream input = files.getInputStream(files.getEntry("version.json"))) {
            Matcher version = PROTOCOL_VERSION.matcher(new String(input.readAllBytes(), StandardCharsets.UTF_8));
            check(version.find(), "the server's jar doesn't say which protocol it has");
            return Integer.parseInt(version.group(1));
        }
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
