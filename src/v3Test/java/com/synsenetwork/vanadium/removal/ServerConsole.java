package com.synsenetwork.vanadium.removal;

import org.jspecify.annotations.Nullable;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Writer;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The console of an unmodified dedicated server: commands go in, its log comes out and is passed on to ours. Vanilla
 * only warns about much of what it can't read in a world, so any warning that isn't expected ends the conversation, as
 * an error does. A server that says nothing is waited for; the build's timeout ends that.
 */
public final class ServerConsole {
    /** {@code [06:44:28] [Server thread/INFO]: Done}; other lines are the JVM's or the rest of a longer message. */
    private static final Pattern LOG_LINE = Pattern.compile("\\[[^]]*] \\[.*?/([A-Z]+)]: (.*)");

    /** What vanilla's messages about a command that it can't parse end with. */
    private static final String SYNTAX_ERROR = "<--[HERE]";

    /** What it says instead of an answer when a command is about a single entity. */
    private static final String NO_ENTITY = "No entity was found";
    private static final String SYSTEM_CHAT = "System chat: ";
    private static final String PLAYER_LEFT = " left the game";

    /** The beginnings of warnings that say nothing about the world's contents. */
    private static final List<String> EXPECTED_WARNINGS = List.of(
            // The world lists the built-in data packs of Fabric API as enabled; vanilla goes on without them.
            "Missing data pack fabric",
            "Can't keep up!",
            // The fixture's server is offline.
            "**** SERVER IS RUNNING IN OFFLINE/INSECURE MODE!",
            "The server will make no attempt to authenticate usernames.",
            "While this makes the game possible to play without internet access",
            "To change this, set \"online-mode\"");

    private final BufferedReader log;
    private final Writer commands;

    /** A socket closed during Connection.tick can be noticed there and again when the next tick removes it. */
    private boolean playerLeft;

    ServerConsole(BufferedReader log, Writer commands) {
        this.log = log;
        this.commands = commands;
    }

    public void send(String command) throws IOException {
        this.commands.write(command + "\n");
        this.commands.flush();
    }

    /** The next message that begins with one of these. */
    public String await(String... beginnings) throws IOException {
        for (String message = this.next(); message != null; message = this.next()) {
            for (String beginning : beginnings) {
                if (message.startsWith(beginning)) {
                    return message;
                }
            }
            if (message.endsWith(SYNTAX_ERROR)) {
                throw new IllegalStateException("The server does not understand the command: " + message);
            }
            if (message.equals(NO_ENTITY)) {
                throw new IllegalStateException("The server misses the entity of the last command");
            }
        }
        throw new IllegalStateException("The server ended before it said '" + String.join("' or '", beginnings) + "'");
    }

    /** @param condition what follows {@code /execute if}; its position has to be loaded */
    public boolean passes(String condition) throws IOException {
        return this.test("if " + condition);
    }

    /** @param subcommands what follows {@code /execute}, with a condition at the end, and for one entity at most */
    public boolean test(String subcommands) throws IOException {
        this.send("execute " + subcommands);
        return this.await("Test passed", "Test failed").startsWith("Test passed");
    }

    /** Reads on until the server has closed its log. */
    void awaitEnd() throws IOException {
        while (this.next() != null) {
            // next() has looked at the line.
        }
    }

    /** Null once the server has ended. */
    private @Nullable String next() throws IOException {
        String line = this.log.readLine();
        if (line == null) {
            return null;
        }

        System.out.println(line);
        Matcher parts = LOG_LINE.matcher(line);
        if (!parts.matches()) {
            return line;
        }

        String message = parts.group(2);
        if (parts.group(1).equals("INFO") && message.startsWith(SYSTEM_CHAT)
                && message.endsWith(PLAYER_LEFT)) {
            this.playerLeft = true;
        }
        if (this.playerLeft && parts.group(1).equals("WARN") && message.equals("handleDisconnection() called twice")) {
            this.playerLeft = false;
            return message;
        }

        boolean unexpected = switch (parts.group(1)) {
            case "ERROR", "FATAL" -> true;
            case "WARN" -> EXPECTED_WARNINGS.stream().noneMatch(message::startsWith);
            default -> false;
        };
        if (unexpected) {
            throw new IllegalStateException("The server objected: " + line);
        }
        if (parts.group(1).equals("INFO") && message.startsWith(SYSTEM_CHAT)) {
            return message.substring(SYSTEM_CHAT.length());
        }
        return message;
    }
}
