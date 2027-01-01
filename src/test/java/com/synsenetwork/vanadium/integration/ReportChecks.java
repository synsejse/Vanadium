package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.serialization.JsonOps;
import com.synsenetwork.vanadium.diagnostics.TickBenchmark;
import com.synsenetwork.vanadium.live.LiveServer;
import net.minecraft.locale.Language;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.ComponentSerialization;
import net.minecraft.server.MinecraftServer;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What {@code /vanadium profile} and {@code /vanadium benchmark} report: a short summary that names the result file,
 * and no report of the sprint that the benchmark runs in.
 */
final class ReportChecks {
    /** The label of vanilla's sprint report. */
    private static final String REPORT = "report";
    private static final int MAX_SUMMARY_LINES = 3;

    private final MinecraftServer server;
    private final TickBenchmark benchmark = LiveServer.vanadium().benchmark();
    private LogCapture sprintReports;

    ReportChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        checks.then("start command reports", this::start);
        checks.then("command reports complete with their result files", this::finish);
        checks.await("vanilla sprint report only outside the benchmark", 20, this::checkSprintReports);
    }

    private void start() {
        // The benchmark owns its own sprint and rejects an already-sprinting server; the live run's own sprint ends
        // here, before the sprint reports are counted.
        this.server.tickRateManager().stopSprinting();
        this.sprintReports = captureSprintReports();
        this.sprintReports.mark("manual");
        // A manual /tick sprint keeps vanilla's "Sprint completed" line.
        this.runCommand("tick sprint 20");
        this.runCommand("tick sprint stop");
        this.sprintReports.mark("benchmark");
        this.runCommand("vanadium profile 30");
        // Finish after one tick without waiting for the normal five-second command minimum.
        check(this.benchmark.start(this.server.createCommandSourceStack(), 0), "the benchmark did not start");
    }

    private void finish() {
        this.runCommand("vanadium profile stop");
        this.runCommand("vanadium profile report");
        this.runCommand("vanadium benchmark report");
        check(!this.benchmark.isActive(), "the benchmark did not finish");
        this.checkSummary("profile", LiveServer.vanadium().profiler().lastReport());
        JsonObject result = this.checkSummary("benchmark", this.benchmark.lastReport());
        String numbers = String.format(Locale.ROOT,
                "%.1f TPS uncapped average · %d ticks in %.1fs · best ~1s window %d ticks",
                result.get("avgTps").getAsDouble(), result.get("ticks").getAsInt(),
                result.get("seconds").getAsDouble(), result.get("peakTps").getAsInt());
        check(this.benchmark.lastReport().getString().contains(numbers), "the benchmark's summary lacks " + numbers);
        this.sprintReports.mark("end");
    }

    private void runCommand(String command) {
        check(LiveServer.runCommand(this.server, command) == 1, "/" + command + " did not succeed");
    }

    /** Returns the result that the summary names. */
    private JsonObject checkSummary(String kind, Component summary) {
        JsonElement encoded = ComponentSerialization.CODEC.encodeStart(JsonOps.INSTANCE, summary).getOrThrow();
        String json = encoded.toString();
        check(json.contains("copy_to_clipboard") && json.contains("show_text"),
                "The " + kind + " summary's path lost its interactions: " + json);
        String text = ComponentSerialization.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow().getString();
        check(text.equals(summary.getString()) && text.startsWith("Vanadium " + kind + " · "),
                "Unexpected " + kind + " summary: " + text);

        // The summary is short and ends with the path of the result it wrote.
        String[] lines = text.split("\n", -1);
        String path = lines[lines.length - 1].replaceFirst("^Result: ", "");
        check(lines.length <= MAX_SUMMARY_LINES && path.endsWith(".json"), "Unexpected " + kind + " summary: " + text);
        Path file = this.server.getServerDirectory().resolve(path);
        try {
            JsonObject result = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            check(result.get("kind").getAsString().equals(kind), "no " + kind + " result at " + file);
            return result;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** Once every mark has been logged: exactly the manual sprint printed vanilla's report, the benchmark nothing. */
    private boolean checkSprintReports() {
        if (!this.sprintReports.isMarked("end")) {
            return false;
        }

        List<String> seen = this.sprintReports.until("end").stream()
                .map(label -> label.replace(LogCapture.MARK, "")).toList();
        this.sprintReports.close();
        check(seen.equals(List.of("manual", REPORT, "benchmark")), "vanilla sprint reports: expected one for the "
                + "manual /tick sprint and none for the benchmark, got " + seen);
        return true;
    }

    /**
     * Vanilla's sprint report as the server console logs it, matched up to its first argument in the server's language.
     */
    private static LogCapture captureSprintReports() {
        String prefix = Language.getInstance().getOrDefault("commands.tick.sprint.report").split("%", 2)[0];
        check(!prefix.isBlank(), "vanilla sprint report text missing");
        return new LogCapture(message -> message.contains(prefix) ? REPORT : null);
    }
}
