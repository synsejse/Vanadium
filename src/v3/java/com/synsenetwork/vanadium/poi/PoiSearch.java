package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.mixin.world.entity.ai.village.poi.PoiRecordInvoker;
import com.synsenetwork.vanadium.mixin.world.level.chunk.storage.SectionStorageAccessor;
import com.synsenetwork.vanadium.poi.PoiRequest.Candidate;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.behavior.BehaviorControl;
import net.minecraft.world.entity.ai.behavior.OneShot;
import net.minecraft.world.entity.ai.memory.MemoryModuleType;
import net.minecraft.world.entity.ai.memory.MemoryStatus;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

/**
 * Vanilla's {@code AcquirePoi} with the search for a path on the workers: a villager looks for a free bed, job site or
 * bell now and then, and {@link PoiProbes} finds out whether it gets there. What is found is claimed in a later tick,
 * if the place, its ticket and the way are still there then.
 *
 * <p>Part of one villager's brain. Whatever isn't an ordinary villager, and any without {@link PoiProbes}, has
 * vanilla's own behaviour. Server thread.
 */
public final class PoiSearch extends OneShot<PathfinderMob> {
    /** What becomes of an answer. */
    enum Outcome {
        CLAIMED,
        REFUSED,
        UNREACHABLE,
        /** The villager is in mid-air, doesn't tick, or terrain is missing. */
        NOT_YET
    }

    /** Vanilla's, in blocks and game ticks. */
    private static final int SCAN_RANGE = 48;
    private static final int MAX_CANDIDATES = 5;
    private static final int MIN_INTERVAL = 20;
    private static final int INTERVAL_SPREAD = 20;

    private final BehaviorControl<PathfinderMob> vanilla;
    private final Predicate<Holder<PoiType>> poiType;
    private final MemoryModuleType<GlobalPos> memoryToValidate;
    private final MemoryModuleType<GlobalPos> memoryToAcquire;
    private final boolean onlyIfAdult;
    private final Optional<Byte> acquisitionEvent;
    private final BiPredicate<ServerLevel, BlockPos> validPoi;

    /** Places that couldn't be reached, by packed block position. */
    private final Long2ObjectOpenHashMap<Retry> retries = new Long2ObjectOpenHashMap<>();

    /** In game time, 0 before the first tick. */
    private long nextStart;
    private boolean probing;

    /** @param vanilla what the other arguments make in vanilla */
    public PoiSearch(BehaviorControl<PathfinderMob> vanilla, Predicate<Holder<PoiType>> poiType,
                     MemoryModuleType<GlobalPos> memoryToValidate, MemoryModuleType<GlobalPos> memoryToAcquire,
                     boolean onlyIfAdult, Optional<Byte> acquisitionEvent,
                     BiPredicate<ServerLevel, BlockPos> validPoi) {
        this.vanilla = vanilla;
        this.poiType = poiType;
        this.memoryToValidate = memoryToValidate;
        this.memoryToAcquire = memoryToAcquire;
        this.onlyIfAdult = onlyIfAdult;
        this.acquisitionEvent = acquisitionEvent;
        this.validPoi = validPoi;
    }

    @Override
    public Set<MemoryModuleType<?>> getRequiredMemories() {
        return this.vanilla.getRequiredMemories();
    }

    @Override
    public boolean trigger(ServerLevel level, PathfinderMob body, long timestamp) {
        PoiProbes probes = PoiProbes.of(level);
        if (probes == null || !Walker.isOrdinary(body)) {
            boolean started = this.vanilla.tryStart(level, body, timestamp);
            if (started) {
                this.vanilla.doStop(level, body, timestamp);
            }
            return started;
        }

        if (this.probing || !this.isWanted(body)) {
            return false;
        }
        RandomSource random = level.getRandom();
        if (this.nextStart == 0) {
            this.nextStart = timestamp + random.nextInt(INTERVAL_SPREAD);
            return false;
        }
        if (timestamp < this.nextStart || !probes.hasRoom()) {
            return false;
        }
        this.nextStart = timestamp + MIN_INTERVAL + random.nextInt(INTERVAL_SPREAD);

        List<Candidate> candidates = this.findCandidates(level, body.blockPosition(), timestamp);
        if (candidates.isEmpty()) {
            return true;
        }
        if (!Walker.canSearch(body)) {
            this.postpone(candidates, random, timestamp);
            return true;
        }

        int reach = 1;
        for (Candidate candidate : candidates) {
            reach = Math.max(reach, candidate.record().getPoiType().value().validRange());
        }
        this.probing = probes.begin(this, body, candidates, reach);
        return true;
    }

