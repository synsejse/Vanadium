package com.synsenetwork.vanadium.stage

import com.synsenetwork.vanadium.diagnostics.TickProfile
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics
import com.synsenetwork.vanadium.tick.Stage
import com.synsenetwork.vanadium.tick.WaveHomes
import com.synsenetwork.vanadium.tick.WorkerPool
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import java.util.function.LongSupplier
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class PersistentTickTasksTest {
    private class Item(val id: Int, val kind: String = "a", var cost: Long = 1_000) {
        var fixed = false
        var changing = false
        var urgent = false
        var owner: Item? = null
        val passengers = ArrayList<Item>()
    }

    /** A tick list whose membership is a concurrent set, like vanilla's map after Vanadium's replacement. */
    private class Fixture {
        val members: MutableSet<Item> = ConcurrentHashMap.newKeySet()
        var fixedChecks = 0
        var changingChecks = 0

        /** What the next dispatch's [PersistentTickTasks.TickList.participants] returns; set by [dispatch]. */
        var chooseParticipants: (members: Int, longestNanos: Double) -> Int = { _, _ -> 4 }

        /** What the next dispatch's wave does; set by [dispatch]. */
        var waveRunner: (groups: List<Runnable>, members: Int, participants: Int, homes: WaveHomes?) -> Unit = { _, _, _, _ -> }

        val list = object : PersistentTickTasks.TickList<Item> {
            override fun id(item: Item) = item.id
            override fun isMember(item: Item) = item in members
            override fun fixedSerial(item: Item): Boolean {
                fixedChecks++
                return item.fixed
            }
            override fun changingSerial(item: Item): Boolean {
                changingChecks++
                return item.changing || item.passengers.any { it.fixed || it.changing }
            }
            override fun owner(item: Item) = item.owner
            override fun canWait(item: Item) = !item.urgent
            override fun kind(item: Item) = item.kind
            override fun tick(item: Item, body: Consumer<Item>) = body.accept(item)
            override fun forEachMember(action: Consumer<Item>) = members.sortedBy { it.id }.forEach(action::accept)
            override fun participants(members: Int, longestNanos: Double) = chooseParticipants(members, longestNanos)
            override fun runWave(groups: List<Runnable>, members: Int, participants: Int, homes: WaveHomes?) =
                waveRunner(groups, members, participants, homes)
        }

        /** Advanced by each member's [Item.cost] as it ticks, so group times are exact. */
        val clock = AtomicLong()
        val tasks = PersistentTickTasks(list, LongSupplier(clock::get))
        var rulesKey: Any = Any()

        /** One dispatch with these [participants] and this wave runner. */
        fun dispatch(
            participants: (members: Int, longestNanos: Double) -> Int, body: Consumer<Item>, homes: Int = 0,
            deadline: Long = PersistentTickTasks.NO_DEADLINE,
            runWave: (groups: List<Runnable>, members: Int, participants: Int, homes: WaveHomes?) -> Unit,
        ) {
            chooseParticipants = participants
            waveRunner = runWave
            tasks.dispatch(rulesKey, homes, body, deadline)
        }

        fun add(item: Item) {
            members.add(item)
            tasks.changed(item)
        }

        fun remove(item: Item) {
            members.remove(item)
            tasks.changed(item)
        }

        /** Each wave's groups, as the member ids each ran; filled by [tick]. */
        val groups = ArrayList<List<Int>>()

        /** The last wave's homes as (phase, home) to the member ids of that cell's groups; filled by [tick]. */
        val cells = HashMap<Pair<Int, Int>, List<Int>>()

        /**
         * One tick: serial items in order, then the wave's groups run in list order on this thread. With [nanos] the
         * tick has that long.
         */
        fun tick(participants: Int = 4, homes: Int = 0, nanos: Long? = null, during: (Item) -> Unit = {}): Pair<List<Int>, List<Int>> {
            val serial = ArrayList<Int>()
            val wave = ArrayList<Int>()
            var inWave = false
            groups.clear()
            cells.clear()
            dispatch({ _, _ -> participants }, { item ->
                (if (inWave) wave else serial).add(item.id)
                clock.addAndGet(item.cost)
                during(item)
            }, homes, if (nanos == null) PersistentTickTasks.NO_DEADLINE else clock.get() + nanos) { list, units, _, layout ->
                if (nanos == null) assertEquals(homes > 1 && participants >= homes, layout != null)
                inWave = true
                if (layout != null) {
                    assertEquals(homes, layout.homes())
                    assertEquals(list.size, layout.start(layout.phases() * layout.homes()))
                    for (cell in 0 until layout.phases() * layout.homes()) {
                        assertTrue(layout.start(cell) <= layout.start(cell + 1), "cells out of order")
                    }
                }
                for (group in list) {
                    val before = wave.size
                    group.run()
                    groups.add(wave.subList(before, wave.size).toList())
                }
                if (nanos == null) assertEquals(wave.size, units)
                if (layout != null) for (phase in 0 until layout.phases()) for (home in 0 until layout.homes()) {
                    val cell = phase * layout.homes() + home
                    cells[phase to home] = (layout.start(cell) until layout.start(cell + 1)).flatMap { groups[it] }
                }
            }
            return serial to wave
        }
    }

    @Test
    fun addsDuringATickStartNextTickAndRemovalsStop() {
        val f = Fixture()
        val items = List(6) { Item(it) }
        items.take(3).forEach(f::add)
        assertEquals(emptyList<Int>() to listOf(0, 1, 2), f.tick())
        // Added and removed while the wave runs: the running tick keeps its snapshot.
        val (_, wave) = f.tick(during = { item -> if (item.id == 0) { f.add(items[3]); f.remove(items[1]) } })
        assertEquals(listOf(0, 1, 2), wave)
        assertEquals(emptyList<Int>() to listOf(0, 2, 3), f.tick())
        assertEquals(3, f.tasks.memberCount())
        assertNull(f.tasks.isSerial(items[1]))
        // Removed then re-added before the next dispatch: the task stays, in place.
        f.remove(items[0])
        f.add(items[0])
        f.add(items[0])
        assertEquals(emptyList<Int>() to listOf(0, 2, 3), f.tick())
        f.remove(items[2])
        f.add(items[4])
        f.add(items[5])
        assertEquals(emptyList<Int>() to listOf(0, 3, 4, 5), f.tick())
    }

    @Test
    fun anUnchangedListIsNotVisitedAgain() {
        val f = Fixture()
        repeat(1000) { f.add(Item(it)) }
        f.tick()
        val fixed = f.fixedChecks
        val changing = f.changingChecks
        val first = f.tasks.waveTasks().toList()
        val groups = f.tasks.waveGroups().toList()
        repeat(5) { assertEquals(1000, f.tick().second.size) }
        assertEquals(fixed, f.fixedChecks)
        assertEquals(changing, f.changingChecks)
        assertEquals(first, f.tasks.waveTasks(), "tasks were recreated")
        assertEquals(groups, f.tasks.waveGroups(), "groups were recreated")
    }

    @Test
    fun serialRulesFollowRulesKeyReportsAndPassengers() {
        val f = Fixture()
        val items = List(5) { Item(it) }
        items.forEach(f::add)
        items[3].fixed = true
        assertEquals(listOf(3) to listOf(0, 1, 2, 4), f.tick())

        // A fixed rule change without a new key is not noticed; with one, everything is reclassified.
        items[3].fixed = false
        items[1].fixed = true
        assertEquals(listOf(3) to listOf(0, 1, 2, 4), f.tick())
        f.rulesKey = Any()
        assertEquals(listOf(1) to listOf(0, 2, 3, 4), f.tick())

        // Portal contact, reported: serial from the next dispatch until it no longer holds.
        items[2].changing = true
        f.tasks.reclassify(items[2])
        assertEquals(listOf(1, 2) to listOf(0, 3, 4), f.tick())
        items[2].changing = false
        assertEquals(listOf(1) to listOf(0, 2, 3, 4), f.tick())

        // A serial passenger mounting a vehicle that itself rides another: the whole chain is reclassified.
        val (root, vehicle, passenger) = Triple(items[0], items[4], items[1])
        vehicle.owner = root
        root.passengers.add(vehicle)
        passenger.owner = vehicle
        vehicle.passengers.add(passenger)
        root.changing = true // The fixture's rule only looks one level down; the real one recurses.
        f.tasks.reclassify(vehicle)
        assertEquals(listOf(0, 1, 4) to listOf(2, 3), f.tick())
        assertEquals(true, f.tasks.isSerial(root))
        // Dismounting releases both without a report.
        vehicle.passengers.clear()
        passenger.owner = null
        root.changing = false
        root.passengers.clear()
        vehicle.owner = null
        assertEquals(listOf(1) to listOf(0, 2, 3, 4), f.tick())
    }

    @Test
    fun stopDropsStateAndTheNextDispatchRescans() {
        val f = Fixture()
        val items = List(4) { Item(it) }
        items.take(2).forEach(f::add)
        f.tick()
        f.tasks.stop()
        assertEquals(0, f.tasks.memberCount())
        // Disabled: changes are not queued, and the rescan finds the list as it is.
        f.members.remove(items[0])
        f.add(items[2])
        f.members.add(items[3])
        assertEquals(emptyList<Int>() to listOf(1, 2, 3), f.tick())
    }

    /** A respawned player reuses the old one's id: either report order leaves only the new object. */
    @Test
    fun aReusedIdKeepsOnlyTheCurrentMember() {
        for (newFirst in listOf(false, true)) {
            val f = Fixture()
            val old = Item(1)
            f.add(old)
            f.add(Item(2))
            f.tick()
            val respawned = Item(1)
            f.members.remove(old)
            f.members.add(respawned)
            if (newFirst) { f.tasks.changed(respawned); f.tasks.changed(old) } else { f.tasks.changed(old); f.tasks.changed(respawned) }
            f.tick()
            assertEquals(false, f.tasks.isSerial(respawned))
            assertNull(f.tasks.isSerial(old))
            assertEquals(2, f.tasks.memberCount())
        }
    }

    @Test
    fun membersAreNotTrackedBeforeTheFirstDispatch() {
        val f = Fixture()
        val item = Item(7)
        f.add(item)
        f.remove(item)
        f.add(item)
        assertEquals(emptyList<Int>() to listOf(7), f.tick())
        assertEquals(1, f.tasks.memberCount())
    }

    @Test
    fun concurrentChangesDuringAWaveAreAllApplied() {
        val f = Fixture()
        val items = List(4000) { Item(it) }
        items.take(1000).forEach(f::add)
        f.tick()
        WorkerPool(4).use { pool ->
            f.dispatch({ _, _ -> 5 }, { item ->
                // Each member adds one new item and removes every other old one, as spawns and deaths do from workers.
                f.add(items[1000 + item.id])
                if (item.id % 2 == 0) f.remove(item)
            }) { list, _, _, _ -> pool.runWave(list) }
        }
        val (_, wave) = f.tick()
        val expected = (0 until 2000).filter { it >= 1000 || it % 2 == 1 }
        assertEquals(expected, wave.sorted())
        assertEquals(expected.size, f.tasks.memberCount())
    }

    /** Ids of a fixture's items in the order a wave ran them, grouped by kind. */
    private fun kindsInOrder(items: List<Item>, wave: List<Int>): List<String> =
        wave.map { id -> items.first { it.id == id }.kind }.distinct()

    @Test
    fun costlierKindsRunFirstEachInMemberOrder() {
        val f = Fixture()
        // Interleaved by kind in member order; "slow" members cost ten times "fast" ones.
        val items = List(40) { i -> if (i % 4 == 0) Item(i, "slow", 10_000) else Item(i, "fast", 1_000) }
        items.forEach(f::add)
        f.tick() // Both kinds unmeasured: member order, then both measured.
        assertEquals(items.map { it.id }, f.tick().second.sorted())
        // Rebuilt (a membership change) with the estimates: slow first.
        val extra = Item(40, "fast", 1_000)
        f.add(extra)
        val (_, wave) = f.tick()
        val all = items + extra
        assertEquals(listOf("slow", "fast"), kindsInOrder(all, wave))
        assertEquals(all.filter { it.kind == "slow" }.map { it.id }, wave.take(10), "slow members keep member order")
        assertEquals(all.filter { it.kind == "fast" }.map { it.id }, wave.drop(10), "fast members keep member order")
        assertEquals(all.size, wave.toSet().size)
    }

    @Test
    fun aKindThatBecomesCostlierMovesAheadWithoutVisitingMembers() {
        val f = Fixture()
        val first = List(20) { Item(it, "first", 2_000) }
        val second = List(20) { Item(20 + it, "second", 1_000) }
        (first + second).forEach(f::add)
        repeat(2) { f.tick() }
        assertEquals(listOf("first", "second"), kindsInOrder(first + second, f.tick().second))
        // Within the margin: no reorder.
        second.forEach { it.cost = 2_200 }
        repeat(30) { f.tick() }
        assertEquals(listOf("first", "second"), kindsInOrder(first + second, f.tick().second))
        // Clearly costlier: reordered from the estimates alone, with no membership change or rule check.
        second.forEach { it.cost = 6_000 }
        val fixed = f.fixedChecks
        val changing = f.changingChecks
        var wave = f.tick().second
        repeat(30) { if (kindsInOrder(first + second, wave).first() != "second") wave = f.tick().second }
        assertEquals(listOf("second", "first"), kindsInOrder(first + second, wave))
        assertEquals(second.map { it.id } + first.map { it.id }, wave)
        assertEquals(fixed, f.fixedChecks)
        assertEquals(changing, f.changingChecks)
    }

    @Test
    fun groupsPartitionTheWaveAndCostlyMembersRunAlone() {
        val f = Fixture()
        val items = List(1000) { i -> if (i < 40) Item(i, "heavy", 400_000) else Item(i, "light", 2_000) }
        items.forEach(f::add)
        repeat(3) { f.tick(participants = 25) }
        val (_, wave) = f.tick(participants = 25)
        assertEquals(items.map { it.id }.toSet(), wave.toSet())
        assertEquals(items.size, wave.size, "a member ran twice")
        assertEquals(wave, f.groups.flatten())
        for (group in f.groups) {
            assertTrue(group.isNotEmpty())
            assertEquals(1, group.map { id -> items[id].kind }.distinct().size, "a group mixes kinds")
        }
        // Heavy members (each costlier than a group's share of the wave) run alone and first.
        assertEquals(items.take(40).map { listOf(it.id) }, f.groups.take(40))
        // Light ones in about equal groups.
        val light = f.groups.drop(40).map { it.size }
        assertTrue(light.max() - light.min() <= 1, "unequal light groups: $light")
        assertTrue(light.max() > 1)
        assertTrue(f.groups.size <= 40 + 10 * 25, "${f.groups.size} groups")
        // An unchanged list keeps its groups from tick to tick.
        val groups = f.groups.toList()
        f.tick(participants = 25)
        assertEquals(groups, f.groups)
        // Fewer participants: larger groups.
        f.tick(participants = 2)
        assertTrue(f.groups.size < groups.size)
        assertEquals(items.size, f.groups.sumOf { it.size })
    }

    @Test
    fun aFailingMemberDoesNotStopTheRestOfItsGroup() {
        val f = Fixture()
        val items = List(30) { Item(it, "a", 1_000) }
        items.forEach(f::add)
        f.tick(participants = 1) // One participant: a few large groups.
        val group = f.tasks.waveGroups().first()
        val ticked = ArrayList<Int>()
        val failure = assertFailsWith<IllegalStateException> {
            f.dispatch({ _, _ -> 1 }, { item ->
                ticked.add(item.id)
                check(item.id != 0 && item.id != 1) { "member ${item.id}" }
            }) { list, _, _, _ -> list.first().run() }
        }
        assertEquals("member 0", failure.message)
        assertSame(group, f.tasks.waveGroups().first())
        assertEquals(f.groups.first(), ticked)
        assertTrue(ticked.size > 2)
    }

    @Test
    fun theLastWaveShapeIsProfiled() {
        val f = Fixture()
        val items = List(12) { i -> if (i == 3) Item(i, "slow", 50_000) else Item(i, "fast", 1_000) }
        items.forEach(f::add)
        repeat(3) { f.tick(participants = 3) }
        val profile = TickProfile()
        f.tick(participants = 3)
        f.tasks.recordLastWave(profile, Stage.ENTITY)
        val entity = profile.toJson().getAsJsonObject("stages").getAsJsonObject("ENTITY")
        assertEquals(f.groups.size, entity.get("groups").asInt)
        assertEquals(0.05, entity.getAsJsonObject("longestGroup").get("p99Ms").asDouble, 1e-9)
        // The fixture runs every group on the dispatching thread, so none is left when it finishes.
        assertEquals(0.0, entity.get("groupsRunningAtTailStart").asDouble)
        // The slow kind runs first, so its member starts with the wave.
        assertEquals(0.0, entity.getAsJsonObject("longestGroupStart").get("p99Ms").asDouble)
    }

    @Test
    fun kindsLearnTheirMeanAndCostliestMemberAndTheWaveItsLongestGroup() {
        val f = Fixture()
        // Before any wave every kind is assumed to cost the same, so with 4 participants each member is its own group.
        val a = listOf(Item(0, "a", 1_000), Item(1, "a", 2_000), Item(2, "a", 3_000), Item(3, "a", 10_000))
        val b = listOf(Item(4, "b", 500), Item(5, "b", 500))
        (a + b).forEach(f::add)
        assertEquals(0.0, f.tasks.longestNanos(), "nothing measured before the first wave")
        f.tick()
        assertTrue(f.groups.all { it.size == 1 }, "${f.groups}")
        // The first wave sets every estimate outright.
        fun assertLearned(kind: String, mean: Double, costliest: Double) {
            val learned = f.tasks.learnedKind(kind)!!
            assertEquals(mean, learned.nanosPerTask(), 1e-9, "$kind mean")
            assertEquals(costliest, learned.longestNanos(), 1e-9, "$kind costliest")
        }
        assertLearned("a", 4_000.0, 10_000.0)
        assertLearned("b", 500.0, 500.0)
        assertEquals(10_000.0, f.tasks.longestNanos())
        // Later waves move kind costs a tenth of the way; the wave's longest group rises a tenth of the way too.
        a[3].cost = 20_000
        f.tick()
        assertTrue(f.groups.all { it.size == 1 }, "${f.groups}")
        assertLearned("a", 4_250.0, 11_000.0)
        assertLearned("b", 500.0, 500.0)
        assertEquals(11_000.0, f.tasks.longestNanos(), 1e-9)
        // ... and falls half of the way.
        a[3].cost = 1_000
        f.tick()
        assertLearned("a", 4_000.0, 10_200.0)
        assertEquals(7_000.0, f.tasks.longestNanos(), 1e-9)
    }

    @Test
    fun aGroupOfSeveralMembersCountsItsTimePerMember() {
        val f = Fixture()
        // One participant and a hundred members: the unmeasured wave is cut into ten groups of ten.
        val items = List(100) { Item(it, "c", if (it == 15) 1_900 else 100) }
        items.forEach(f::add)
        f.tick(participants = 1)
        assertEquals(List(10) { 10 }, f.groups.map { it.size })
        val learned = f.tasks.learnedKind("c")!!
        assertEquals(118.0, learned.nanosPerTask(), 1e-9)
        // The costliest member is not known alone: its group's 2,800 ns over ten members.
        assertEquals(280.0, learned.longestNanos(), 1e-9)
        assertEquals(2_800.0, f.tasks.longestNanos())
    }

    @Test
    fun theLongestGroupStartIsMeasuredFromTheWaveStart() {
        val f = Fixture()
        // One kind, its costliest member last: the longest group starts after the two before it.
        val serial = Item(9, "a", 70_000).apply { fixed = true }
        listOf(Item(0, "a", 1_000), Item(1, "a", 1_000), Item(2, "a", 5_000), serial).forEach(f::add)
        val profile = TickProfile()
        f.tick(participants = 4)
        f.tasks.recordLastWave(profile, Stage.ENTITY)
        val entity = profile.toJson().getAsJsonObject("stages").getAsJsonObject("ENTITY")
        assertEquals(listOf(listOf(0), listOf(1), listOf(2)), f.groups)
        assertEquals(3, entity.get("groups").asInt)
        assertEquals(0.005, entity.getAsJsonObject("longestGroup").get("p99Ms").asDouble, 1e-12)
        // Serial members ran first and are not part of the wave's time.
        assertEquals(0.002, entity.getAsJsonObject("longestGroupStart").get("p99Ms").asDouble, 1e-12)
    }

    @Test
    fun groupsStillRunningWhenTheCallerRunsOutAreCountedAtTheTail() {
        val f = Fixture()
        listOf(Item(0, "a", 1_000), Item(1, "a", 1_000), Item(2, "a", 1_000), Item(3, "a", 1_000)).forEach(f::add)
        fun wave(onCaller: Int): Double {
            val profile = TickProfile()
            f.dispatch({ _, _ -> 4 }, { f.clock.addAndGet(it.cost) }) { list, _, _, _ ->
                assertEquals(4, list.size)
                // The caller runs the first groups; another thread runs the rest after it, so they end after the caller's last.
                list.take(onCaller).forEach(Runnable::run)
                Thread { list.drop(onCaller).forEach(Runnable::run) }.apply { start(); join() }
            }
            f.tasks.recordLastWave(profile, Stage.ENTITY)
            return profile.toJson().getAsJsonObject("stages").getAsJsonObject("ENTITY").get("groupsRunningAtTailStart").asDouble
        }
        f.tick()
        assertEquals(0.0, wave(4))
        assertEquals(1.0, wave(3))
        assertEquals(3.0, wave(1))
        // A caller that ran no group waited from the wave's start: every group was still to finish.
        assertEquals(4.0, wave(0))
    }

    @Test
    fun aKindWithRareLongTicksRunsBeforeACostlierOnAverage() {
        val f = Fixture()
        // "spiky" costs less on average (3,450) than "steady" (5,000), but one member's tick is ten times any other.
        val steady = List(20) { Item(it, "steady", 5_000) }
        val spiky = List(20) { Item(20 + it, "spiky", if (it == 7) 50_000 else 1_000) }
        (steady + spiky).forEach(f::add)
        repeat(3) { f.tick() }
        val (_, wave) = f.tick()
        assertEquals(listOf("spiky", "steady"), kindsInOrder(steady + spiky, wave))
        assertEquals(spiky.map { it.id } + steady.map { it.id }, wave, "each kind keeps member order")
    }

    @Test
    fun theExpectedLongestGroupReachesTheParticipantChoice() {
        val f = Fixture()
        val items = List(30) { Item(it, "a", if (it == 4) 40_000 else 1_000) }
        items.forEach(f::add)
        val seen = ArrayList<Double>()
        fun tick() {
            f.dispatch({ members, longest ->
                assertEquals(30, members)
                seen.add(longest)
                4
            }, { f.clock.addAndGet(it.cost) }) { list, _, participants, _ ->
                assertEquals(4, participants)
                list.forEach(Runnable::run)
            }
        }
        f.tick()
        tick()
        assertEquals(40_000.0, seen.last(), "unmeasured until a wave ran; then the longest group")
        repeat(40) { tick() }
        assertEquals(40_000.0, seen.last(), 1.0)
        // The long member turns cheap: the estimate falls by half a step per wave, so in a few waves.
        items[4].cost = 1_000
        repeat(8) { tick() }
        assertTrue(seen.last() < 2_000.0, "${seen.takeLast(9)}")
        // It rises slowly: one long wave moves it only a tenth of the way.
        items[4].cost = 40_000
        repeat(2) { tick() }
        assertTrue(seen.last() < 6_000.0, "${seen.takeLast(3)}")
    }

    @Test
    fun groupSizesHoldThroughSmallCostChanges() {
        val f = Fixture()
        val heavy = List(50) { Item(it, "heavy", 20_000) }
        val light = List(500) { Item(50 + it, "light", 1_000) }
        (heavy + light).forEach(f::add)
        repeat(40) { f.tick(participants = 8) }
        val sizes = f.groups.map { it.size }
        // Light members 15% costlier: within the margin, the cut stays.
        light.forEach { it.cost = 1_150 }
        repeat(40) { f.tick(participants = 8) }
        assertEquals(sizes, f.groups.map { it.size })
        // Three times costlier: each is a larger share of the wave, so light groups shrink.
        light.forEach { it.cost = 3_000 }
        repeat(40) { f.tick(participants = 8) }
        val now = f.groups.map { it.size }
        assertTrue(now.drop(now.size - 10).max() < sizes.drop(sizes.size - 10).max(), "$sizes -> $now")
        assertEquals(550, now.sum())
    }

    @Test
    fun homesAreEqualSlicesOfEachKindInWaveOrder() {
        val f = Fixture()
        val heavy = List(7) { Item(it, "heavy", 20_000) }
        val light = List(40) { Item(100 + it, "light", 1_000) }
        (heavy + light).forEach(f::add)
        repeat(3) { f.tick(participants = 3, homes = 3) }
        val (_, wave) = f.tick(participants = 3, homes = 3)
        // Kinds still run costliest first, each in member order.
        assertEquals(heavy.map { it.id } + light.map { it.id }, wave)
        assertEquals(wave, f.groups.flatten())
        // Phase = kind, home = a third of the kind: 7 heavy members as 2/2/3, 40 light ones as 13/13/14.
        assertEquals(listOf(listOf(0, 1), listOf(2, 3), listOf(4, 5, 6)), (0 until 3).map { f.cells[0 to it] })
        assertEquals(listOf(13, 13, 14), (0 until 3).map { f.cells[1 to it]!!.size })
        assertEquals(light.map { it.id }, (0 until 3).flatMap { f.cells[1 to it]!! })
        // An unchanged list keeps its cells from tick to tick.
        val cells = HashMap(f.cells)
        f.tick(participants = 3, homes = 3)
        assertEquals(cells, f.cells)
        // Fewer participants than homes (a wave bounded by its longest group): no homes, until all take part again.
        f.tick(participants = 2, homes = 3)
        assertTrue(f.cells.isEmpty())
        f.tick(participants = 3, homes = 3)
        assertEquals(cells, f.cells)
        // Without homes, no layout and no slicing.
        f.tick(participants = 3)
        assertTrue(f.cells.isEmpty())
        assertEquals(heavy.map { it.id } + light.map { it.id }, f.groups.flatten())
    }

    @Test
    fun groupsOfUnequalSizeKeepTheirCut() {
        val f = Fixture()
        // 151 members, three participants: groups of about 5 (a thirtieth of the wave), cut within slices of 50, 50, 51.
        val items = List(151) { Item(it, "a", 1_000) }
        items.forEach(f::add)
        f.tick(participants = 3, homes = 3)
        val seen = ArrayList<Double>()
        repeat(5) {
            f.dispatch({ _, longest ->
                seen.add(longest)
                3
            }, { f.clock.addAndGet(it.cost) }, homes = 3) { list, _, _, homes ->
                assertEquals(3, homes!!.homes())
                list.forEach(Runnable::run)
            }
        }
        f.tick(participants = 3, homes = 3)
        assertEquals(List(27) { 5 } + List(4) { 4 }, f.groups.map { it.size })
        assertEquals(5_000.0, seen.last(), "the longest group's time")
        val groups = f.tasks.waveGroups().toList()
        repeat(3) { f.tick(participants = 3, homes = 3) }
        assertEquals(groups, f.tasks.waveGroups(), "equal cost per member: no new cut")
    }

    /** Ten ticks' worth of work in every tick's time: the members take turns, each as often as the others. */
    @Test
    fun membersWithoutTimeWaitAndGoFirstNextTime() {
        val f = Fixture()
        val items = List(100) { Item(it, "a", 100_000) }
        items.forEach(f::add)
        repeat(2) { f.tick(participants = 1) }
        val ticked = IntArray(items.size)
        var next = 0
        repeat(50) { round ->
            val (_, wave) = f.tick(participants = 1, nanos = 1_000_000)
            // Groups are cut for the time there is, so the last one overruns it by little.
            assertTrue(wave.size in 10..12, "round $round ran ${wave.size}")
            assertEquals(List(wave.size) { (next + it) % items.size }, wave, "round $round")
            next = (next + wave.size) % items.size
            for (id in wave) ticked[id]++
        }
        assertTrue(ticked.max() - ticked.min() <= 1, "${ticked.toList()}")
        assertEquals(50L * items.size - ticked.sum(), f.tasks.waited())
        // With time again: those that waited first, then the usual order.
        assertEquals(List(items.size) { (next + it) % items.size }, f.tick(participants = 1).second)
        assertEquals(items.map { it.id }, f.tick(participants = 1).second)
    }

    @Test
    fun membersThatCannotWaitTickAfterTheDeadline() {
        val f = Fixture()
        val items = List(60) { Item(it, "a", 100_000).apply { urgent = it % 20 == 7 } }
        items.forEach(f::add)
        repeat(2) { f.tick(participants = 1) }
        val urgent = items.filter { it.urgent }.map { it.id }
        val ticked = IntArray(items.size)
        repeat(30) {
            val (_, wave) = f.tick(participants = 1, nanos = 1_000_000)
            assertEquals(wave.toSet().size, wave.size, "a member ticked twice")
            assertTrue(wave.containsAll(urgent), "$wave")
            assertTrue(wave.size < 16, "$wave")
            for (id in wave) ticked[id]++
        }
        val others = items.filter { !it.urgent }.map { ticked[it.id] }
        assertTrue(others.min() >= 3 && others.max() - others.min() <= 1, "$others")
    }

    @Test
    fun serialMembersGetHalfOfTheTimeAndTakeTurnsToo() {
        val f = Fixture()
        val serial = List(10) { Item(it, "bomb", 400_000).apply { fixed = true } }
        val parallel = List(10) { Item(100 + it, "mob", 100_000) }
        (serial + parallel).forEach(f::add)
        serial[9].urgent = true
        f.tick(participants = 1)
        // Of 2 ms: serial members begin until 1 ms is over (at 0, 0.4 and 0.8), the urgent one always runs.
        assertEquals(listOf(0, 1, 2, 9), f.tick(participants = 1, nanos = 2_000_000).first)
        assertEquals(listOf(3, 4, 5, 9), f.tick(participants = 1, nanos = 2_000_000).first)
        val (first, wave) = f.tick(participants = 1, nanos = 2_000_000)
        assertEquals(listOf(6, 7, 8, 9), first)
        assertTrue(wave.isNotEmpty(), "serial members left the wave no time")
        assertEquals(serial.map { it.id }.toSet(), f.tick(participants = 1).first.toSet())
    }

    /** What did not tick says nothing about a kind's cost, and a wave that begins with it has no homes. */
    @Test
    fun waitingMembersTeachNothing() {
        val f = Fixture()
        val items = List(40) { Item(it, "a", 100_000) }
        items.forEach(f::add)
        repeat(3) { f.tick(participants = 2, homes = 2) }
        assertEquals(2, f.cells.size)
        repeat(5) { f.tick(participants = 2, homes = 2, nanos = 1_000_000) }
        assertEquals(100_000.0, f.tasks.learnedKind("a")!!.nanosPerTask(), 1e-6)
        assertTrue(f.cells.isEmpty())
        f.tick(participants = 2, homes = 2, nanos = 100_000_000)
        assertTrue(f.cells.isEmpty(), "the first wave with time begins with those that waited")
        f.tick(participants = 2, homes = 2, nanos = 100_000_000)
        assertEquals(2, f.cells.size, "homes return with the next")
    }
}
