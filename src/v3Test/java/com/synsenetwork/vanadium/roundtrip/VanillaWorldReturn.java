package com.synsenetwork.vanadium.roundtrip;

import com.synsenetwork.vanadium.removal.SavedWorld;
import com.synsenetwork.vanadium.removal.VanillaServerChecks;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.List;

/**
 * The last part of the round trip: the unmodified server opens the world that it created and Vanadium changed. It
 * goes on with the world, saves it, and opens it once more. Needs nothing but the JDK itself.
 */
public final class VanillaWorldReturn {
    /** In the order in which the servers had the world. Proves that Vanadium was one of them. */
    private static final List<String> BRANDS = List.of("vanilla", "fabric");

    private VanillaWorldReturn() {
    }

    /** @param args what the server's JVM is started with, in the working directory */
    public static void main(String[] args) throws IOException, InterruptedException {
        FileChannel turn = VanillaServerChecks.takeTurn();
        RoundTripSceneChecks scene = new RoundTripSceneChecks(new SavedWorld(Path.of("world")));

        // Before vanilla repairs or drops anything.
        scene.checkFiles(BRANDS);
        VanillaServerChecks.runServer(args, (console, port, protocolVersion) -> {
            scene.checkReturned(console);
            scene.checkPowered(console);
            scene.checkPlayer(console, port, protocolVersion);
            scene.breakLever(console);
        });

        scene.checkFiles(BRANDS);
        VanillaServerChecks.runServer(args, (console, port, protocolVersion) -> {
            scene.checkReturned(console);
            scene.checkUnpowered(console);
            scene.checkPlayer(console, port, protocolVersion);
        });
        scene.checkFiles(BRANDS);

        turn.close();
        System.out.println("Minecraft went on with its world after Vanadium; evidence retained in "
                + Path.of("").toAbsolutePath());
    }
}
