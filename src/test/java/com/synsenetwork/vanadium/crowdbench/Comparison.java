package com.synsenetwork.vanadium.crowdbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.ConfigOption;
import com.synsenetwork.vanadium.live.LiveServer;
import net.minecraft.server.MinecraftServer;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two ways to run one server, some options as they are and changed, in alternating windows. Windows pair up as A B,
 * B A: both of a pair saw nearly the same crowd and the same load on the machine, so their difference tells the ways
 * apart when the figures themselves wander.
 */
final class Comparison {
    /** Student's t for 95 %, by degrees of freedom from 1 up; more than ten are taken for ten. */
    private static final double[] QUANTILES = {12.71, 4.30, 3.18, 2.78, 2.57, 2.45, 2.36, 2.31, 2.26, 2.23};

    private static final List<String> FIGURES = List.of("tick_mean_ms", "cpu_per_tick_ms", "server_cpu_ms",
            "worker_cpu_ms", "network_cpu_ms", "client_packets");

    /** Reported per tick; the others are per tick already. */
    private static final Set<String> TOTALS =
            Set.of("server_cpu_ms", "worker_cpu_ms", "network_cpu_ms", "client_packets");

    /** A live option with its value in either arm. */
    private record Option(String name, String usual, String changed) {
    }

    private final MinecraftServer server;
    private final List<Option> options = new ArrayList<>();

    /** Per figure, the windows' values in window order. */
    private final Map<String, List<Double>> figures = new LinkedHashMap<>();

    /** Whether the options are changed at the moment. */
    private boolean changed;

    /** @param options what to change, as {@code key=value,key=value} */
    Comparison(MinecraftServer server, String options) {
        this.server = server;
        for (String entry : options.split(",", -1)) {
            String[] sides = entry.strip().split("\\s*=\\s*", -1);
            ConfigOption option = ConfigOption.LIVE.get(sides[0]);
            check(option != null, "no live option '" + sides[0] + "'");
            this.options.add(new Option(sides[0], option.get(Vanadium.config()).toString(), sides[1]));
        }
        for (String figure : FIGURES) {
            this.figures.put(figure, new ArrayList<>());
        }
    }

    /** Whether a window runs with the options changed: A B B A A B B A. */
    boolean isChanged(int window) {
        return (window + 1) / 2 % 2 == 1;
    }

    void setChanged(boolean changed) {
        if (changed == this.changed) {
            return;
        }

        this.changed = changed;
        for (Option option : this.options) {
            LiveServer.runCommand(this.server,
                    "vanadium set " + option.name() + " " + (changed ? option.changed() : option.usual()));
        }
    }

    /** @param row the window's, by column */
    void add(int window, Map<String, @Nullable Number> row) {
        Number ticks = row.get("ticks");
        check(ticks != null, "a window without ticks");
        for (Map.Entry<String, List<Double>> figure : this.figures.entrySet()) {
            List<Double> values = figure.getValue();
            check(values.size() == window, "window " + window + " is missing");
            Number value = row.get(figure.getKey());
            check(value != null, "no " + figure.getKey());
            double divisor = TOTALS.contains(figure.getKey()) ? ticks.doubleValue() : 1;
            values.add(value.doubleValue() / divisor);
        }
    }

    /** What the pairs of windows say about each figure; it prints that as well. */
    JsonObject report() {
        JsonObject report = new JsonObject();
        for (Map.Entry<String, List<Double>> figure : this.figures.entrySet()) {
            report.add(figure.getKey(), this.report(figure.getKey(), figure.getValue()));
        }
        return report;
    }

    /**
     * The figure's mean in either arm, and the changed arm's difference in percent with half its 95 % confidence
     * interval over the pairs.
     */
    private JsonObject report(String figure, List<Double> values) {
        int pairs = values.size() / 2;
        double usualSum = 0;
        double changedSum = 0;
        for (int window = 0; window < values.size(); window++) {
            if (this.isChanged(window)) {
                changedSum += values.get(window);
            } else {
                usualSum += values.get(window);
            }
        }
        double usual = usualSum / pairs;
        double changed = changedSum / pairs;

        double[] differences = new double[pairs];
        double sum = 0;
        for (int pair = 0; pair < pairs; pair++) {
            double first = values.get(2 * pair);
            double second = values.get(2 * pair + 1);
            double difference = this.isChanged(2 * pair) ? first - second : second - first;
            differences[pair] = 100 * difference / usual;
            sum += differences[pair];
        }
        double mean = sum / pairs;
        double squares = 0;
        for (double difference : differences) {
            squares += (difference - mean) * (difference - mean);
        }
        double error = Math.sqrt(squares / (pairs - 1) / pairs);
        double interval = error * QUANTILES[Math.min(pairs - 2, QUANTILES.length - 1)];

        System.out.println(String.format(Locale.ROOT, "CROWD_BENCH_COMPARE %-18s usual %9.3f changed %9.3f "
                + "difference %+6.1f%% +- %.1f (95%%, %d pairs)", figure, usual, changed, mean, interval, pairs));
        JsonObject json = new JsonObject();
        json.addProperty("usual", usual);
        json.addProperty("changed", changed);
        json.addProperty("differencePercent", mean);
        json.addProperty("interval95Percent", interval);
        return json;
    }
}
