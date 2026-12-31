package com.synsenetwork.vanadium.stage;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.WaveHomes;
import com.synsenetwork.vanadium.tick.WorkerPool;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IntSummaryStatistics;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PersistentTickTasksTest {
    /** The ids of the members that a tick ran, in order: the serial ones, then the wave's. */
    private record Ticked(List<Integer> serial, List<Integer> wave) {
    }

    /** As {@link PersistentTickTasks.TickList#participants}. */
    @FunctionalInterface
    private interface ParticipantChoice {
        int choose(int members, double longestNanos);
    }

    /** As {@link PersistentTickTasks.TickList#runWave}. */
    @FunctionalInterface
    private interface WaveRunner {
        void run(List<? extends Runnable> groups, int members, int participants, @Nullable WaveHomes homes);
    }

    /** A member of the tick list. */
    private static final class Item {
        private final int id;
        private final String kind;

        /** How long a tick of it takes, in nanoseconds. */
        private long cost;
        private boolean fixed;
        private boolean changing;
        private boolean urgent;
        private @Nullable Item owner;
        private final List<Item> passengers = new ArrayList<>();

        private Item(int id) {
            this(id, "a", 1_000);
        }

        private Item(int id, String kind, long cost) {
            this.id = id;
            this.kind = kind;
            this.cost = cost;
        }
    }

    /** A tick list whose membership is a concurrent set, like vanilla's map after Vanadium's replacement. */
    private static final class Fixture implements PersistentTickTasks.TickList<Item> {
        private final Set<Item> members = ConcurrentHashMap.newKeySet();

        /** Advanced by each member's {@link Item#cost} as it ticks, so group times are exact. */
        private final AtomicLong clock = new AtomicLong();
        private final PersistentTickTasks<Item> tasks = new PersistentTickTasks<>(this, this.clock::get);
        private Object rulesKey = new Object();
        private int fixedChecks;
        private int changingChecks;

        /** What the next dispatch's {@link #participants} returns; set by {@link #dispatch}. */
        private ParticipantChoice choice;

        /** What the next dispatch's wave does; set by {@link #dispatch}. */
        private WaveRunner runner;

        /** Each group of the last wave, as the member ids it ran; filled by {@link #tick}. */
        private final List<List<Integer>> groups = new ArrayList<>();

        /** Each cell of the last wave's homes, phase by phase, as the ids its groups ran; filled by {@link #tick}. */
        private final List<List<Integer>> cells = new ArrayList<>();

        /** Whether the serial members of the {@link #tick} are done. */
        private boolean inWave;

        @Override
        public int id(Item item) {
            return item.id;
        }

        @Override
        public boolean isMember(Item item) {
            return this.members.contains(item);
        }

        @Override
        public boolean fixedSerial(Item item) {
            this.fixedChecks++;
            return item.fixed;
        }

        @Override
        public boolean changingSerial(Item item) {
            this.changingChecks++;
            return item.changing || item.passengers.stream().anyMatch(rider -> rider.fixed || rider.changing);
        }

        @Override
        public @Nullable Item owner(Item item) {
            return item.owner;
        }

        @Override
        public Object kind(Item item) {
            return item.kind;
        }

        @Override
        public boolean canWait(Item item) {
            return !item.urgent;
        }

        @Override
        public void tick(Item item, Consumer<Item> body) {
            body.accept(item);
        }

        @Override
        public void forEachMember(Consumer<Item> action) {
            this.members.stream().sorted(Comparator.comparingInt(item -> item.id)).forEachOrdered(action);
        }

        @Override
        public int participants(int members, double longestNanos) {
            return this.choice.choose(members, longestNanos);
        }

        @Override
        public void runWave(List<? extends Runnable> groups, int members, int participants, @Nullable WaveHomes homes) {
            this.runner.run(groups, members, participants, homes);
        }

        private void add(Item item) {
            this.members.add(item);
            this.tasks.changed(item);
        }

        private void addAll(List<Item> items) {
            for (Item item : items) {
                this.add(item);
            }
        }

        private void remove(Item item) {
            this.members.remove(item);
            this.tasks.changed(item);
        }

        /** One dispatch with these participants and this wave runner, without homes and without a deadline. */
        private void dispatch(ParticipantChoice participants, Consumer<Item> body, WaveRunner runWave) {
            this.dispatch(participants, 0, PersistentTickTasks.NO_DEADLINE, body, runWave);
        }

        private void dispatch(ParticipantChoice participants, int homes, long deadline, Consumer<Item> body,
                              WaveRunner runWave) {
            this.choice = participants;
            this.runner = runWave;
            this.tasks.dispatch(this.rulesKey, homes, body, deadline);
        }

        /** What every member's tick does. */
        private void spend(Item item) {
            this.clock.addAndGet(item.cost);
        }

        /** One tick with 4 participants. */
        private Ticked tick() {
            return this.tick(4);
        }

        private Ticked tick(int participants) {
            return this.tick(participants, 0);
        }

        private Ticked tick(int participants, int homes) {
            return this.tick(participants, homes, PersistentTickTasks.NO_DEADLINE, null);
        }

        /** One tick that has only this long. */
        private Ticked tickWithin(long nanos, int participants, int homes) {
            return this.tick(participants, homes, this.clock.get() + nanos, null);
        }

        /**
         * One tick: serial items in order, then the wave's groups run in list order on this thread.
         *
         * @param during what else happens in each member's tick
         */
        private Ticked tick(int participants, int homes, long deadline, @Nullable Consumer<Item> during) {
            Ticked ticked = new Ticked(new ArrayList<>(), new ArrayList<>());
            boolean limited = deadline != PersistentTickTasks.NO_DEADLINE;
            this.inWave = false;
            this.groups.clear();
            this.cells.clear();

            this.dispatch((_, _) -> participants, homes, deadline, item -> {
                List<Integer> part = this.inWave ? ticked.wave : ticked.serial;
                part.add(item.id);
                this.spend(item);
                if (during != null) {
                    during.accept(item);
                }
            }, (wave, members, _, layout) -> {
                if (!limited) {
                    assertEquals(homes > 1 && participants >= homes, layout != null);
                }

                this.inWave = true;
                for (Runnable group : wave) {
                    int before = ticked.wave.size();
                    group.run();
                    this.groups.add(List.copyOf(ticked.wave.subList(before, ticked.wave.size())));
                }
                if (!limited) {
                    assertEquals(ticked.wave.size(), members);
                }
                if (layout != null) {
                    assertEquals(homes, layout.homes());
                    this.noteCells(layout);
                }
            });
            return ticked;
        }

        private void noteCells(WaveHomes layout) {
            int end = layout.phases() * layout.homes();
            assertEquals(this.groups.size(), layout.start(end));
            for (int cell = 0; cell < end; cell++) {
                assertTrue(layout.start(cell) <= layout.start(cell + 1), "cells out of order");
                this.cells.add(flattened(this.groups.subList(layout.start(cell), layout.start(cell + 1))));
            }
        }

        /** What a profile says about the last wave. */
        private JsonObject profileOfLastWave() {
            TickProfile profile = new TickProfile();
            this.tasks.recordLastWave(profile, Stage.ENTITY);
            return profile.toJson().getAsJsonObject("stages").getAsJsonObject("ENTITY");
        }
    }

    /** Members 0, 1 and so on, all of one kind. */
    private static List<Item> items(int count) {
        return items(0, count, "a", 1_000);
    }

    private static List<Item> items(int firstId, int count, String kind, long cost) {
        List<Item> items = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            items.add(new Item(firstId + i, kind, cost));
        }
        return items;
    }

    private static List<Item> joined(List<Item> first, List<Item> second) {
        return Stream.concat(first.stream(), second.stream()).toList();
    }

    private static List<Integer> ids(List<Item> items) {
        return items.stream().map(item -> item.id).toList();
    }

    private static List<Integer> flattened(List<List<Integer>> groups) {
        return groups.stream().flatMap(List::stream).toList();
    }

    private static List<Integer> sizes(List<List<Integer>> groups) {
        return groups.stream().map(List::size).toList();
    }

    @Test
    void addsDuringATickStartNextTickAndRemovalsStop() {
        Fixture fixture = new Fixture();
        List<Item> items = items(6);
        fixture.addAll(items.subList(0, 3));
        assertEquals(new Ticked(List.of(), List.of(0, 1, 2)), fixture.tick());

        // Added and removed while the wave runs: the running tick keeps its snapshot.
        Ticked ticked = fixture.tick(4, 0, PersistentTickTasks.NO_DEADLINE, item -> {
            if (item.id == 0) {
                fixture.add(items.get(3));
                fixture.remove(items.get(1));
            }
        });
        assertEquals(List.of(0, 1, 2), ticked.wave);
        assertEquals(new Ticked(List.of(), List.of(0, 2, 3)), fixture.tick());
        assertEquals(3, fixture.tasks.memberCount());
        assertNull(fixture.tasks.isSerial(items.get(1)));

        // Removed then re-added before the next dispatch: the task stays, in place.
        fixture.remove(items.get(0));
        fixture.add(items.get(0));
        fixture.add(items.get(0));
        assertEquals(new Ticked(List.of(), List.of(0, 2, 3)), fixture.tick());
        fixture.remove(items.get(2));
        fixture.add(items.get(4));
        fixture.add(items.get(5));
        assertEquals(new Ticked(List.of(), List.of(0, 3, 4, 5)), fixture.tick());
    }

    @Test
    void anUnchangedListIsNotVisitedAgain() {
        Fixture fixture = new Fixture();
        fixture.addAll(items(1000));
        fixture.tick();
        int fixedChecks = fixture.fixedChecks;
        int changingChecks = fixture.changingChecks;
        List<?> tasks = fixture.tasks.waveTasks();
        List<?> groups = fixture.tasks.waveGroups();
        for (int i = 0; i < 5; i++) {
            assertEquals(1000, fixture.tick().wave.size());
        }
        assertEquals(fixedChecks, fixture.fixedChecks);
        assertEquals(changingChecks, fixture.changingChecks);
        assertEquals(tasks, fixture.tasks.waveTasks(), "tasks were recreated");
        assertEquals(groups, fixture.tasks.waveGroups(), "groups were recreated");
    }

    @Test
    void serialRulesFollowRulesKeyReportsAndPassengers() {
        Fixture fixture = new Fixture();
        List<Item> items = items(5);
        fixture.addAll(items);
        items.get(3).fixed = true;
        assertEquals(new Ticked(List.of(3), List.of(0, 1, 2, 4)), fixture.tick());

        // A fixed rule change without a new key is not noticed; with one, everything is reclassified.
        items.get(3).fixed = false;
        items.get(1).fixed = true;
        assertEquals(new Ticked(List.of(3), List.of(0, 1, 2, 4)), fixture.tick());
        fixture.rulesKey = new Object();
        assertEquals(new Ticked(List.of(1), List.of(0, 2, 3, 4)), fixture.tick());

        // Portal contact, reported: serial from the next dispatch until it no longer holds.
        items.get(2).changing = true;
        fixture.tasks.reclassify(items.get(2));
        assertEquals(new Ticked(List.of(1, 2), List.of(0, 3, 4)), fixture.tick());
        items.get(2).changing = false;
        assertEquals(new Ticked(List.of(1), List.of(0, 2, 3, 4)), fixture.tick());

        // A serial passenger mounting a vehicle that itself rides another: the whole chain is reclassified.
        Item root = items.get(0);
        Item vehicle = items.get(4);
        Item passenger = items.get(1);
        vehicle.owner = root;
        root.passengers.add(vehicle);
        passenger.owner = vehicle;
        vehicle.passengers.add(passenger);
        root.changing = true; // The fixture's rule only looks one level down; the real one recurses.
        fixture.tasks.reclassify(vehicle);
        assertEquals(new Ticked(List.of(0, 1, 4), List.of(2, 3)), fixture.tick());
        assertEquals(true, fixture.tasks.isSerial(root));

        // Dismounting releases both without a report.
        vehicle.passengers.clear();
        passenger.owner = null;
        root.changing = false;
        root.passengers.clear();
        vehicle.owner = null;
        assertEquals(new Ticked(List.of(1), List.of(0, 2, 3, 4)), fixture.tick());
    }

    @Test
    void stopDropsStateAndTheNextDispatchRescans() {
        Fixture fixture = new Fixture();
        List<Item> items = items(4);
        fixture.addAll(items.subList(0, 2));
        fixture.tick();
        fixture.tasks.stop();
        assertEquals(0, fixture.tasks.memberCount());

        // Disabled: changes are not queued, and the rescan finds the list as it is.
        fixture.members.remove(items.get(0));
        fixture.add(items.get(2));
        fixture.members.add(items.get(3));
        assertEquals(new Ticked(List.of(), List.of(1, 2, 3)), fixture.tick());
    }

    /** A respawned player reuses the old one's id: either report order leaves only the new object. */
    @Test
    void aReusedIdKeepsOnlyTheCurrentMember() {
        for (boolean newFirst : new boolean[]{false, true}) {
            Fixture fixture = new Fixture();
            Item old = new Item(1);
            fixture.add(old);
            fixture.add(new Item(2));
            fixture.tick();

            Item respawned = new Item(1);
            fixture.members.remove(old);
            fixture.members.add(respawned);
            fixture.tasks.changed(newFirst ? respawned : old);
            fixture.tasks.changed(newFirst ? old : respawned);
            fixture.tick();
            assertEquals(false, fixture.tasks.isSerial(respawned));
            assertNull(fixture.tasks.isSerial(old));
            assertEquals(2, fixture.tasks.memberCount());
        }
    }

    @Test
    void membersAreNotTrackedBeforeTheFirstDispatch() {
        Fixture fixture = new Fixture();
        Item item = new Item(7);
        fixture.add(item);
        fixture.remove(item);
        fixture.add(item);
        assertEquals(new Ticked(List.of(), List.of(7)), fixture.tick());
        assertEquals(1, fixture.tasks.memberCount());
    }

    @Test
    void concurrentChangesDuringAWaveAreAllApplied() {
        Fixture fixture = new Fixture();
        List<Item> items = items(4000);
        fixture.addAll(items.subList(0, 1000));
        fixture.tick();
        try (WorkerPool pool = new WorkerPool(4)) {
            fixture.dispatch((_, _) -> 5, item -> {
                // Each member adds one new item and removes every other old one, as spawns and deaths do from workers.
                fixture.add(items.get(1000 + item.id));
                if (item.id % 2 == 0) {
                    fixture.remove(item);
                }
            }, (groups, _, _, _) -> pool.runWave(groups));
        }

        List<Integer> expected = IntStream.range(0, 2000).filter(id -> id >= 1000 || id % 2 == 1).boxed().toList();
        assertEquals(expected, fixture.tick().wave.stream().sorted().toList());
        assertEquals(expected.size(), fixture.tasks.memberCount());
    }

    @Test
    void costlierKindsRunFirstEachInMemberOrder() {
        Fixture fixture = new Fixture();
        // Interleaved by kind in member order; "slow" members cost ten times "fast" ones.
        List<Item> items = new ArrayList<>();
        for (int id = 0; id < 40; id++) {
            items.add(id % 4 == 0 ? new Item(id, "slow", 10_000) : new Item(id, "fast", 1_000));
        }
        fixture.addAll(items);
        fixture.tick(); // Both kinds unmeasured: member order, then both measured.
        assertEquals(ids(items), fixture.tick().wave.stream().sorted().toList());

        // Rebuilt (a membership change) with the estimates: slow first.
        Item extra = new Item(40, "fast", 1_000);
        fixture.add(extra);
        items.add(extra);
        List<Integer> wave = fixture.tick().wave;
        assertEquals(List.of("slow", "fast"), kindsInOrder(items, wave));
        List<Item> slow = items.stream().filter(item -> item.kind.equals("slow")).toList();
        List<Item> fast = items.stream().filter(item -> item.kind.equals("fast")).toList();
        assertEquals(ids(slow), wave.subList(0, 10), "slow members keep member order");
        assertEquals(ids(fast), wave.subList(10, wave.size()), "fast members keep member order");
        assertEquals(items.size(), new HashSet<>(wave).size());
    }

    /** The kinds in the order a wave ran them. The items' ids are their places in the list. */
    private static List<String> kindsInOrder(List<Item> items, List<Integer> wave) {
        return wave.stream().map(id -> items.get(id).kind).distinct().toList();
    }

    @Test
    void aKindThatBecomesCostlierMovesAheadWithoutVisitingMembers() {
        Fixture fixture = new Fixture();
        List<Item> first = items(0, 20, "first", 2_000);
        List<Item> second = items(20, 20, "second", 1_000);
        List<Item> items = joined(first, second);
        fixture.addAll(items);
        for (int i = 0; i < 2; i++) {
            fixture.tick();
        }
        assertEquals(List.of("first", "second"), kindsInOrder(items, fixture.tick().wave));

        // Within the margin: no reorder.
        setCost(second, 2_200);
        for (int i = 0; i < 30; i++) {
            fixture.tick();
        }
        assertEquals(List.of("first", "second"), kindsInOrder(items, fixture.tick().wave));

        // Clearly costlier: reordered from the estimates alone, with no membership change or rule check.
        setCost(second, 6_000);
        int fixedChecks = fixture.fixedChecks;
        int changingChecks = fixture.changingChecks;
        List<Integer> wave = fixture.tick().wave;
        for (int i = 0; i < 30 && !kindsInOrder(items, wave).getFirst().equals("second"); i++) {
            wave = fixture.tick().wave;
        }
        assertEquals(List.of("second", "first"), kindsInOrder(items, wave));
        assertEquals(ids(joined(second, first)), wave);
        assertEquals(fixedChecks, fixture.fixedChecks);
        assertEquals(changingChecks, fixture.changingChecks);
    }

    private static void setCost(List<Item> items, long cost) {
        for (Item item : items) {
            item.cost = cost;
        }
    }

    @Test
    void groupsPartitionTheWaveAndCostlyMembersRunAlone() {
        Fixture fixture = new Fixture();
        List<Item> heavy = items(0, 40, "heavy", 400_000);
        List<Item> items = joined(heavy, items(40, 960, "light", 2_000));
        fixture.addAll(items);
        for (int i = 0; i < 3; i++) {
            fixture.tick(25);
        }
        List<Integer> wave = fixture.tick(25).wave;
        assertEquals(new HashSet<>(ids(items)), new HashSet<>(wave));
        assertEquals(items.size(), wave.size(), "a member ran twice");
        assertEquals(wave, flattened(fixture.groups));
        for (List<Integer> group : fixture.groups) {
            assertFalse(group.isEmpty());
            assertEquals(1, kindsInOrder(items, group).size(), "a group mixes kinds");
        }

        // Heavy members (each costlier than a group's share of the wave) run alone and first.
        assertEquals(ids(heavy).stream().map(List::of).toList(), fixture.groups.subList(0, 40));
        // Light ones in about equal groups.
        List<Integer> light = sizes(fixture.groups.subList(40, fixture.groups.size()));
        assertTrue(Collections.max(light) - Collections.min(light) <= 1, "unequal light groups: " + light);
        assertTrue(Collections.max(light) > 1);
        assertTrue(fixture.groups.size() <= 40 + 10 * 25, fixture.groups.size() + " groups");

        // An unchanged list keeps its groups from tick to tick.
        List<List<Integer>> groups = List.copyOf(fixture.groups);
        fixture.tick(25);
        assertEquals(groups, fixture.groups);

        // Fewer participants: larger groups.
        fixture.tick(2);
        assertTrue(fixture.groups.size() < groups.size());
        assertEquals(items.size(), flattened(fixture.groups).size());
    }

    @Test
    void aFailingMemberDoesNotStopTheRestOfItsGroup() {
        Fixture fixture = new Fixture();
        fixture.addAll(items(30));
        fixture.tick(1); // One participant: a few large groups.
        Runnable group = fixture.tasks.waveGroups().getFirst();
        List<Integer> ticked = new ArrayList<>();
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> fixture.dispatch((_, _) -> 1, item -> {
                    ticked.add(item.id);
                    if (item.id == 0 || item.id == 1) {
                        throw new IllegalStateException("member " + item.id);
                    }
                }, (groups, _, _, _) -> groups.getFirst().run()));
        assertEquals("member 0", failure.getMessage());
        assertSame(group, fixture.tasks.waveGroups().getFirst());
        assertEquals(fixture.groups.getFirst(), ticked);
        assertTrue(ticked.size() > 2);
    }

    @Test
    void theLastWaveShapeIsProfiled() {
        Fixture fixture = new Fixture();
        for (int id = 0; id < 12; id++) {
            fixture.add(id == 3 ? new Item(id, "slow", 50_000) : new Item(id, "fast", 1_000));
        }
        for (int i = 0; i < 4; i++) {
            fixture.tick(3);
        }
        JsonObject entity = fixture.profileOfLastWave();
        assertEquals(fixture.groups.size(), entity.get("groups").getAsInt());
        assertEquals(0.05, entity.getAsJsonObject("longestGroup").get("p99Ms").getAsDouble(), 1e-9);
        // The fixture runs every group on the dispatching thread, so none is left when it finishes.
        assertEquals(0.0, entity.get("groupsRunningAtTailStart").getAsDouble());
        // The slow kind runs first, so its member starts with the wave.
        assertEquals(0.0, entity.getAsJsonObject("longestGroupStart").get("p99Ms").getAsDouble());
    }

    @Test
    void kindsLearnTheirMeanAndCostliestMemberAndTheWaveItsLongestGroup() {
        Fixture fixture = new Fixture();
        // Before any wave every kind is assumed to cost the same, so with 4 participants each member is its own group.
        Item costliest = new Item(3, "a", 10_000);
        fixture.addAll(List.of(new Item(0, "a", 1_000), new Item(1, "a", 2_000), new Item(2, "a", 3_000), costliest));
        fixture.addAll(items(4, 2, "b", 500));
        assertEquals(0.0, fixture.tasks.longestNanos(), "nothing measured before the first wave");
        fixture.tick();
        assertTrue(fixture.groups.stream().allMatch(group -> group.size() == 1), fixture.groups.toString());

        // The first wave sets every estimate outright.
        assertLearned(fixture, "a", 4_000, 10_000);
        assertLearned(fixture, "b", 500, 500);
        assertEquals(10_000.0, fixture.tasks.longestNanos());

        // Later waves move kind costs a tenth of the way; the wave's longest group rises a tenth of the way too.
        costliest.cost = 20_000;
        fixture.tick();
        assertTrue(fixture.groups.stream().allMatch(group -> group.size() == 1), fixture.groups.toString());
        assertLearned(fixture, "a", 4_250, 11_000);
        assertLearned(fixture, "b", 500, 500);
        assertEquals(11_000.0, fixture.tasks.longestNanos(), 1e-9);

        // ... and falls half of the way.
        costliest.cost = 1_000;
        fixture.tick();
        assertLearned(fixture, "a", 4_000, 10_200);
        assertEquals(7_000.0, fixture.tasks.longestNanos(), 1e-9);
    }

    private static void assertLearned(Fixture fixture, String kind, double mean, double costliest) {
        PersistentTickTasks.Kind learned = fixture.tasks.learnedKind(kind);
        assertEquals(mean, learned.nanosPerTask(), 1e-9, kind + " mean");
        assertEquals(costliest, learned.longestNanos(), 1e-9, kind + " costliest");
    }

    @Test
    void aGroupOfSeveralMembersCountsItsTimePerMember() {
        Fixture fixture = new Fixture();
        // One participant and a hundred members: the unmeasured wave is cut into ten groups of ten.
        List<Item> items = items(0, 100, "c", 100);
        items.get(15).cost = 1_900;
        fixture.addAll(items);
        fixture.tick(1);
        assertEquals(Collections.nCopies(10, 10), sizes(fixture.groups));
        // The costliest member is not known alone: its group's 2,800 ns over ten members.
        assertLearned(fixture, "c", 118, 280);
        assertEquals(2_800.0, fixture.tasks.longestNanos());
    }

    @Test
    void theLongestGroupStartIsMeasuredFromTheWaveStart() {
        Fixture fixture = new Fixture();
        // One kind, its costliest member last: the longest group starts after the two before it.
        Item serial = new Item(9, "a", 70_000);
        serial.fixed = true;
        fixture.addAll(List.of(new Item(0, "a", 1_000), new Item(1, "a", 1_000), new Item(2, "a", 5_000), serial));
        fixture.tick(4);
        JsonObject entity = fixture.profileOfLastWave();
        assertEquals(List.of(List.of(0), List.of(1), List.of(2)), fixture.groups);
        assertEquals(3, entity.get("groups").getAsInt());
        assertEquals(0.005, entity.getAsJsonObject("longestGroup").get("p99Ms").getAsDouble(), 1e-12);
        // Serial members ran first and are not part of the wave's time.
        assertEquals(0.002, entity.getAsJsonObject("longestGroupStart").get("p99Ms").getAsDouble(), 1e-12);
    }

    @Test
    void groupsStillRunningWhenTheCallerRunsOutAreCountedAtTheTail() {
        Fixture fixture = new Fixture();
        fixture.addAll(items(4));
        fixture.tick();
        assertEquals(0.0, runningAtTheTail(fixture, 4));
        assertEquals(1.0, runningAtTheTail(fixture, 3));
        assertEquals(3.0, runningAtTheTail(fixture, 1));
        // A caller that ran no group waited from the wave's start: every group was still to finish.
        assertEquals(4.0, runningAtTheTail(fixture, 0));
    }

    /** What the profile counts of a wave of four groups, of which the caller runs so many. */
    private static double runningAtTheTail(Fixture fixture, int onCaller) {
        fixture.dispatch((_, _) -> 4, fixture::spend, (groups, _, _, _) -> {
            assertEquals(4, groups.size());
            // The caller runs the first groups; another thread runs the rest after it, so they end after the
            // caller's last.
            groups.subList(0, onCaller).forEach(Runnable::run);
            Threads.runTogether(1, Duration.ofSeconds(10),
                    _ -> groups.subList(onCaller, groups.size()).forEach(Runnable::run));
        });
        return fixture.profileOfLastWave().get("groupsRunningAtTailStart").getAsDouble();
    }

    @Test
    void aKindWithRareLongTicksRunsBeforeACostlierOnAverage() {
        Fixture fixture = new Fixture();
        // "spiky" costs less on average (3,450) than "steady" (5,000), but one member's tick is ten times any other.
        List<Item> steady = items(0, 20, "steady", 5_000);
        List<Item> spiky = items(20, 20, "spiky", 1_000);
        spiky.get(7).cost = 50_000;
        List<Item> items = joined(steady, spiky);
        fixture.addAll(items);
        for (int i = 0; i < 3; i++) {
            fixture.tick();
        }
        List<Integer> wave = fixture.tick().wave;
        assertEquals(List.of("spiky", "steady"), kindsInOrder(items, wave));
        assertEquals(ids(joined(spiky, steady)), wave, "each kind keeps member order");
    }

    @Test
    void theExpectedLongestGroupReachesTheParticipantChoice() {
        Fixture fixture = new Fixture();
        List<Item> items = items(30);
        Item changing = items.get(4);
        changing.cost = 40_000;
        fixture.addAll(items);
        List<Double> seen = new ArrayList<>();
        fixture.tick();
        tickNotingTheLongest(fixture, seen);
        assertEquals(40_000.0, seen.getLast(), "unmeasured until a wave ran; then the longest group");
        for (int i = 0; i < 40; i++) {
            tickNotingTheLongest(fixture, seen);
        }
        assertEquals(40_000.0, seen.getLast(), 1.0);

        // The long member turns cheap: the estimate falls by half a step per wave, so in a few waves.
        changing.cost = 1_000;
        for (int i = 0; i < 8; i++) {
            tickNotingTheLongest(fixture, seen);
        }
        assertTrue(seen.getLast() < 2_000, seen.toString());

        // It rises slowly: one long wave moves it only a tenth of the way.
        changing.cost = 40_000;
        for (int i = 0; i < 2; i++) {
            tickNotingTheLongest(fixture, seen);
        }
        assertTrue(seen.getLast() < 6_000, seen.toString());
    }

    /** One tick of 30 members with 4 participants. Adds the longest group that the choice of these was told. */
    private static void tickNotingTheLongest(Fixture fixture, List<Double> seen) {
        fixture.dispatch((members, longest) -> {
            assertEquals(30, members);
            seen.add(longest);
            return 4;
        }, fixture::spend, (groups, _, participants, _) -> {
            assertEquals(4, participants);
            groups.forEach(Runnable::run);
        });
    }

    @Test
    void groupSizesHoldThroughSmallCostChanges() {
        Fixture fixture = new Fixture();
        List<Item> light = items(50, 500, "light", 1_000);
        fixture.addAll(items(0, 50, "heavy", 20_000));
        fixture.addAll(light);
        for (int i = 0; i < 40; i++) {
            fixture.tick(8);
        }
        List<Integer> sizes = sizes(fixture.groups);

        // Light members 15% costlier: within the margin, the cut stays.
        setCost(light, 1_150);
        for (int i = 0; i < 40; i++) {
            fixture.tick(8);
        }
        assertEquals(sizes, sizes(fixture.groups));

        // Three times costlier: each is a larger share of the wave, so light groups shrink.
        setCost(light, 3_000);
        for (int i = 0; i < 40; i++) {
            fixture.tick(8);
        }
        List<Integer> now = sizes(fixture.groups);
        assertTrue(largestOfTheLastTen(now) < largestOfTheLastTen(sizes), sizes + " -> " + now);
        assertEquals(550, flattened(fixture.groups).size());
    }

    private static int largestOfTheLastTen(List<Integer> sizes) {
        return Collections.max(sizes.subList(sizes.size() - 10, sizes.size()));
    }

    @Test
    void homesAreEqualSlicesOfEachKindInWaveOrder() {
        Fixture fixture = new Fixture();
        List<Item> heavy = items(0, 7, "heavy", 20_000);
        List<Item> light = items(100, 40, "light", 1_000);
        List<Item> items = joined(heavy, light);
        fixture.addAll(items);
        for (int i = 0; i < 3; i++) {
            fixture.tick(3, 3);
        }
        // Kinds still run costliest first, each in member order.
        assertEquals(ids(items), fixture.tick(3, 3).wave);
        assertEquals(ids(items), flattened(fixture.groups));

        // Phase = kind, home = a third of the kind: 7 heavy members as 2/2/3, 40 light ones as 13/13/14.
        List<List<Integer>> cells = List.copyOf(fixture.cells);
        assertEquals(List.of(List.of(0, 1), List.of(2, 3), List.of(4, 5, 6)), cells.subList(0, 3));
        assertEquals(List.of(13, 13, 14), sizes(cells.subList(3, 6)));
        assertEquals(ids(light), flattened(cells.subList(3, 6)));

        // An unchanged list keeps its cells from tick to tick.
        fixture.tick(3, 3);
        assertEquals(cells, fixture.cells);

        // Fewer participants than homes (a wave bounded by its longest group): no homes, until all take part again.
        fixture.tick(2, 3);
        assertTrue(fixture.cells.isEmpty());
        fixture.tick(3, 3);
        assertEquals(cells, fixture.cells);

        // Without homes, no layout and no slicing.
        fixture.tick(3);
        assertTrue(fixture.cells.isEmpty());
        assertEquals(ids(items), flattened(fixture.groups));
    }

    @Test
    void groupsOfUnequalSizeKeepTheirCut() {
        Fixture fixture = new Fixture();
        // 151 members, three participants: groups of about 5 (a thirtieth of the wave), cut within slices of 50, 50
        // and 51.
        fixture.addAll(items(151));
        fixture.tick(3, 3);
        List<Double> seen = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            fixture.dispatch((_, longest) -> {
                seen.add(longest);
                return 3;
            }, 3, PersistentTickTasks.NO_DEADLINE, fixture::spend, (groups, _, _, homes) -> {
                assertEquals(3, homes.homes());
                groups.forEach(Runnable::run);
            });
        }
        fixture.tick(3, 3);
        List<Integer> sizes = new ArrayList<>(Collections.nCopies(27, 5));
        sizes.addAll(Collections.nCopies(4, 4));
        assertEquals(sizes, sizes(fixture.groups));
        assertEquals(5_000.0, seen.getLast(), "the longest group's time");

        List<?> groups = fixture.tasks.waveGroups();
        for (int i = 0; i < 3; i++) {
            fixture.tick(3, 3);
        }
        assertEquals(groups, fixture.tasks.waveGroups(), "equal cost per member: no new cut");
    }

    /** Ten ticks' worth of work in every tick's time: the members take turns, each as often as the others. */
    @Test
    void membersWithoutTimeWaitAndGoFirstNextTime() {
        Fixture fixture = new Fixture();
        List<Item> items = items(0, 100, "a", 100_000);
        fixture.addAll(items);
        for (int i = 0; i < 2; i++) {
            fixture.tick(1);
        }
        int[] ticked = new int[items.size()];
        int next = 0;
        for (int round = 0; round < 50; round++) {
            List<Integer> wave = fixture.tickWithin(1_000_000, 1, 0).wave;
            // Groups are cut for the time there is, so the last one overruns it by little.
            assertTrue(wave.size() >= 10 && wave.size() <= 12, "round " + round + " ran " + wave.size());
            assertEquals(inTurn(items, next, wave.size()), wave, "round " + round);
            next = (next + wave.size()) % items.size();
            for (int id : wave) {
                ticked[id]++;
            }
        }
        IntSummaryStatistics ticks = IntStream.of(ticked).summaryStatistics();
        assertTrue(ticks.getMax() - ticks.getMin() <= 1, Arrays.toString(ticked));
        assertEquals(50L * items.size() - ticks.getSum(), fixture.tasks.waited());

        // With time again: those that waited first, then the usual order.
        assertEquals(inTurn(items, next, items.size()), fixture.tick(1).wave);
        assertEquals(ids(items), fixture.tick(1).wave);
    }

    /** The ids of so many items from this one on; after the last comes the first again. */
    private static List<Integer> inTurn(List<Item> items, int first, int count) {
        return IntStream.range(first, first + count).mapToObj(i -> items.get(i % items.size()).id).toList();
    }

    @Test
    void membersThatCannotWaitTickAfterTheDeadline() {
        Fixture fixture = new Fixture();
        List<Item> items = items(0, 60, "a", 100_000);
        List<Integer> urgent = List.of(7, 27, 47);
        for (int id : urgent) {
            items.get(id).urgent = true;
        }
        fixture.addAll(items);
        for (int i = 0; i < 2; i++) {
            fixture.tick(1);
        }
        int[] ticked = new int[items.size()];
        for (int i = 0; i < 30; i++) {
            List<Integer> wave = fixture.tickWithin(1_000_000, 1, 0).wave;
            assertEquals(new HashSet<>(wave).size(), wave.size(), "a member ticked twice");
            assertTrue(wave.containsAll(urgent), wave.toString());
            assertTrue(wave.size() < 16, wave.toString());
            for (int id : wave) {
                ticked[id]++;
            }
        }
        IntSummaryStatistics others = items.stream().filter(item -> !item.urgent).mapToInt(item -> ticked[item.id])
                .summaryStatistics();
        assertTrue(others.getMin() >= 3 && others.getMax() - others.getMin() <= 1, Arrays.toString(ticked));
    }

    @Test
    void serialMembersGetHalfOfTheTimeAndTakeTurnsToo() {
        Fixture fixture = new Fixture();
        List<Item> serial = items(0, 10, "bomb", 400_000);
        for (Item item : serial) {
            item.fixed = true;
        }
        fixture.addAll(serial);
        fixture.addAll(items(100, 10, "mob", 100_000));
        serial.getLast().urgent = true;
        fixture.tick(1);

        // Of 2 ms: serial members begin until 1 ms is over (at 0, 0.4 and 0.8), the urgent one always runs.
        assertEquals(List.of(0, 1, 2, 9), fixture.tickWithin(2_000_000, 1, 0).serial);
        assertEquals(List.of(3, 4, 5, 9), fixture.tickWithin(2_000_000, 1, 0).serial);
        Ticked ticked = fixture.tickWithin(2_000_000, 1, 0);
        assertEquals(List.of(6, 7, 8, 9), ticked.serial);
        assertFalse(ticked.wave.isEmpty(), "serial members left the wave no time");
        assertEquals(new HashSet<>(ids(serial)), new HashSet<>(fixture.tick(1).serial));
    }

    /** What did not tick says nothing about a kind's cost, and a wave that begins with it has no homes. */
    @Test
    void waitingMembersTeachNothing() {
        Fixture fixture = new Fixture();
        fixture.addAll(items(0, 40, "a", 100_000));
        for (int i = 0; i < 3; i++) {
            fixture.tick(2, 2);
        }
        assertEquals(2, fixture.cells.size());
        for (int i = 0; i < 5; i++) {
            fixture.tickWithin(1_000_000, 2, 2);
        }
        assertEquals(100_000.0, fixture.tasks.learnedKind("a").nanosPerTask(), 1e-6);
        assertTrue(fixture.cells.isEmpty());
        fixture.tickWithin(100_000_000, 2, 2);
        assertTrue(fixture.cells.isEmpty(), "the first wave with time begins with those that waited");
        fixture.tickWithin(100_000_000, 2, 2);
        assertEquals(2, fixture.cells.size(), "homes return with the next");
    }
}
