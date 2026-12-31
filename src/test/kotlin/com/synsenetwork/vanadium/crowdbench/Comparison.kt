package com.synsenetwork.vanadium.crowdbench

import com.google.gson.JsonObject
import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.config.LiveOptions
import com.synsenetwork.vanadium.live.runCommand
import java.util.Locale
import kotlin.math.sqrt
import net.minecraft.server.MinecraftServer

/**
 * Two ways to run one server, [options] (`key=value,key=value`) as they are and changed, in alternating windows. Windows
 * pair up as A B, B A: both of a pair saw nearly the same crowd and the same load on the machine, so their difference
 * tells the ways apart when the figures themselves wander.
 */
internal class Comparison(private val server: MinecraftServer, options: String) {
    private class Option(val name: String, val usual: String, val changed: String)

    private val options = options.split(',').map { entry ->
        val (name, changed) = entry.split('=')
        Option(name, checkNotNull(LiveOptions.get(Vanadium.config(), name)) { "no live option '$name'" }.toString(), changed)
    }
    private var changed = false

    /** Per figure, the windows' values in window order. */
    private val figures = FIGURES.associateWith { ArrayList<Double>() }

    /** Whether [window] runs with the options changed: A B B A A B B A. */
    fun changes(window: Int): Boolean = (window + 1) / 2 % 2 == 1

    fun change(changed: Boolean) {
        if (changed == this.changed) return
        this.changed = changed
        for (option in options) server.runCommand("vanadium set ${option.name} ${if (changed) option.changed else option.usual}")
    }

    fun add(window: Int, row: Map<String, Number?>) {
        val ticks = checkNotNull(row["ticks"]) { "a window without ticks" }.toDouble()
        for ((figure, values) in figures) {
            check(values.size == window) { "window $window is missing" }
            val value = checkNotNull(row[figure]) { "no $figure" }.toDouble()
            values.add(if (figure in TOTALS) value / ticks else value)
        }
    }

    /** Each figure's mean in either arm, and the changed arm's difference in percent with half its 95 % confidence interval over the pairs. */
    fun report(): JsonObject = JsonObject().apply {
        for ((figure, values) in figures) {
            val usual = values.filterIndexed { window, _ -> !changes(window) }.average()
            val changed = values.filterIndexed { window, _ -> changes(window) }.average()
            val differences = values.chunked(2).mapIndexed { pair, (first, second) ->
                val difference = if (changes(2 * pair)) first - second else second - first
                100 * difference / usual
            }
            val mean = differences.average()
            val error = sqrt(differences.sumOf { (it - mean) * (it - mean) } / (differences.size - 1) / differences.size)
            val interval = error * QUANTILES[minOf(differences.size - 2, QUANTILES.size - 1)]
            add(figure, JsonObject().apply {
                addProperty("usual", usual)
                addProperty("changed", changed)
                addProperty("differencePercent", mean)
                addProperty("interval95Percent", interval)
            })
            println("CROWD_BENCH_COMPARE %-18s usual %9.3f changed %9.3f difference %+6.1f%% +- %.1f (95%%, %d pairs)"
                .format(Locale.ROOT, figure, usual, changed, mean, interval, differences.size))
        }
    }

    private companion object {
        /** Student's t for 95 %, by degrees of freedom from 1 up; more than ten are taken for ten. */
        val QUANTILES = doubleArrayOf(12.71, 4.30, 3.18, 2.78, 2.57, 2.45, 2.36, 2.31, 2.26, 2.23)
        /** Reported per tick; the others are per tick already. */
        val TOTALS = setOf("server_cpu_ms", "worker_cpu_ms", "network_cpu_ms", "client_packets")
        val FIGURES = listOf("tick_mean_ms", "cpu_per_tick_ms", "server_cpu_ms", "worker_cpu_ms", "network_cpu_ms", "client_packets")
    }
}
