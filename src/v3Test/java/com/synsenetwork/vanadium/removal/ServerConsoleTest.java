package com.synsenetwork.vanadium.removal;

import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class ServerConsoleTest {
    private final StringWriter commands = new StringWriter();

    /** Of a server that has already logged these lines. */
    private ServerConsole console(String... lines) {
        return new ServerConsole(new BufferedReader(new StringReader(String.join("\n", lines))), this.commands);
    }

    private static String info(String message) {
        return "[06:44:28] [Server thread/INFO]: " + message;
    }

    private static String warning(String message) {
        return "[06:44:28] [Server thread/WARN]: " + message;
    }

    @Test
    void conditionsAreAskedOneAfterTheOther() throws IOException {
        ServerConsole console = this.console(info("Preparing level \"world\""), info("Done (0.829s)! For help"),
                info("System chat: Marked 25 chunks in minecraft:overworld"), info("System chat: Test failed"),
                info("System chat: Test passed"), info("Test passed. Count: 3"));
        console.await("Done (");
        console.await("Marked ");
        assertFalse(console.passes("loaded 0 -54 0"));
        assertTrue(console.passes("loaded 0 -54 0"));
        assertTrue(console.passes("entity @e"));
        assertEquals("execute if loaded 0 -54 0\nexecute if loaded 0 -54 0\nexecute if entity @e\n",
                this.commands.toString());
    }

    @Test
    void vanillaCanNoticeTheLostConnectionTwiceOnlyAfterThePlayerLeaves() throws IOException {
        String left = info("System chat: " + SavedScene.PLAYER + " left the game");
        String twice = warning("handleDisconnection() called twice");
        this.console(left, twice).awaitEnd();

        assertThrows(IllegalStateException.class, () -> this.console(twice).awaitEnd());
        assertThrows(IllegalStateException.class, () -> this.console(left, twice, twice).awaitEnd());
        assertThrows(IllegalStateException.class, () -> this.console(left, warning("Unknown entity")).awaitEnd());
    }

    @Test
    void expectedWarningsAndTheLinesOfTheJvmAreNoObjection() throws IOException {
        this.console("Unpacking 26.3/server-26.3.jar", warning("Missing data pack fabric-convention-tags-v2"),
                warning("**** SERVER IS RUNNING IN OFFLINE/INSECURE MODE!"), info("Done (1s)!")).await("Done (");
    }

    @Test
    void whatVanillaCannotReadIsAnObjection() {
        for (String objection : new String[]{warning("Skipping Entity with id vanadium:mob"),
                warning("Missing data pack vanadium"), "[06:44:28] [IO-Worker-3/ERROR]: Failed to read chunk [0, 0]",
                "[06:44:28] [main/FATAL]: Failed to start the minecraft server"}) {
            ServerConsole console = this.console(objection, info("Done (1s)!"));
            assertThrows(IllegalStateException.class, () -> console.await("Done ("), objection);
        }
        // It may also come while the server stops.
        assertThrows(IllegalStateException.class,
                () -> this.console(info("Stopping server"), warning("Failed to synchronize chunks")).awaitEnd());
    }

    @Test
    void anAnswerThatNeverComesFails() {
        assertThrows(IllegalStateException.class, () -> this.console(info("Loading properties")).await("Done ("));
        ServerConsole console = this.console(info("Incorrect argument for command"),
                info("execute if blok<--[HERE]"), info("Test passed"));
        assertThrows(IllegalStateException.class, () -> console.passes("blok"));
        ServerConsole withoutEntity = this.console(info("System chat: No entity was found"), info("Test passed"));
        assertThrows(IllegalStateException.class, () -> withoutEntity.test("as Nobody if entity @s"));
    }
}
