package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.caffeinemc.mods.lithium.common.world.interests.PointOfInterestStorageExtended;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.AcquirePoi;
import net.minecraft.world.entity.ai.behavior.VillagerGoalPackages;
import net.minecraft.world.entity.ai.behavior.declarative.MemoryAccessor;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.jspecify.annotations.Nullable;

import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/**
 * POI locking (docs/src/content/docs/architecture.mdx, "POI locking"): records are lock-free leaves, the distance
 * graph's monitor is terminal, the village-centre level is published from a read made under that monitor, and claims
 * honour the ticket they actually took, on a record still installed. C2ME's POI unloading keeps columns that are in use
 * (during parallel waves, or holding a village centre). Lock edges are probed by holding the monitor a regression would
 * need on a helper thread and waiting a bounded time for the probe; the holder then lets go, so a regression fails the
 * check instead of hanging the server. {@link PoiUnloadChecks} drives C2ME's unloading over ticks.
 */
final class PoiChecks {
    /**
     * The graph's highest level (levelCount - 1): where a section ends after its village centre goes; 7 if never near
     * one.
     */
    static final int NOT_A_VILLAGE = 6;

    /** What a section that is no village centre counts as for the graph; one that is counts as 0. */
    private static final int NO_CENTRE = 7;

    private static final long WAIT_SECONDS = 5;
    private static final Duration WAIT_LIMIT = Duration.ofSeconds(WAIT_SECONDS);

    /** For a claim that nothing interferes with. */
    private static final Runnable UNDISTURBED = () -> {
    };

    static final Field DISTANCE_TRACKER = Reflection.field(PoiManager.class, "distanceTracker");
    static final Field LOAD_LOCK = Reflection.field(SectionStorage.class, "loadLock");
    static final Field LOADED_CHUNKS = Reflection.field(SectionStorage.class, "loadedChunks");
    private static final Field STORAGE = Reflection.field(SectionStorage.class, "storage");
    private static final Field PENDING_LOADS = Reflection.field(SectionStorage.class, "pendingLoads");
    private static final Field IS_VALID = Reflection.field(PoiSection.class, "isValid");

    private static final Method VALIDATE_BED_POI =
            Reflection.method(VillagerGoalPackages.class, "validateBedPoi", ServerLevel.class, BlockPos.class);

    /** The claim step of {@link AcquirePoi}. */
    private static final Method ACQUIRE_POI = Reflection.method(AcquirePoi.class, "lambda$create$7", PoiManager.class,
            Predicate.class, BlockPos.class, MemoryAccessor.class, ServerLevel.class, Optional.class,
            PathfinderMob.class, Long2ObjectMap.class, Holder.class);

    /** One of the ways to claim a ticket of the job site at a position. */
    @FunctionalInterface
    private interface Claim {
        /** @param onCandidate runs once the search has found the job site, before its ticket is taken */
        Optional<BlockPos> take(BlockPos pos, Runnable onCandidate);
    }

    private final ServerLevel level;
    private final PoiManager poi;

    /** The manager's distances to the next village centre, and the last monitor that anything takes. */
    private final PoiManager.DistanceTracker graph;
    private final C2MEPoiUnload c2me;

    /**
     * Lithium's {@code ai.poi} option adds {@code takeAt} ({@code ai.poi.tasks} makes {@link AcquirePoi} call it);
     * users can turn either off. Null without it.
     */
    private final @Nullable PointOfInterestStorageExtended lithium;

    PoiChecks(ServerLevel level) {
        this.level = level;
        this.poi = level.getPoiManager();
        this.graph = Reflection.get(DISTANCE_TRACKER, this.poi);
        this.c2me = new C2MEPoiUnload(this.poi);
        this.lithium = this.poi instanceof PointOfInterestStorageExtended storage ? storage : null;
    }

    void run() {
        checkSynchronization();
        this.checkRecordTakesNoMonitor(site(0));
        this.checkGraphTakesNoSectionMonitor(site(1));
        this.checkLevelPublishedUnderGraphMonitor(site(2));
        this.checkLoadedAndEmptySections(site(3));
        System.out.println("POI_CLAIM_PATHS takeAt=" + (this.lithium != null));
        this.checkTakeHonoursTicket(site(4));
        if (this.lithium != null) {
            this.checkLithiumTakeAtHonoursTicket(site(5));
        }
        this.checkOneTicketRace(site(6));
        this.checkAcquirePoiOnlyAfterClaim(site(7));
        this.checkStaleCandidatesNotClaimed(site(8));
        this.checkCreateOnce(site(9));
        this.checkReloadKeepsTicketsAndCentre(site(10));
        this.checkUnloadedBedPoiSkipped();
    }

