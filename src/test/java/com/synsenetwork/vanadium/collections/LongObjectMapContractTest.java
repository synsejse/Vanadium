package com.synsenetwork.vanadium.collections;

import it.unimi.dsi.fastutil.longs.Long2ObjectFunction;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.LongFunction;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

/**
 * The single-key and view contract shared by the {@link Long2ObjectMap} adapters, checked against fastutil's own
 * {@link Long2ObjectOpenHashMap}: one script of operations runs on each map and must give the same result at every
 * step. Behaviour particular to one adapter (atomicity, the concrete subtype's extra methods) stays in
 * {@link ConcurrentMapsTest}.
 */
final class LongObjectMapContractTest {
    /** Negative, zero, packed-position-looking and extreme keys. */
    private static final long[] KEYS = {-5L, 0L, 1L << 40, 0x1_0000_0001L * -2048, Long.MIN_VALUE, Long.MAX_VALUE};
    private static final long ABSENT = 123_456_789L;

    /** A partial function defined nowhere: {@code computeIfAbsent} leaves the map unchanged. */
    private static final Long2ObjectFunction<String> UNDEFINED = new Long2ObjectFunction<>() {
        @Override
        public String get(long key) {
            return fail("undefined key mapped");
        }

        @Override
        public boolean containsKey(long key) {
            return false;
        }
    };

    /** What an operation of the script is, and what the map answered. */
    private record Step(String what, @Nullable Object result) {
    }

    @Test
    void adaptersAnswerLikeFastutil() {
        assertAnswersLikeFastutil("ConcurrentLongObjectMap", new ConcurrentLongObjectMap<>());
        assertAnswersLikeFastutil("CopyOnWriteLongObjectOpenHashMap", new CopyOnWriteLongObjectOpenHashMap<>());

        // A clone shares every shard with its source, so each first write per shard copies it.
        CopyOnWriteLongObjectOpenHashMap<String> source = new CopyOnWriteLongObjectOpenHashMap<>();
        for (long key : KEYS) {
            source.put(key, "source");
        }
        for (long key : KEYS) {
            source.remove(key);
        }
        assertAnswersLikeFastutil("CopyOnWriteLongObjectOpenHashMap clone", source.clone());
    }

