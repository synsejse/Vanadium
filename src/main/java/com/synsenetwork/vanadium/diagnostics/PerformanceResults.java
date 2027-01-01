package com.synsenetwork.vanadium.diagnostics;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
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
import java.util.List;

/**
 * Machine-readable results of profiles and of the test mods' benchmarks. Each is logged as one
 * {@code VANADIUM_RESULT {json}} line, so scripts can read the console, and saved under {@code vanadium/results/} in
 * the server directory. Every result records the configuration and versions it was measured with.
 */
public final class PerformanceResults {
    private static final String LOG_PREFIX = "VANADIUM_RESULT";
    private static final Gson COMPACT = new GsonBuilder().serializeSpecialFloatingPointValues().create();

    private static final Gson PRETTY =
            new GsonBuilder().serializeSpecialFloatingPointValues().setPrettyPrinting().create();

    private static final DateTimeFormatter FILE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss-SSS");

    private static final List<String> MODS = List.of("vanadium", "c2me", "lithium", "fabricloader", "fabric-api");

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
     * Publishes a finished profile, then logs {@code summary}, its headline numbers, with the result file's path and
     * sends that to {@code recipient}. Returns it, since {@code /vanadium profile report} shows it again.
     */
    static Component reportProfile(CommandSourceStack recipient, TickScheduler scheduler, String summary,
                                   JsonObject body) {
        MinecraftServer server = recipient.getServer();
        Path file = publish(server, scheduler, "profile", body);
        MutableComponent message = Component.literal("Vanadium profile · " + summary + "\n");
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