    /** Sites 256 blocks apart: village levels reach six sections (96 blocks), so the checks cannot see each other. */
    private static BlockPos site(int index) {
        return new BlockPos(80_000 + index * 256, 64, -80_000);
    }

    /** Records hold no monitor; sections keep theirs on structural state, except the lazy record stream. */
    private static void checkSynchronization() {
        List<String> ofRecords = Arrays.stream(PoiRecord.class.getDeclaredMethods())
                .filter(method -> Modifier.isSynchronized(method.getModifiers())).map(Method::getName).toList();
        check(ofRecords.isEmpty(), "PoiRecord methods are synchronized: " + ofRecords);

        Map<String, Boolean> ofSections = new HashMap<>();
        for (Method method : PoiSection.class.getDeclaredMethods()) {
            ofSections.put(method.getName(), Modifier.isSynchronized(method.getModifiers()));
        }
        check(Boolean.FALSE.equals(ofSections.get("getRecords")), "PoiSection.getRecords is synchronized");
        for (String name : List.of("add", "remove", "release", "getType", "refresh", "pack")) {
            check(Boolean.TRUE.equals(ofSections.get(name)), "PoiSection." + name + " lost its section monitor");
        }
    }

    /** Section reads, claims, releases and saving must not wait for a record's monitor (section then record). */
    private void checkRecordTakesNoMonitor(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            holding(record, "record monitor", () -> {
                check(this.poi.getType(pos).filter(PoiChecks::isArmorer).isPresent(), "POI type was not read");
                check(this.poi.getCountInRange(PoiChecks::isArmorer, pos, 1, PoiManager.Occupancy.HAS_SPACE) == 1,
                        "free POI not counted");
                check(this.take(pos, UNDISTURBED).equals(Optional.of(pos)), "free POI was not taken");
                check(this.poi.getCountInRange(PoiChecks::isArmorer, pos, 1, PoiManager.Occupancy.IS_OCCUPIED) == 1,
                        "taken POI not occupied");
                check(record.pack().freeTickets() == 0, "saved record kept its ticket");
                check(this.poi.release(pos), "taken POI was not released");
                check(!this.poi.release(pos), "a free POI released a ticket it did not have");
            });
        } finally {
            this.poi.remove(pos);
        }
    }

    /**
     * A ticket change publishes the section's village-centre level under the graph's monitor, and graph updates read
     * every nearby section: neither may wait for a section's monitor (the edge of the original deadlock: record, then
     * section; a section's own writes take the graph after it).
     */
    private void checkGraphTakesNoSectionMonitor(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            holding(section(this.poi, SectionPos.asLong(pos)), "section monitor", () -> {
                check(record.acquireTicket(), "free ticket was not acquired");
                check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0,
                        "occupied job site is not a village centre");
            });
            check(this.poi.release(pos), "acquired ticket was not released");
            int released = this.poi.sectionsToVillage(SectionPos.of(pos));
            check(released == NOT_A_VILLAGE, "released job site is still in a village: level " + released);
        } finally {
            this.poi.remove(pos);
        }
    }

    /**
     * One thread occupies the job site and reads its level; before it can publish, another frees the site and
     * publishes. The first must publish what holds when it gets the monitor, not what it read before: vanilla computes
     * the level before taking the monitor and would leave a village centre with no occupied POI.
     */
    private void checkLevelPublishedUnderGraphMonitor(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch claimantBlocked = new CountDownLatch(1);
            FutureTask<Boolean> release = new FutureTask<>(() -> {
                synchronized (this.graph) {
                    held.countDown();
                    await(claimantBlocked, "claimant never waited for the graph");
                    // Reentrant: this release publishes "not a centre" before the claimant can publish.
                    return this.poi.release(pos);
                }
            });
            start("poi-graph-holder", release);
            await(held, "graph holder did not start");

            FutureTask<Boolean> claim = new FutureTask<>(record::acquireTicket);
            Thread claimant = start("poi-claimant", claim);
            awaitBlockedOn(claimant, this.graph, "the graph");
            claimantBlocked.countDown();
            check(resultOf(release, "graph holder failed"), "claimed ticket was not released");
            check(resultOf(claim, "claimant failed"), "claimant did not acquire the free ticket");

            check(record.pack().freeTickets() == 1, "released ticket not saved");
            int published = this.poi.sectionsToVillage(SectionPos.of(pos));
            check(published >= NOT_A_VILLAGE,
                    "a stale level left a village centre with no occupied POI: level " + published);
        } finally {
            this.poi.remove(pos);
        }
    }

    /** Loaded sections without POI and sections never loaded are not village centres; occupied ones are. */
    private void checkLoadedAndEmptySections(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            long section = SectionPos.asLong(pos);
            long above = SectionPos.asLong(pos.above(16));
            long unloaded = SectionPos.asLong(pos.offset(4_096, 0, 0));
            check(loadedSection(this.poi, above).isEmpty(), "section above the POI is not loaded empty");
            check(this.graph.getLevelFromSource(above) == NO_CENTRE, "empty loaded section is a village centre");
            check(this.graph.getLevelFromSource(unloaded) == NO_CENTRE, "unloaded section is a village centre");
            check(this.graph.getLevelFromSource(section) == NO_CENTRE, "free job site is a village centre");
            check(record.acquireTicket(), "free ticket was not acquired");
            check(this.graph.getLevelFromSource(section) == 0, "occupied job site is not a village centre");
        } finally {
            this.poi.remove(pos);
        }
    }

    /** Vanilla's take skips a candidate whose last ticket was claimed after the occupancy filter, and searches on. */
    private void checkTakeHonoursTicket(BlockPos pos) {
        PoiRecord first = addArmorer(this.level, pos);
        PoiRecord second = addArmorer(this.level, pos.offset(2, 0, 0));
        try {
            AtomicReference<BlockPos> stolen = new AtomicReference<>();
            // The filter runs between the occupancy test and the claim: another claimant takes the ticket there.
            Optional<BlockPos> taken = this.poi.take(PoiChecks::isArmorer, (_, candidate) -> {
                if (stolen.compareAndSet(null, candidate)) {
                    PoiRecord record = candidate.equals(first.getPos()) ? first : second;
                    check(record.acquireTicket(), "steal failed");
                }
                return true;
            }, pos, 8);
            BlockPos other = first.getPos().equals(stolen.get()) ? second.getPos() : first.getPos();
            check(taken.equals(Optional.of(other)),
                    "take returned " + taken.orElse(null) + " after losing " + stolen + ", not " + other);
            check(first.pack().freeTickets() == 0 && second.pack().freeTickets() == 0, "tickets not both taken");
            check(this.poi.take(PoiChecks::isArmorer, (_, _) -> true, pos, 8).isEmpty(),
                    "take returned a POI without a free ticket");
        } finally {
            this.poi.remove(first.getPos());
            this.poi.remove(second.getPos());
        }
    }

    /** Lithium's exact-position claim (AcquirePoi's take) returns empty when the record had no free ticket. */
    private void checkLithiumTakeAtHonoursTicket(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            check(this.takeAt(pos, UNDISTURBED).equals(Optional.of(pos)), "free POI not taken at its position");
            check(record.pack().freeTickets() == 0, "takeAt did not take the ticket");
            check(this.takeAt(pos, UNDISTURBED).isEmpty(), "takeAt returned a POI without a free ticket");
            check(record.pack().freeTickets() == 0, "failed takeAt changed the tickets");
        } finally {
            this.poi.remove(pos);
        }
    }

    /** Vanilla's claim, which searches around the position. */
    private Optional<BlockPos> take(BlockPos pos, Runnable onCandidate) {
        return this.poi.take(PoiChecks::isArmorer, (_, candidate) -> {
            if (!candidate.equals(pos)) {
                return false;
            }

            onCandidate.run();
            return true;
        }, pos, 1);
    }

    /** Lithium's claim, which only looks at the position. */
    private Optional<BlockPos> takeAt(BlockPos pos, Runnable onCandidate) {
        return Objects.requireNonNull(this.lithium).lithium$takeAt(type -> {
            onCandidate.run();
            return isArmorer(type);
        }, (_, _) -> true, pos);
    }

    /**
     * Claimants racing for one live record's ticket through both claims (take alone without takeAt): one wins each
     * round.
     */
    private void checkOneTicketRace(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        try {
            for (int round = 0; round < 50; round++) {
                AtomicInteger wins = new AtomicInteger();
                Threads.runTogether(8, WAIT_LIMIT, index -> {
                    Optional<BlockPos> taken = this.lithium == null || index % 2 == 0
                            ? this.take(pos, UNDISTURBED) : this.takeAt(pos, UNDISTURBED);
                    if (taken.isPresent()) {
                        wins.incrementAndGet();
                    }
                });
                check(wins.get() == 1, "round " + round + ": " + wins + " claimants won one ticket");
                int left = record.pack().freeTickets();
                check(left == 0, "round " + round + " left " + left + " tickets");
                check(this.poi.release(pos), "round " + round + " ticket not released");
            }
        } finally {
            this.poi.remove(pos);
        }
    }

    /**
     * AcquirePoi's claim step, through whichever claim it calls (take, or takeAt under Lithium's ai.poi.tasks): with
     * the ticket gone it leaves memory and retry cache alone; with a free ticket it claims, remembers the site and
     * resets the cache.
     */
    private void checkAcquirePoiOnlyAfterClaim(BlockPos pos) {
        PoiRecord record = addArmorer(this.level, pos);
        Villager villager = Fixtures.create(this.level, EntityTypes.VILLAGER);
        MemoryModuleType<GlobalPos> memory = MemoryModuleType.POTENTIAL_JOB_SITE;
        try {
            Long2ObjectMap<Object> retries = new Long2ObjectOpenHashMap<>();
            retries.put(1, new Object());
            check(record.acquireTicket(), "free ticket was not acquired");
            this.acquire(pos, villager, memory, retries);
            check(villager.getBrain().getMemory(memory).isEmpty(),
                    "villager remembers a job site it holds no ticket for");
            check(retries.size() == 1, "a failed claim reset the retry cache");

            check(this.poi.release(pos), "ticket not released");
            this.acquire(pos, villager, memory, retries);
            check(villager.getBrain().getMemory(memory)
                    .equals(Optional.of(GlobalPos.of(this.level.dimension(), pos))), "claimed job site not remembered");
            check(retries.isEmpty(), "a successful claim kept the retry cache");
            check(record.pack().freeTickets() == 0, "remembered job site has a free ticket");
        } finally {
            villager.discard();
            this.poi.remove(pos);
        }
    }

    /** @param retries the job sites that the villager will try again later, by packed position */
    private void acquire(BlockPos pos, Villager villager, MemoryModuleType<GlobalPos> memory,
                         Long2ObjectMap<Object> retries) {
        Predicate<Holder<PoiType>> isArmorer = PoiChecks::isArmorer;
        Reflection.call(ACQUIRE_POI, null, this.poi, isArmorer, pos,
                new MemoryAccessor<>(villager.getBrain(), memory, null), this.level, Optional.empty(), villager,
                retries, armorer());
    }

    /**
     * A claim's candidate can go stale before its claim: removed by a block change, dropped by a refresh of its
     * section, or detached by a column unload. Each invalidation runs inside the claim, between the search and the
     * commit (take's filter, takeAt's type test), for both claim routes.
     */
    private void checkStaleCandidatesNotClaimed(BlockPos base) {
        Map<String, BiConsumer<PoiRecord, PoiRecord>> invalidations = new LinkedHashMap<>();
        invalidations.put("removal", (stale, _) -> this.poi.remove(stale.getPos()));
        invalidations.put("refresh", this::refresh);
        invalidations.put("unload", (stale, _) -> this.c2me.unload(ChunkPos.containing(stale.getPos())));
        Map<String, Claim> routes = new LinkedHashMap<>();
        routes.put("take", this::take);
        if (this.lithium != null) {
            routes.put("takeAt", this::takeAt);
        }

        int cases = 0;
        for (String route : routes.keySet()) {
            for (String kind : invalidations.keySet()) {
                // A column of its own per case.
                BlockPos pos = base.offset(16 * cases, 0, 0);
                this.checkStaleCandidate(route, routes.get(route), kind, invalidations.get(kind), pos);
                cases++;
            }
        }
        System.out.println("POI_STALE_CANDIDATES cases=" + cases + " routes=" + routes.keySet() + " invalidations="
                + invalidations.keySet());
    }

    /** Rebuilds the invalid section of both records from its blocks: only the kept position still has a POI. */
    private void refresh(PoiRecord stale, PoiRecord kept) {
        PoiSection section = section(this.poi, SectionPos.asLong(stale.getPos()));
        Reflection.set(IS_VALID, section, false);
        section.refresh(blocks -> blocks.accept(kept.getPos(), armorer()));
    }

    /**
     * The stale record must keep its ticket and the claim must fail; a record the refresh kept is the same live record,
     * and stays claimable.
     *
     * @param invalidation what makes the first of two records of one section stale, and not the second
     */
    private void checkStaleCandidate(String route, Claim claim, String kind,
                                     BiConsumer<PoiRecord, PoiRecord> invalidation, BlockPos pos) {
        String name = route + "/" + kind;
        boolean isUnload = kind.equals("unload");
        BlockPos keptPos = pos.offset(2, 0, 0);
        PoiRecord stale = addArmorer(this.level, pos);
        PoiRecord kept = addArmorer(this.level, keptPos);
        try {
            AtomicBoolean fired = new AtomicBoolean();
            Optional<BlockPos> taken = claim.take(pos, () -> {
                if (fired.compareAndSet(false, true)) {
                    invalidation.accept(stale, kept);
                }
            });
            check(fired.get(), name + ": the claim never reached its candidate");
            check(taken.isEmpty(), name + ": claimed a record that is no longer installed");
            check(stale.pack().freeTickets() == 1, name + ": took a ticket on a detached record");

            PoiRecord current = currentRecord(this.poi, pos);
            if (isUnload) {
                check(current != null && current != stale, name + ": column did not reload a new record");
                check(claim.take(pos, UNDISTURBED).equals(Optional.of(pos)),
                        name + ": the reloaded record is not claimable");
            } else {
                check(current == null, name + ": the invalidated POI is still installed");
            }

            PoiRecord keptNow = currentRecord(this.poi, keptPos);
            if (isUnload) {
                check(keptNow != kept, name + ": kept record survived its column's unload");
            } else {
                check(keptNow == kept, name + ": a record the change kept was replaced");
            }
            check(claim.take(keptPos, UNDISTURBED).equals(Optional.of(keptPos)),
                    name + ": the kept record is not claimable");
            check(keptNow != null && keptNow.pack().freeTickets() == 0,
                    name + ": claim of the kept record took no ticket");
        } finally {
            this.removeRemaining(pos, keptPos);
        }
    }

    /**
     * Creating an empty section holds its column's unpack stripe (SectionStorageMixin), so two first adds to one empty
     * section cannot each put a section and lose the other's record. Deterministic: a helper holds the stripe, a second
     * adder must block on it, then the helper creates the section and adds its record before letting go; the second add
     * must land in that section. Shows the lock is taken and both records survive this forced order, not that every
     * natural interleaving is covered.
     */
    private void checkCreateOnce(BlockPos pos) {
        BlockPos other = pos.offset(2, 0, 0);
        long sectionPos = SectionPos.asLong(pos);
        try {
            // Loads the column: a never-saved one is all empty slots.
            this.poi.getType(pos);
            check(loadedSection(this.poi, sectionPos).isEmpty(), "createOnce fixture section is not loaded empty");
            Object stripe = this.unpackLock(ChunkPos.containing(pos));
            CountDownLatch held = new CountDownLatch(1);
            CountDownLatch secondBlocked = new CountDownLatch(1);
            FutureTask<PoiRecord> first = new FutureTask<>(() -> {
                synchronized (stripe) {
                    held.countDown();
                    await(secondBlocked, "second adder never blocked");
                    // Reentrant: creates the section under the held stripe.
                    return addArmorer(this.level, pos);
                }
            });
            start("poi-create-first", first);
            await(held, "stripe holder did not start");

            FutureTask<PoiRecord> second = new FutureTask<>(() -> addArmorer(this.level, other));
            Thread secondAdder = start("poi-create-second", second);
            try {
                awaitBlockedOn(secondAdder, stripe, "the column's unpack stripe (getOrCreate)");
            } finally {
                secondBlocked.countDown();
            }
            resultOf(first, "createOnce adder failed");
            resultOf(second, "createOnce adder failed");

            PoiRecord ofFirst = currentRecord(this.poi, pos);
            PoiRecord ofSecond = currentRecord(this.poi, other);
            check(ofFirst != null && ofSecond != null,
                    "a first add to an empty section was lost: [" + ofFirst + ", " + ofSecond + "]");
        } finally {
            this.removeRemaining(pos, other);
        }
    }

    /** The lock under which the column is read and its sections are created. Mixin may give the field another name. */
    private Object unpackLock(ChunkPos chunk) {
        for (Field field : SectionStorage.class.getDeclaredFields()) {
            if (field.getName().endsWith("unpackLocks")) {
                field.setAccessible(true);
                Object[] locks = Reflection.get(field, this.poi);
                return locks[(int) HashCommon.mix(chunk.pack()) & (locks.length - 1)];
            }
        }
        throw new AssertionError("SectionStorageMixin's unpack stripes are not merged into SectionStorage");
    }

    /**
     * Saving and reloading a column keeps its claimed tickets and its village centre: the column is flushed and its
     * sections dropped as C2ME's unload does (by hand, since that unload keeps occupied columns), then read back.
     */
    private void checkReloadKeepsTicketsAndCentre(BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        long sectionPos = SectionPos.asLong(pos);
        PoiRecord record = addArmorer(this.level, pos);
        try {
            check(this.take(pos, UNDISTURBED).equals(Optional.of(pos)), "free job site not claimed");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0, "claimed job site is not a village centre");
            PoiSection before = section(this.poi, sectionPos);
            this.c2me.unload(chunk);
            check(section(this.poi, sectionPos) == before, "C2ME unloaded a column holding a village centre");

            this.evictLikeC2me(chunk);
            check(this.poi.get(sectionPos) == null, "evicted column is still loaded");
            check(this.poi.getType(pos).filter(PoiChecks::isArmorer).isPresent(), "reloaded column lost its job site");
            PoiRecord reloaded = currentRecord(this.poi, pos);
            check(reloaded != null, "reloaded job site has no record");
            check(reloaded != record && section(this.poi, sectionPos) != before, "column was not read back");
            check(reloaded.pack().freeTickets() == 0, "reloaded job site lost its claimed ticket");
            check(this.take(pos, UNDISTURBED).isEmpty(), "reloaded job site gave out its claimed ticket again");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0,
                    "reloaded occupied job site is not a village centre");
            check(this.poi.release(pos), "reloaded ticket not released");
        } finally {
            this.removeRemaining(pos);
        }
    }

    /** Mirrors pinned C2ME's {@code c2me$unloadPoi} past its checks: flush, drop the sections, forget the column. */
    private void evictLikeC2me(ChunkPos chunk) {
        this.poi.flush(chunk);
        Long2ObjectMap<Optional<PoiSection>> storage = Reflection.get(STORAGE, this.poi);
        for (int y = this.level.getMinSectionY(); y <= this.level.getMaxSectionY(); y++) {
            storage.remove(SectionPos.asLong(chunk.x(), y, chunk.z()));
        }

        synchronized (Reflection.<Object>get(LOAD_LOCK, this.poi)) {
            Reflection.<LongSet>get(LOADED_CHUNKS, this.poi).remove(chunk.pack());
            Reflection.<Long2ObjectMap<?>>get(PENDING_LOADS, this.poi).remove(chunk.pack());
        }
    }

    /** Clears up after a check, however far it got. */
    private void removeRemaining(BlockPos... sites) {
        for (BlockPos pos : sites) {
            if (this.poi.getType(pos).isPresent()) {
                this.poi.remove(pos);
            }
        }
    }

    /** Bed POI validation must skip unloaded border chunks rather than triggering a synchronous chunk load. */
    private void checkUnloadedBedPoiSkipped() {
        BlockPos pos = new BlockPos(999_999, 64, 999_999);
        ChunkPos chunk = ChunkPos.containing(pos);
        check(this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null,
                "probe chunk was unexpectedly loaded");
        boolean isValid = Reflection.call(VALIDATE_BED_POI, null, this.level, pos);
        check(!isValid, "validateBedPoi returned true for an unloaded chunk");
        check(this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) == null,
                "validateBedPoi loaded an unloaded chunk");
    }

    static boolean isArmorer(Holder<PoiType> type) {
        return type.is(PoiTypes.ARMORER);
    }

    private static Holder<PoiType> armorer() {
        return BuiltInRegistries.POINT_OF_INTEREST_TYPE.getOrThrow(PoiTypes.ARMORER);
    }

    static PoiRecord addArmorer(ServerLevel level, BlockPos pos) {
        PoiManager poi = level.getPoiManager();
        check(poi.getType(pos).isEmpty(), "test POI position " + pos + " is occupied");
        PoiRecord record = poi.add(pos, armorer());
        check(record != null, "POI not added at " + pos);
        return record;
    }

    /** The record installed at the position, loading its column if needed; null if none. */
    static @Nullable PoiRecord currentRecord(PoiManager poi, BlockPos pos) {
        poi.getType(pos);
        PoiSection section = loadedSection(poi, SectionPos.asLong(pos)).orElse(null);
        return section == null ? null : recordIn(section, pos);
    }

    static @Nullable PoiRecord recordIn(PoiSection section, BlockPos pos) {
        synchronized (section) {
            return section.getPoiRecord(pos).orElse(null);
        }
    }

    /** The section, whose column must be loaded and which must have a POI. */
    static PoiSection section(PoiManager poi, long sectionPos) {
        return loadedSection(poi, sectionPos)
                .orElseThrow(() -> new AssertionError("section " + sectionPos + " has no POI"));
    }

    /** Empty when the section, whose column must be loaded, has no POI. */
    private static Optional<PoiSection> loadedSection(PoiManager poi, long sectionPos) {
        Optional<PoiSection> section = poi.get(sectionPos);
        check(section != null, "section " + sectionPos + " not loaded");
        return section;
    }

    /**
     * Runs the probe on a thread of its own while another holds the monitor; fails if the probe still waits after the
     * bound.
     */
    private static void holding(Object monitor, String name, Runnable probe) {
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<Boolean> holding = new FutureTask<>(() -> {
            synchronized (monitor) {
                held.countDown();
                return release.await(WAIT_SECONDS * 4, TimeUnit.SECONDS);
            }
        });
        Thread holder = start("poi-holder", holding);
        await(held, name + " holder did not start");

        FutureTask<Void> probing = new FutureTask<>(probe, null);
        Thread worker = start("poi-probe", probing);
        boolean isFinished = ends(worker);
        String stack = isFinished ? "" : stackOf(worker);
        release.countDown();
        Threads.join(holder, WAIT_LIMIT);
        // A regressed probe finishes once the holder lets go: no permanent hang.
        check(ends(worker), "probe still blocked after the " + name + " was released");
        check(isFinished, "probe waited for a " + name + " it must not take:" + stack);
        resultOf(probing, "probe failed while another thread held the " + name);
    }

    private static Thread start(String name, FutureTask<?> task) {
        return Thread.ofPlatform().daemon().name(name).start(task);
    }

    /** Whether the thread ends within the bound. */
    private static boolean ends(Thread thread) {
        try {
            return thread.join(WAIT_LIMIT);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** What the task came to. It fails if the task did, or takes longer than the bound. */
    private static <T> T resultOf(FutureTask<T> task, String failure) {
        try {
            return task.get(WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError(failure, e.getCause());
        } catch (InterruptedException | TimeoutException e) {
            throw new AssertionError(failure, e);
        }
    }

    /** Returns when the thread waits for the monitor. */
    private static void awaitBlockedOn(Thread thread, Object monitor, String what) {
        ThreadMXBean threads = ManagementFactory.getThreadMXBean();
        Threads.await(() -> {
            check(thread.isAlive(), () -> thread.getName() + " finished without waiting for " + what);
            ThreadInfo info = threads.getThreadInfo(thread.threadId());
            return info != null && info.getThreadState() == Thread.State.BLOCKED && info.getLockInfo() != null
                    && info.getLockInfo().getIdentityHashCode() == System.identityHashCode(monitor);
        }, () -> thread.getName() + " never waited for " + what + ":" + stackOf(thread));
    }

    private static String stackOf(Thread thread) {
        StringBuilder stack = new StringBuilder();
        for (StackTraceElement frame : thread.getStackTrace()) {
            stack.append("\n  at ").append(frame);
        }
        return stack.toString();
    }
}
