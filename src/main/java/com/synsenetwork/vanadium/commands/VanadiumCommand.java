package com.synsenetwork.vanadium.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.suggestion.SuggestionsBuilder;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.config.ConfigFile;
import com.synsenetwork.vanadium.config.ConfigOption;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.config.WorkerCount;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.permissions.Permissions;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static net.minecraft.commands.Commands.argument;
import static net.minecraft.commands.Commands.literal;

/** {@code /vanadium}: status, live options, config reload, profiling and benchmarking. */
public final class VanadiumCommand {
    /** What a command returns that did nothing. */
    private static final int FAILURE = 0;

    /** How long a profile or a benchmark takes. */
    private static final int DEFAULT_SECONDS = 30;
    private static final int LEAST_BENCHMARK_SECONDS = 5;
    private static final int MOST_SECONDS = 300;

    private VanadiumCommand() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
        Predicate<CommandSourceStack> operator =
                source -> source.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        dispatcher.register(literal("vanadium")
                .executes(VanadiumCommand::status)
                .then(literal("status").executes(VanadiumCommand::status))
                .then(literal("profile").requires(operator)
                        .executes(context -> profile(context, DEFAULT_SECONDS))
                        .then(argument("seconds", IntegerArgumentType.integer(1, MOST_SECONDS))
                                .executes(context -> profile(
                                        context, IntegerArgumentType.getInteger(context, "seconds"))))
                        .then(literal("stop").executes(VanadiumCommand::stopProfile))
                        .then(literal("report").executes(
                                context -> show(context, server().profiler().lastReport()))))
                .then(literal("set").requires(operator)
                        .then(argument("option", StringArgumentType.word())
                                .suggests((_, builder) ->
                                        SharedSuggestionProvider.suggest(ConfigOption.LIVE.keySet(), builder))
                                .then(argument("value", StringArgumentType.word())
                                        .suggests(VanadiumCommand::suggestValues)
                                        .executes(VanadiumCommand::set))))
                .then(literal("reload").requires(operator).executes(VanadiumCommand::reload))
                .then(literal("benchmark").requires(operator)
                        .executes(context -> benchmark(context, DEFAULT_SECONDS))
                        .then(literal("report").executes(
                                context -> show(context, server().benchmark().lastReport())))
                        .then(argument("seconds",
                                IntegerArgumentType.integer(LEAST_BENCHMARK_SECONDS, MOST_SECONDS))
                                .executes(context -> benchmark(
                                        context, IntegerArgumentType.getInteger(context, "seconds"))))));
    }

    private static VanadiumServer server() {
        return Objects.requireNonNull(VanadiumServer.instance(), "a command needs a running server");
    }

    /** Lists every option from the config class, so new options appear without command changes. */
    private static int status(CommandContext<CommandSourceStack> context) {
        VanadiumConfig config = Vanadium.config();
        String version = FabricLoader.getInstance().getModContainer("vanadium")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString())
                .orElse("?");
        MutableComponent message = Component.literal("Vanadium " + version + " — ").append(config.enabled
                ? Component.literal("enabled").withStyle(ChatFormatting.GREEN)
                : Component.literal("disabled").withStyle(ChatFormatting.RED));
        for (ConfigOption option : ConfigOption.ALL) {
            if (!option.name().equals("enabled")) {
                message.append("\n  " + option.name() + ": ").append(switch (option.name()) {
                    case "workers" -> describeWorkers(config);
                    case "isolation" -> Component.literal(config.isolation + " chunks");
                    default -> describe(option.get(config));
                });
            }
        }
        return show(context, message);
    }

    /** The count only changes with a restart. */
    private static Component describeWorkers(VanadiumConfig config) {
        int resolved = WorkerCount.resolve(config.workers);
        int active = server().scheduler().workerCount();
        MutableComponent text = Component.literal(
                active + " active (config " + config.workers + " → " + resolved + ")");
        if (resolved != active) {
            text.append(Component.literal(" restart pending").withStyle(ChatFormatting.YELLOW));
        }
        return text;
    }

    private static Component describe(Object value) {
        return switch (value) {
            case Boolean on -> on
                    ? Component.literal("on").withStyle(ChatFormatting.GREEN)
                    : Component.literal("off").withStyle(ChatFormatting.RED);
            case List<?> list when list.isEmpty() -> Component.literal("none");
            case List<?> list -> Component.literal(
                    list.stream().map(Object::toString).collect(Collectors.joining(", ")));
            default -> Component.literal(value.toString());
        };
    }

    private static int reload(CommandContext<CommandSourceStack> context) {
        VanadiumConfig config;
        try {
            config = ConfigFile.load(ConfigFile.path());
        } catch (Exception e) {
            Vanadium.LOGGER.warn("Config reload failed; the active options were retained", e);
            return fail(context, "config reload failed — check the file and server log; active values were retained");
        }

        Vanadium.setConfig(config);
        return confirm(context, "config reloaded from disk");
    }

    private static CompletableFuture<Suggestions> suggestValues(CommandContext<CommandSourceStack> context,
                                                                SuggestionsBuilder builder) {
        ConfigOption option = ConfigOption.LIVE.get(StringArgumentType.getString(context, "option"));
        return option != null
                ? SharedSuggestionProvider.suggest(option.choices(), builder) : builder.buildFuture();
    }

    /** Runtime-only change for A/B comparisons; {@code /vanadium reload} restores the file's values. */
    private static int set(CommandContext<CommandSourceStack> context) {
        String name = StringArgumentType.getString(context, "option");
        ConfigOption option = ConfigOption.LIVE.get(name);
        if (option == null) {
            return fail(context, "unknown option '" + name + "'; live options: "
                    + String.join(", ", ConfigOption.LIVE.keySet()));
        }

        VanadiumConfig config = Vanadium.config();
        try {
            option.change(config, StringArgumentType.getString(context, "value"));
        } catch (IllegalArgumentException e) {
            return fail(context, e.getMessage());
        }
        return confirm(context, name + " = " + describe(option.get(config)).getString()
                + " (not saved; /vanadium reload restores the config file)");
    }

    private static int benchmark(CommandContext<CommandSourceStack> context, int seconds) {
        if (!server().benchmark().start(context.getSource(), seconds)) {
            return fail(context, "a benchmark (or /tick sprint) is already running");
        }
        return confirm(context, "benchmark started — TPS unlocked for the next " + seconds + "s");
    }

    private static int profile(CommandContext<CommandSourceStack> context, int seconds) {
        if (!server().profiler().start(context.getSource(), seconds)) {
            return fail(context, "a profile is already running");
        }
        return confirm(context, "profiling for " + seconds + "s · tick rate unchanged");
    }

    private static int stopProfile(CommandContext<CommandSourceStack> context) {
        return server().profiler().stop() ? Command.SINGLE_SUCCESS : fail(context, "no profile is running");
    }

    private static int show(CommandContext<CommandSourceStack> context, Component message) {
        context.getSource().sendSuccess(() -> message, false);
        return Command.SINGLE_SUCCESS;
    }

    /** Tells the other operators too. */
    private static int confirm(CommandContext<CommandSourceStack> context, String text) {
        context.getSource().sendSuccess(() -> Component.literal("Vanadium: " + text), true);
        return Command.SINGLE_SUCCESS;
    }

    private static int fail(CommandContext<CommandSourceStack> context, String text) {
        context.getSource().sendFailure(Component.literal("Vanadium: " + text));
        return FAILURE;
    }
}
