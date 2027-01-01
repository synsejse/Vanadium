package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.synsenetwork.vanadium.live.LiveServer;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.util.Locale;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What {@code /vanadium profile} reports: a short summary that names the result file. */
final class ReportChecks {
    private static final int MAX_SUMMARY_LINES = 3;

    private final MinecraftServer server;

    ReportChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        checks.then("a profile starts", () -> this.runCommand("vanadium profile 30"));
        checks.then("its report agrees with its result file", this::checkReport);
    }

    private void runCommand(String command) {
        check(LiveServer.runCommand(this.server, command) == 1, "/" + command + " did not succeed");
    }

    private void checkReport() {
        this.runCommand("vanadium profile stop");
        this.runCommand("vanadium profile report");
        Component report = LiveServer.vanadium().profiler().lastReport();
        JsonElement encoded = ComponentSerialization.CODEC.encodeStart(JsonOps.INSTANCE, report).getOrThrow();
        String json = encoded.toString();
        check(json.contains("copy_to_clipboard") && json.contains("show_text"),
                "the path in the report lost its interactions: " + json);
        String text = ComponentSerialization.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow().getString();
        check(text.equals(report.getString()), "the report changed on its way to a client: " + text);

        // The report is short and ends with the path of the result it wrote.
        String[] lines = text.split("\n", -1);
        String path = lines[lines.length - 1].replaceFirst("^Result: ", "");
        check(lines.length <= MAX_SUMMARY_LINES && path.endsWith(".json"), "unexpected report: " + text);
        JsonObject result = this.readResult(path);
        check(result.get("kind").getAsString().equals("profile"), "no profile at " + path);
        JsonObject ticks = result.getAsJsonObject("profile").getAsJsonObject("ticks");
        String summary = String.format(Locale.ROOT,
                "Vanadium profile · %d ticks in %.1fs · tick avg %.2f ms, p95 %.2f ms", ticks.get("count").getAsInt(),
                result.get("seconds").getAsDouble(), ticks.get("avgMs").getAsDouble(),
                ticks.get("p95Ms").getAsDouble());
        check(text.startsWith(summary), "expected '" + summary + "', got " + text);
    }

    private JsonObject readResult(String path) {
        try {
            return JsonParser.parseString(Files.readString(this.server.getServerDirectory().resolve(path)))
                    .getAsJsonObject();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