    /** Whether the villager still has nothing of what this looks for. */
    boolean isWanted(PathfinderMob body) {
        return !(this.onlyIfAdult && body.isBaby())
                && body.getBrain().checkMemory(this.memoryToAcquire, MemoryStatus.VALUE_ABSENT)
                && body.getBrain().checkMemory(this.memoryToValidate, MemoryStatus.VALUE_ABSENT);
    }

    /** The nearest places with a free ticket in loaded chunks, except those that wait for another attempt. */
    private List<Candidate> findCandidates(ServerLevel level, BlockPos center, long timestamp) {
        this.retries.values().removeIf(retry -> !retry.isStillValid(timestamp));
        // PoiManager.getInRange reads missing POI files before its caller can filter out unloaded chunks.
        SectionStorageAccessor storage = (SectionStorageAccessor) level.getPoiManager();
        int minX = SectionPos.blockToSectionCoord(center.getX() - SCAN_RANGE);
        int maxX = SectionPos.blockToSectionCoord(center.getX() + SCAN_RANGE);
        int minY = Math.max(level.getMinSectionY(), SectionPos.blockToSectionCoord(center.getY() - SCAN_RANGE));
        int maxY = Math.min(level.getMaxSectionY(), SectionPos.blockToSectionCoord(center.getY() + SCAN_RANGE));
        int minZ = SectionPos.blockToSectionCoord(center.getZ() - SCAN_RANGE);
        int maxZ = SectionPos.blockToSectionCoord(center.getZ() + SCAN_RANGE);
        List<PoiRecord> records = new ArrayList<>();
        for (int z = minZ; z <= maxZ; z++) {
            for (int x = minX; x <= maxX; x++) {
                if (level.getChunkSource().getChunkNow(x, z) == null) {
                    continue;
                }
                for (int y = minY; y <= maxY; y++) {
                    Optional<?> loaded = storage.vanadium$loaded(SectionPos.asLong(x, y, z));
                    if (loaded != null && loaded.orElse(null) instanceof PoiSection section) {
                        section.getRecords(this.poiType, PoiManager.Occupancy.HAS_SPACE).forEach(records::add);
                    }
                }
            }
        }
        return records.stream()
                .filter(record -> record.getPos().distSqr(center) <= SCAN_RANGE * SCAN_RANGE)
                .filter(record -> this.mayTry(record.getPos(), timestamp))
                .sorted(Comparator.comparingDouble(record -> record.getPos().distSqr(center)))
                .limit(MAX_CANDIDATES)
                .filter(record -> this.validPoi.test(level, record.getPos()))
                .map(record -> new Candidate(record, level.getBlockState(record.getPos()).getBlock()))
                .toList();
    }