    private static void assertAnswersLikeFastutil(String name, Long2ObjectMap<String> map) {
        List<Step> expected = script(new Long2ObjectOpenHashMap<>());
        List<Step> actual = script(map);
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), i < actual.size() ? actual.get(i) : null, name + ", step " + (i + 1));
        }
        assertEquals(expected.size(), actual.size(), name + ": steps");
    }

    private static List<Step> script(Long2ObjectMap<String> map) {
        List<Step> steps = new ArrayList<>();
        for (long key : KEYS) {
            steps.add(new Step("put(" + key + ") absent", map.put(key, "a" + key)));
            steps.add(new Step("put(" + key + ") present", map.put(key, "b" + key)));
            steps.add(new Step("get(" + key + ")", map.get(key)));
            steps.add(new Step("containsKey(" + key + ")", map.containsKey(key)));
        }

        steps.add(new Step("containsValue present", map.containsValue("b0")));
        steps.add(new Step("containsValue absent", map.containsValue("a0")));
        addViews(steps, map);

        steps.add(new Step("get absent", map.get(ABSENT)));
        steps.add(new Step("containsKey absent", map.containsKey(ABSENT)));
        steps.add(new Step("getOrDefault present", map.getOrDefault(0L, "x")));
        steps.add(new Step("getOrDefault absent", map.getOrDefault(ABSENT, "x")));
        steps.add(new Step("remove(key, wrong value)", map.remove(-5L, "a-5")));
        steps.add(new Step("remove(key, value)", map.remove(-5L, "b-5")));
        steps.add(new Step("remove present", map.remove(0L)));
        steps.add(new Step("remove absent", map.remove(0L)));

        steps.add(new Step("putIfAbsent absent", map.putIfAbsent(0L, "p0")));
        steps.add(new Step("putIfAbsent present", map.putIfAbsent(0L, "q0")));
        steps.add(new Step("computeIfAbsent absent",
                map.computeIfAbsent(-5L, (LongFunction<String>) key -> "c" + key)));
        steps.add(new Step("computeIfAbsent present",
                map.computeIfAbsent(-5L, (LongFunction<String>) _ -> fail("ran for a present key"))));
        steps.add(new Step("computeIfAbsent partial, undefined", map.computeIfAbsent(ABSENT, UNDEFINED)));
        steps.add(new Step("computeIfPresent present",
                map.computeIfPresent(-5L, (key, value) -> value + "/" + key)));
        steps.add(new Step("computeIfPresent absent",
                map.computeIfPresent(ABSENT, (_, _) -> fail("ran for an absent key"))));
        steps.add(new Step("computeIfPresent to null", map.computeIfPresent(-5L, (_, _) -> null)));

        steps.add(new Step("compute absent to value", map.compute(7L, (key, value) -> "n" + key + value)));
        steps.add(new Step("compute present to value", map.compute(7L, (key, value) -> value + "/" + key)));
        steps.add(new Step("compute present to null", map.compute(7L, (_, _) -> null)));
        steps.add(new Step("merge absent", map.merge(8L, "m", (_, _) -> fail("merged with an absent key"))));
        steps.add(new Step("merge present", map.merge(8L, "n", (old, added) -> old + added)));
        steps.add(new Step("merge to null", map.merge(8L, "o", (_, _) -> null)));

        steps.add(new Step("replace present", map.replace(0L, "r0")));
        steps.add(new Step("replace absent", map.replace(ABSENT, "r")));
        addViews(steps, map);

        for (Long2ObjectMap.Entry<String> entry : map.long2ObjectEntrySet()) {
            entry.setValue("w" + entry.getLongKey());
        }
        steps.add(new Step("entry setValue writes through", Arrays.stream(KEYS).mapToObj(map::get).toList()));
        ObjectIterator<Long2ObjectMap.Entry<String>> iterator = map.long2ObjectEntrySet().iterator();
        long removed = iterator.next().getLongKey();
        iterator.remove();
        steps.add(new Step("iterator remove writes through", List.of(map.containsKey(removed), map.size())));
        map.clear();
        addViews(steps, map);

        map.defaultReturnValue("missing");
        steps.add(new Step("default get", map.get(ABSENT)));
        steps.add(new Step("default put", map.put(1L, "v")));
        steps.add(new Step("default remove", map.remove(ABSENT)));
        steps.add(new Step("default putIfAbsent", map.putIfAbsent(2L, "v")));
        steps.add(new Step("default computeIfPresent absent",
                map.computeIfPresent(ABSENT, (_, _) -> fail("ran for an absent key"))));
        steps.add(new Step("default compute to null", map.compute(ABSENT, (_, _) -> null)));
        steps.add(new Step("default computeIfPresent to null", map.computeIfPresent(1L, (_, _) -> null)));
        steps.add(new Step("default merge to null", map.merge(2L, "x", (_, _) -> null)));
        steps.add(new Step("default replace absent", map.replace(ABSENT, "r")));
        addViews(steps, map);
        return steps;
    }

    /** What the map's views hold, sorted, since iteration order is not part of the contract. */
    private static void addViews(List<Step> steps, Long2ObjectMap<String> map) {
        steps.add(new Step("size", map.size()));
        steps.add(new Step("isEmpty", map.isEmpty()));
        steps.add(new Step("keys", Arrays.stream(map.keySet().toLongArray()).sorted().boxed().toList()));
        steps.add(new Step("keys contain", Arrays.stream(KEYS).mapToObj(map.keySet()::contains).toList()));
        steps.add(new Step("values", map.values().stream().sorted().toList()));
        steps.add(new Step("entries", map.long2ObjectEntrySet().stream()
                .map(entry -> entry.getLongKey() + "=" + entry.getValue()).sorted().toList()));
    }
}
