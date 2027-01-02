package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.IntFunction;
import java.util.function.LongSupplier;

/**
 * How often the host came to tick an entity in the measured time, by the entity's type, and how long a random part of
 * these visits took, also apart by who ticked it. A visit is the tick that {@code Level.guardEntityTick} guards: of an
 * entity that rides nothing, with its passengers, whether v3 or Minecraft ticks it.
 *
 * <p>Every visit has the same chance to be timed, whatever came before it. A fixed step through the level's list could
 * meet the same entities in every tick. Nothing is allocated while the server ticks. Server thread.
 */
public final class EntityVisits {
    /** One visit in so many is timed on average. A power of two, so that the draw is a mask. */
    static final int SAMPLED_ONE_IN = 16;

    private final LongSupplier clock;
    private final SplittableRandom random;

    /** By the type's number in the registry. */
    private final long[] visits;
    private final long[] simulated;
    private final long[] fallbacks;

    /** In nanoseconds, by the type's number in the registry. Each timed visit is in one of the three. */
    private final Distribution[] simulatedDurations;
    private final Distribution[] fallbackDurations;
    private final Distribution[] neverAskedDurations;

    /** The visit's that began last. */
    private int type;

    /** Those that its duration belongs to, by what has been answered so far. */
    private Distribution[] durations;

    private boolean timed;
    private long startNanos;

    /**
     * @param types how many numbers the registry has given to types
     * @param clock in nanoseconds, like {@link System#nanoTime}
     */
    EntityVisits(int types, LongSupplier clock, long seed) {
        this.clock = clock;
        this.random = new SplittableRandom(seed);
        this.visits = new long[types];
        this.simulated = new long[types];
        this.fallbacks = new long[types];
        this.simulatedDurations = emptyDistributions(types);
        this.fallbackDurations = emptyDistributions(types);
        this.neverAskedDurations = emptyDistributions(types);
        this.durations = this.neverAskedDurations;
    }

    private static Distribution[] emptyDistributions(int types) {
        Distribution[] distributions = new Distribution[types];
        for (int i = 0; i < types; i++) {
            distributions[i] = new Distribution();
        }
        return distributions;
    }

    /**
     * Before anything is done for the entity. A visit that threw never ends, so it has no duration, and the next one
     * begins as usual.
     *
     * @param type its number in the registry
     */
    public void begin(int type) {
        this.type = type;
        this.durations = this.neverAskedDurations;
        this.visits[type]++;
        this.timed = this.random.nextInt(SAMPLED_ONE_IN) == 0;
        if (this.timed) {
            this.startNanos = this.clock.getAsLong();
        }
    }

    /**
     * What {@code WorldSimulation.tick} answered during this visit. It isn't asked about a traveller that is held at a
     * portal, or in a level that v3 doesn't simulate.
     */
    public void noteAnswer(boolean simulated) {
        if (simulated) {
            this.simulated[this.type]++;
            this.durations = this.simulatedDurations;
        } else {
            this.fallbacks[this.type]++;
            this.durations = this.fallbackDurations;
        }
    }

    public void end() {
        if (this.timed) {
            this.durations[this.type].add(Math.max(0, this.clock.getAsLong() - this.startNanos));
            this.timed = false;
        }
    }

    /**
     * The types that were visited, from the one that took the most time to the least, and last those of which no visit
     * was timed. Those have no {@code estimatedMs} and no quantiles, which is not the same as 0.
     *
     * <p>{@code byOutcome} has the same for each outcome that came, from its own visits and samples alone. Its
     * estimates need not add up to the type's, which takes one mean for all of them.
     *
     * @param names of a type's number in the registry
     */
    JsonObject report(IntFunction<String> names) {
        Distribution[] allDurations = emptyDistributions(this.visits.length);
        List<Integer> visited = new ArrayList<>();
        long total = 0;
        for (int i = 0; i < this.visits.length; i++) {
            if (this.visits[i] > 0) {
                visited.add(i);
                total += this.visits[i];
                allDurations[i].addAll(this.simulatedDurations[i]);
                allDurations[i].addAll(this.fallbackDurations[i]);
                allDurations[i].addAll(this.neverAskedDurations[i]);
            }
        }
        visited.sort(Comparator.<Integer>comparingInt(i -> allDurations[i].count() > 0 ? 0 : 1)
                .thenComparing(Comparator.<Integer>comparingDouble(
                        i -> estimatedNanos(this.visits[i], allDurations[i])).reversed()));

        JsonObject types = new JsonObject();
        for (int i : visited) {
            types.add(names.apply(i), this.reportType(i, allDurations[i]));
        }

        JsonObject json = new JsonObject();
        json.addProperty("sampledOneIn", SAMPLED_ONE_IN);
        json.addProperty("visits", total);
        json.add("types", types);
        return json;
    }

    private JsonObject reportType(int type, Distribution allDurations) {
        long neverAsked = this.visits[type] - this.simulated[type] - this.fallbacks[type];
        JsonObject byOutcome = new JsonObject();
        addOutcome(byOutcome, "simulated", this.simulated[type], this.simulatedDurations[type]);
        addOutcome(byOutcome, "fallbacks", this.fallbacks[type], this.fallbackDurations[type]);
        addOutcome(byOutcome, "neverAsked", neverAsked, this.neverAskedDurations[type]);

        JsonObject json = new JsonObject();
        json.addProperty("visits", this.visits[type]);
        json.addProperty("simulated", this.simulated[type]);
        json.addProperty("fallbacks", this.fallbacks[type]);
        json.addProperty("neverAsked", neverAsked);
        addDurations(json, this.visits[type], allDurations);
        json.add("byOutcome", byOutcome);
        return json;
    }

    private static void addOutcome(JsonObject byOutcome, String name, long visits, Distribution durations) {
        if (visits > 0) {
            JsonObject json = new JsonObject();
            addDurations(json, visits, durations);
            byOutcome.add(name, json);
        }
    }

    private static void addDurations(JsonObject json, long visits, Distribution durations) {
        if (durations.count() > 0) {
            json.addProperty("estimatedMs", Distribution.roundedMillis(estimatedNanos(visits, durations)));
        }
        json.add("sampled", durations.micros());
    }

    /** Of all these visits, as if the others had taken as long as those that were timed. */
    private static double estimatedNanos(long visits, Distribution durations) {
        return durations.mean() * visits;
    }
}