    private static @Nullable LevelChunk chunkOf(ServerLevel level, BlockPos pos) {
        return level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(pos.getX()),
                SectionPos.blockToSectionCoord(pos.getZ()));
    }

    private boolean mayTry(BlockPos pos, long timestamp) {
        Retry retry = this.retries.get(pos.asLong());
        if (retry == null) {
            return true;
        }
        if (!retry.isDue(timestamp)) {
            return false;
        }
        retry.markAttempt(timestamp);
        return true;
    }

    private void postpone(List<Candidate> candidates, RandomSource random, long timestamp) {
        for (Candidate candidate : candidates) {
            long position = candidate.record().getPos().asLong();
            if (!this.retries.containsKey(position)) {
                this.retries.put(position, new Retry(random, timestamp));
            }
        }
    }

    /** The probe has ended, and the next one may begin when it is time. */
    void drop() {
        this.probing = false;
    }

    /**
     * Decides on an answer while the villager {@linkplain #isWanted wants} it, and claims the place if nothing speaks
     * against it. Everything from the first check to the claim happens at once for all others, who are on this thread.
     *
     * @param way null if there is none, or none in time
     */
    Outcome settle(ServerLevel level, PoiProbes probes, PoiRequest request, @Nullable FoundWay way) {
        PathfinderMob body = request.body();
        if (way == null) {
            this.postpone(request.candidates(), level.getRandom(), level.getGameTime());
            return Outcome.UNREACHABLE;
        }

        Candidate candidate = request.candidates().get(way.goal());
        BlockPos pos = candidate.record().getPos();
        if (!level.getWorldBorder().isWithinBounds(pos) || !this.isInstalled(level, candidate)
                || !this.validPoi.test(level, pos) || !Walker.isOrdinary(body)) {
            return Outcome.REFUSED;
        }
        for (long place : way.places()) {
            if (!level.getWorldBorder().isWithinBounds(BlockPos.getX(place), BlockPos.getZ(place))) {
                return Outcome.REFUSED;
            }
        }
        // Vanilla's brain wouldn't claim anything now either.
        if (body.isNoAi() || !level.isPositionEntityTicking(body.blockPosition()) || !Walker.canSearch(body)) {
            return Outcome.NOT_YET;
        }
        PoiProbes.WayState state = probes.check(body, way.places()).state();
        if (state == PoiProbes.WayState.UNKNOWN) {
            return Outcome.NOT_YET;
        }
        if (state == PoiProbes.WayState.BLOCKED || !((PoiRecordInvoker) candidate.record()).vanadium$acquireTicket()) {
            return Outcome.REFUSED;
        }

        body.getBrain().setMemory(this.memoryToAcquire, GlobalPos.of(level.dimension(), pos));
        this.acquisitionEvent.ifPresent(event -> level.broadcastEntityEvent(body, event));
        this.retries.clear();
        level.debugSynchronizers().updatePoi(pos);
        return Outcome.CLAIMED;
    }

    /**
     * Whether the very place that the villager asked about is there and has a free ticket. The block counts too:
     * vanilla may remove the record of a broken one only after the task that broke it.
     */
    private boolean isInstalled(ServerLevel level, Candidate candidate) {
        PoiRecord record = candidate.record();
        LevelChunk chunk = chunkOf(level, record.getPos());
        if (chunk == null) {
            return false;
        }
        BlockState state = chunk.getBlockState(record.getPos());
        Optional<Holder<PoiType>> type = PoiTypes.forState(state);
        if (state.getBlock() != candidate.block() || type.isEmpty() || !type.get().equals(record.getPoiType())) {
            return false;
        }
        SectionStorageAccessor storage = (SectionStorageAccessor) level.getPoiManager();
        Optional<?> loaded = storage.vanadium$loaded(SectionPos.asLong(record.getPos()));
        return loaded != null && loaded.orElse(null) instanceof PoiSection section
                && section.getRecords(this.poiType, PoiManager.Occupancy.HAS_SPACE)
                        .anyMatch(installed -> installed == record);
    }

    /** When a place that couldn't be reached is tried again: later each time, as in vanilla. */
    private static final class Retry {
        private static final int MIN_DELAY_INCREASE = 40;
        private static final int DELAY_INCREASE_SPREAD = 40;
        private static final int MAX_DELAY = 400;

        private final RandomSource random;

        /** In game time, and the delay in game ticks. */
        private long lastAttempt;
        private long nextAttempt;
        private int delay;

        private Retry(RandomSource random, long timestamp) {
            this.random = random;
            this.markAttempt(timestamp);
        }

        private void markAttempt(long timestamp) {
            this.lastAttempt = timestamp;
            this.delay = Math.min(this.delay + this.random.nextInt(DELAY_INCREASE_SPREAD) + MIN_DELAY_INCREASE,
                    MAX_DELAY);
            this.nextAttempt = timestamp + this.delay;
        }

        private boolean isStillValid(long timestamp) {
            return timestamp - this.lastAttempt < MAX_DELAY;
        }

        private boolean isDue(long timestamp) {
            return timestamp >= this.nextAttempt;
        }
    }
}
