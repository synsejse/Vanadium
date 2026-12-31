package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.ConfigOption;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Machine-readable command results. Each result is logged as one {@code VANADIUM_RESULT {json}} line, so scripts can
 * read the console, and saved under {@code vanadium/results/} in the server directory. Every result records the
 * configuration and versions it was measured with.
 */
public final class PerformanceResults {
    private static final String LOG_PREFIX = "VANADIUM_RESULT";
    private static final Gson COMPACT = new GsonBuilder().serializeSpecialFloatingPointValues().create();

    private static final Gson PRETTY =
            new GsonBuilder().serializeSpecialFloatingPointValues().setPrettyPrinting().create();

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    /** Stages that a profile's summary names, the slowest first. */
    private static final int SUMMARY_STAGES = 3;

    private static final List<String> MODS = List.of("vanadium", "c2me", "lithium", "fabricloader", "fabric-api");

    /** A stage's part of a server tick. */
    private record StageTime(String stage, double millisPerTick) {
    }

    private PerformanceResults() {
    }

    /**
     * Logs and saves {@code body} as a {@code kind} result; returns the saved file, or null if writing failed. Public
     * for the test mods' benchmarks.
     */
    public static @Nullable Path publish(MinecraftServer server, TickScheduler scheduler, String kind,
                                         JsonObject body) {
        LocalDateTime now = LocalDateTime.now();
        JsonObject result = new JsonObject();
        result.addProperty("kind", kind);
        result.addProperty("time", now.toString());
        result.add("environment", environment(server, scheduler));
        body.entrySet().forEach(entry -> result.add(entry.getKey(), entry.getValue()));
        Vanadium.LOGGER.info("{} {}", LOG_PREFIX, COMPACT.toJson(result));

        Path file = server.getServerDirectory()
                .resolve("vanadium/results/" + kind + "-" + now.format(FILE_TIME) + ".json");
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, PRETTY.toJson(result) + "\n");
            return file;
        } catch (IOException e) {
            Vanadium.LOGGER.warn("Could not save Vanadium result to {}", file, e);
            return null;
        }
    }

    /**
     * Publishes a finished capture, then logs a short summary with the result file's path and sends it to
     * {@code recipient}. Returns the summary, which {@code /vanadium <kind> report} shows again.
     */
    static Component report(CommandSourceStack recipient, TickScheduler scheduler, String kind, JsonObject body) {
        MinecraftServer server = recipient.getServer();
        Path file = publish(server, scheduler, kind, body);
        MutableComponent message = Component.literal("Vanadium " + kind + " · " + summary(kind, body) + "\n");
        if (file == null) {
            message.append(Component.literal("Result file not saved; the full JSON is in the server log's "
                    + LOG_PREFIX + " line").withStyle(ChatFormatting.YELLOW));
        } else {
            String path = relativePath(server, file);
            message.append(Component.literal("Result: " + path).withStyle(style -> style
                    .withColor(ChatFormatting.GRAY)
                    .withClickEvent(new ClickEvent.CopyToClipboard(path))
                    .withHoverEvent(new HoverEvent.ShowText(
                            Component.literal("Click to copy this server-relative path")))));
        }
        Vanadium.LOGGER.info(message.getString());
        recipient.sendSuccess(() -> message, false);
        return message;
    }

    /** The headline numbers of a {@code profile} or {@code benchmark} result; the result file holds the rest. */
    static String summary(String kind, JsonObject result) {
        return kind.equals("benchmark") ? benchmarkSummary(result) : profileSummary(result);
    }

    private static String benchmarkSummary(JsonObject result) {
        return String.format(Locale.ROOT, "%.1f TPS uncapped average · %d ticks in %.1fs · best ~1s window %d ticks",
                number(result, "avgTps"), (long) number(result, "ticks"), number(result, "seconds"),
                (long) number(result, "peakTps"));
    }

    private static String profileSummary(JsonObject result) {
        double seconds = number(result, "seconds");
        JsonObject profile = result.getAsJsonObject("profile");
        JsonObject ticks = profile.getAsJsonObject("ticks");
        double count = number(ticks, "count");
        if (count == 0) {
            return String.format(Locale.ROOT, "no ticks captured in %.1fs", seconds);
        }

        StringBuilder summary = new StringBuilder(String.format(Locale.ROOT,
                "%d ticks in %.1fs · tick avg %.2f ms, p95 %.2f ms",
                (long) count, seconds, number(ticks, "avgMs"), number(ticks, "p95Ms")));

        // Stage totals cover every dimension: per server tick, not per dimension's run of the stage.
        List<StageTime> stages = new ArrayList<>();
        for (Map.Entry<String, JsonElement> entry : profile.getAsJsonObject("stages").entrySet()) {
            JsonObject stage = entry.getValue().getAsJsonObject();
            if (number(stage, "tasks") > 0) {
                double totalMillis = number(stage.getAsJsonObject("execution"), "totalMs");
                stages.add(new StageTime(entry.getKey(), totalMillis / count));
            }
        }
        stages.sort(Comparator.comparingDouble(StageTime::millisPerTick).reversed());
        for (int i = 0; i < Math.min(SUMMARY_STAGES, stages.size()); i++) {
            StageTime stage = stages.get(i);
            summary.append(i == 0 ? "\nSlowest stages, ms per tick: " : " · ")
                    .append(String.format(Locale.ROOT, "%s %.2f", stage.stage(), stage.millisPerTick()));
        }
        return summary.toString();
    }

    /** 0 where the result lacks the number. */
    private static double number(JsonObject json, String key) {
        JsonElement value = json.get(key);
        return value != null ? value.getAsDouble() : 0;
    }

    /** From the server's directory, for chat messages; absolute where that is impossible. */
    private static String relativePath(MinecraftServer server, Path file) {
        try {
            return server.getServerDirectory().toAbsolutePath().relativize(file.toAbsolutePath()).toString();
        } catch (IllegalArgumentException _) {
            // Paths on different Windows drives cannot be made relative to each other.
            return file.toString();
        }
    }

    private static JsonObject environment(MinecraftServer server, TickScheduler scheduler) {
        JsonObject environment = new JsonObject();
        environment.addProperty("minecraft", server.getServerVersion());
        environment.addProperty("dedicated", server.isDedicatedServer());
        for (String mod : MODS) {
            FabricLoader.getInstance().getModContainer(mod).ifPresent(container -> environment.addProperty(
                    mod, container.getMetadata().getVersion().getFriendlyString()));
        }

        Runtime runtime = Runtime.getRuntime();
        environment.addProperty("java", Runtime.version().toString());
        environment.addProperty("availableProcessors", runtime.availableProcessors());
        environment.addProperty("maxHeapMiB", runtime.maxMemory() / (1024 * 1024));

        environment.addProperty("activeWorkers", scheduler.workerCount());
        environment.addProperty("isolation", scheduler.isolation());
        JsonObject config = new JsonObject();
        for (ConfigOption option : ConfigOption.ALL) {
            config.add(option.name(), COMPACT.toJsonTree(option.get(Vanadium.config())));
        }
        environment.add("config", config);
        return environment;
    }
}
