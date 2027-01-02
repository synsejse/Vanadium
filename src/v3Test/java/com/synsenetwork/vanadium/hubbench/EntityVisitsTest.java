package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With a clock that only the test moves, and numbers in place of Minecraft's registry. */
final class EntityVisitsTest {
    private static final int PIG = 0;
    private static final int COW = 1;
    private static final int BOAT = 2;
    private static final int TYPES = 3;

    private static final long SEED = 42;

    /** Enough for a few thousand samples. */
    private static final int MANY = 64_000;

    private long now;
    private final EntityVisits visits = new EntityVisits(TYPES, () -> this.now, SEED);

    private void visit(int type, long nanos) {
        this.visits.begin(type);
        this.now += nanos;
        this.visits.end();
    }

    private void visit(int type, boolean simulated, long nanos) {
        this.visits.begin(type);
        this.visits.noteAnswer(simulated);
        this.now += nanos;
        this.visits.end();
    }

    private JsonObject report() {
        return this.visits.report(type -> List.of("pig", "cow", "boat").get(type));
    }

    private JsonObject type(String name) {
        return this.report().getAsJsonObject("types").getAsJsonObject(name);
    }

    private static long samples(JsonObject type) {
        return type.getAsJsonObject("sampled").get("count").getAsLong();
    }

    /** Every visit counts, also the one that neither v3 nor its fallback was asked about. */
    @Test
    void countsEachVisitAndWhoTickedIt() {
        for (boolean simulated : new boolean[]{true, true, false}) {
            this.visits.begin(PIG);
            this.visits.noteAnswer(simulated);
            this.visits.end();
        }
        this.visit(PIG, 0);
        this.visits.begin(COW);
        this.visits.noteAnswer(false);
        this.visits.end();

        JsonObject pig = this.type("pig");
        assertEquals(4, pig.get("visits").getAsLong());
        assertEquals(2, pig.get("simulated").getAsLong());
        assertEquals(1, pig.get("fallbacks").getAsLong());
        assertEquals(1, pig.get("neverAsked").getAsLong());
        assertEquals(1, this.type("cow").get("fallbacks").getAsLong());
        assertEquals(5, this.report().get("visits").getAsLong());
        assertFalse(this.report().getAsJsonObject("types").has("boat"), "no boat was visited");
    }

    /** They alternate, so an outcome that stuck to the next visit would mix their durations. */
    @Test
    void estimatesEachOutcomeFromItsOwnVisits() {
        for (int i = 0; i < MANY; i++) {
            this.visit(PIG, true, 100);
            this.visit(PIG, 50);
            this.visit(PIG, false, 300);
            this.visit(PIG, true, 100);
        }

        JsonObject pig = this.type("pig");
        JsonObject byOutcome = pig.getAsJsonObject("byOutcome");
        JsonObject simulated = byOutcome.getAsJsonObject("simulated");
        JsonObject fallbacks = byOutcome.getAsJsonObject("fallbacks");
        JsonObject neverAsked = byOutcome.getAsJsonObject("neverAsked");
        assertEquals(12.8, simulated.get("estimatedMs").getAsDouble());
        assertEquals(19.2, fallbacks.get("estimatedMs").getAsDouble());
        assertEquals(3.2, neverAsked.get("estimatedMs").getAsDouble());
        assertEquals(0.1, simulated.getAsJsonObject("sampled").get("maxMicros").getAsDouble());
        assertEquals(0.3, fallbacks.getAsJsonObject("sampled").get("meanMicros").getAsDouble());
        assertEquals(0.05, neverAsked.getAsJsonObject("sampled").get("maxMicros").getAsDouble());
        assertEquals(samples(pig), samples(simulated) + samples(fallbacks) + samples(neverAsked));
    }

    /** Its visits threw after the answer, so none was timed, while the type has samples of another outcome. */
    @Test
    void anOutcomeWithoutASampleHasNoEstimate() {
        for (int i = 0; i < MANY; i++) {
            this.visits.begin(PIG);
            this.visits.noteAnswer(false);
            this.visit(PIG, true, 100);
        }

        JsonObject pig = this.type("pig");
        assertEquals(MANY, pig.get("fallbacks").getAsLong());
        assertTrue(pig.has("estimatedMs"));

        JsonObject byOutcome = pig.getAsJsonObject("byOutcome");
        assertEquals("{\"sampled\":{\"count\":0}}", byOutcome.getAsJsonObject("fallbacks").toString());
        assertEquals(6.4, byOutcome.getAsJsonObject("simulated").get("estimatedMs").getAsDouble());
        assertFalse(byOutcome.has("neverAsked"), "v3 was asked about every visit");
    }

    /** The list has as many entities as the mean step between samples, which a fixed step would always hit alike. */
    @Test
    void samplesEveryPlaceInTheListAlike() {
        int places = EntityVisits.SAMPLED_ONE_IN;
        EntityVisits list = new EntityVisits(places, () -> this.now, SEED);
        for (int i = 0; i < MANY * places; i++) {
            list.begin(i % places);
            list.end();
        }

        JsonObject types = list.report(Integer::toString).getAsJsonObject("types");
        double expected = (double) MANY / EntityVisits.SAMPLED_ONE_IN;
        for (int place = 0; place < places; place++) {
            assertEquals(expected, samples(types.getAsJsonObject(Integer.toString(place))), expected / 10,
                    "samples of place " + place);
        }
    }

    @Test
    void reportsDurationsBelowAMicrosecond() {
        for (int i = 0; i < MANY; i++) {
            this.visit(PIG, 100);
        }

        JsonObject pig = this.type("pig");
        JsonObject sampled = pig.getAsJsonObject("sampled");
        for (String name : List.of("meanMicros", "p50Micros", "p95Micros", "p99Micros", "maxMicros")) {
            assertEquals(0.1, sampled.get(name).getAsDouble(), name);
        }
        assertEquals(6.4, pig.get("estimatedMs").getAsDouble(), "all visits together");
    }

    @Test
    void theTypeThatTookTheMostTimeComesFirst() {
        for (int i = 0; i < MANY; i++) {
            this.visit(PIG, 100);
            this.visit(COW, 300);
            this.visit(BOAT, 200);
        }

        assertEquals(List.of("cow", "boat", "pig"), List.copyOf(this.report().getAsJsonObject("types").keySet()));
    }

    /** A timed visit of no measurable length is a sample of 0. One that threw is none, and leaves the next alone. */
    @Test
    void aVisitWithoutASampleIsNotOneOfNoTime() {
        for (int i = 0; i < MANY; i++) {
            this.visits.begin(COW);
            this.now += 1_000;
            // It threw, so nothing ends it.
            this.visit(PIG, 0);
        }

        JsonObject cow = this.type("cow");
        assertEquals(MANY, cow.get("visits").getAsLong());
        assertFalse(cow.has("estimatedMs"));
        assertEquals("{\"count\":0}", cow.getAsJsonObject("sampled").toString());

        JsonObject pig = this.type("pig");
        assertTrue(samples(pig) > 0);
        assertEquals(0.0, pig.get("estimatedMs").getAsDouble());
        assertEquals(0.0, pig.getAsJsonObject("sampled").get("maxMicros").getAsDouble());
        assertEquals(List.of("pig", "cow"), List.copyOf(this.report().getAsJsonObject("types").keySet()));
    }
}
