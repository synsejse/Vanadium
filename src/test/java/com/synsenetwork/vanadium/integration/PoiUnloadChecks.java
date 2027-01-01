package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.concurrent.PoiDistanceAccess;
import com.synsenetwork.vanadium.concurrent.PoiSectionAccess;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.tick.CurrentWave;
import com.synsenetwork.vanadium.tick.WorkerPool;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerChunkEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import static com.synsenetwork.vanadium.live.Checks.check;
import static com.synsenetwork.vanadium.live.Threads.await;

/**
 * C2ME's POI unloading driven by its own scheduler, not by calling its methods: two fresh chunks get a load ticket,
 * reach FULL, get a job site each, lose the ticket, and C2ME downgrades them through {@code ReadFromDisk} on the server
 * thread, which (in one synchronous task) fires Fabric's CHUNK_UNLOAD, flushes the POI column, and calls
 * {@code c2me$unloadPoi}. The event is the observed downgrade; the POI storage is read afterwards, without loading.
 * <ul>
 * <li>Free column (claimed, then released, so no village centre): its sections must be physically gone from storage,
 * and the column forgotten. No downgrade may run while a wave does: villagers in it could be claiming a ticket of the
 * column.
 * <li>Occupied column: claimed by a worker inside a real {@link WorkerPool} wave right after the caller flushed the
 * column (an early flush, as C2ME's chunk save does): the claim must mark it dirty again. This fixture forces that
 * order by calling flush and take; it does not show that natural ticking produces it. The real downgrade must then
 * happen (event, chunk gone) while the column stays installed with its ticket, and the graph, drained, keeps the
 * centre.
 * <li>Persistence: after C2ME's storage thread is synchronised, the region file itself (read directly, read-only, not
 * through the IO thread and its cache) holds the free ticket and the claimed one. Reloading the removed free column
 * then goes through the IO thread, which may serve it from memory: that shows the stored state round-trips, the file
 * read shows it reached disk (as written by the OS; no claim about power-loss durability).
 * </ul>
 */
final class PoiUnloadChecks {
    private static final int LOAD_TICKS = 200;
    private static final int UNLOAD_TICKS = 200;
    private static final int IO_TICKS = 100;

    // Fresh, eight chunks apart (beyond the graph's six-section reach), one region file; far from every other fixture.
    private static final ChunkPos FREE = new ChunkPos(6000, -6000);
    private static final ChunkPos OCCUPIED = new ChunkPos(6008, -6000);

    /** Each chunk's job site. */
    private static final BlockPos FREE_SITE = FREE.getMiddleBlockPosition(-40);
    private static final BlockPos OCCUPIED_SITE = OCCUPIED.getMiddleBlockPosition(-40);

    private static final Field DISTANCE_TRACKER = Reflection.field(PoiManager.class, "distanceTracker");
    private static final Field DIRTY_CHUNKS = Reflection.field(SectionStorage.class, "dirtyChunks");
    private static final Field LOAD_LOCK = Reflection.field(SectionStorage.class, "loadLock");
    private static final Field LOADED_CHUNKS = Reflection.field(SectionStorage.class, "loadedChunks");
    private static final Field REGION_STORAGE = Reflection.field(SectionStorage.class, "simpleRegionStorage");

    /** Of a region file, in bytes. */
    private static final int SECTOR_SIZE = 4096;

    /** In the version byte of a column that is too large for its region file. */
    private static final int EXTERNAL_FILE_FLAG = 0x80;

    /** One chunk's unload event: whether it came during a wave, and the name of its thread. */
    private record Unload(boolean inWave, String thread) {
    }

    private final ServerLevel level;
    private final PoiManager poi;
    private final ServerChunkCache source;
    private final PoiEvictionChecks.C2meUnload c2me;
    private final PoiDistanceAccess tracker;

    /** The storage's packed columns to save. */
    private final LongSet dirty;
    private final Map<ChunkPos, Unload> unloads = new ConcurrentHashMap<>();
    private boolean isListening = true;
    private PoiRecord freeRecord;
    private PoiRecord occupiedRecord;
    private PoiSection occupiedSection;

    /** For how many ticks the downgrades were awaited, and which of them have been seen and checked. */
    private int waited;
    private boolean freeRemoved;
    private boolean occupiedKept;

    /** Done when everything queued for the region file is written. */
    private CompletableFuture<Void> io;

    PoiUnloadChecks(ServerLevel level) {
        this.level = level;
        this.poi = level.getPoiManager();
        this.source = level.getChunkSource();
        this.c2me = PoiEvictionChecks.C2meUnload.require(this.poi);
        this.tracker = Reflection.get(DISTANCE_TRACKER, this.poi);
        this.dirty = Reflection.get(DIRTY_CHUNKS, this.poi);
    }

    void schedule(TickedChecks checks) {
        // C2ME fires this from its ReadFromDisk downgrade, on the server thread, just before c2me$unloadPoi.
        ServerChunkEvents.CHUNK_UNLOAD.register((world, chunk) -> {
            ChunkPos pos = chunk.getPos();
            if (this.isListening && world == this.level && (pos.equals(FREE) || pos.equals(OCCUPIED))) {
                this.unloads.put(pos, new Unload(CurrentWave.isInWave(), Thread.currentThread().getName()));
            }
        });

        checks.then("POI unload fixture tickets", () -> {
            for (ChunkPos chunk : List.of(FREE, OCCUPIED)) {
                check(this.source.getVisibleChunkIfPresent(chunk.pack()) == null,
                        "POI unload fixture chunk " + chunk + " is already tracked");
                check(!this.isLoaded(chunk), "POI unload fixture column " + chunk + " is already loaded");
                this.source.addTicketWithRadius(TicketType.PLAYER_LOADING, chunk, 0);
            }
        });

        checks.awaitAsync("POI unload fixture chunks FULL", LOAD_TICKS, () ->
                this.isFull(FREE) && this.isFull(OCCUPIED));

        checks.then("POI unload fixture claims", () -> {
            this.claimAndRelease();
            this.claimAfterFlush();

            check(!this.c2me.unloadVetoed(FREE),
                    "C2ME would not unload the free column (in PoiManager.loadedChunks?)");
            check(this.c2me.unloadVetoed(OCCUPIED), "C2ME may unload a column holding a village centre");
            this.unloads.clear();
            for (ChunkPos chunk : List.of(FREE, OCCUPIED)) {
                this.source.removeTicketWithRadius(TicketType.PLAYER_LOADING, chunk, 0);
            }
        });

        checks.awaitAsync("C2ME downgrades the POI fixture chunks", UNLOAD_TICKS + 1, this::areDowngraded);

        checks.then("POI storage synchronised", () -> {
            this.isListening = false;
            SimpleRegionStorage storage = Reflection.get(REGION_STORAGE, this.poi);
            this.io = storage.synchronize(true);
        });

        checks.awaitAsync("POI storage synchronised to its region file", IO_TICKS, () -> this.io.isDone());

        checks.then("POI tickets on disk and reloaded", () -> {
            this.io.join();
            this.checkStored();
            this.checkReloaded();
            this.poi.remove(FREE_SITE);
            this.poi.remove(OCCUPIED_SITE);
            System.out.println("POI_UNLOAD_CHECKS_PASSED");
        });
    }

    /** Whether the POI storage has the chunk's column. */
    private boolean isLoaded(ChunkPos chunk) {
        synchronized (Reflection.<Object>get(LOAD_LOCK, this.poi)) {
            return Reflection.<LongSet>get(LOADED_CHUNKS, this.poi).contains(chunk.pack());
        }
    }

    private boolean isFull(ChunkPos chunk) {
        return this.source.getChunkNow(chunk.x(), chunk.z()) != null;
    }

    private void claimAndRelease() {
        this.freeRecord = PoiChecks.addArmorer(this.level, FREE_SITE);
        check(this.claim(FREE_SITE), "free job site not claimed");
        check(this.poi.release(FREE_SITE), "free job site not released");
        check(this.freeRecord.pack().freeTickets() == 1, "released job site has no free ticket");
        check(this.drainedLevel(FREE_SITE) >= PoiChecks.NOT_A_VILLAGE, "released job site is a village centre");
    }

    private boolean claim(BlockPos site) {
        return this.poi.take(type -> type.is(PoiTypes.ARMORER), (_, pos) -> pos.equals(site), site, 1)
                .equals(Optional.of(site));
    }

    /** The graph's level with every pending update run; reads installed sections only. */
    private int drainedLevel(BlockPos site) {
        int villageLevel = this.poi.sectionsToVillage(SectionPos.of(site));
        check(!this.tracker.vanadium$hasPendingUpdates(), "graph still has pending updates after draining");
        return villageLevel;
    }

    /** In a wave of two: its caller flushes the column, and only then does the worker claim the job site in it. */
    private void claimAfterFlush() {
        this.occupiedRecord = PoiChecks.addArmorer(this.level, OCCUPIED_SITE);
        this.occupiedSection = PoiChecks.section(this.poi, SectionPos.asLong(OCCUPIED_SITE));
        check(this.dirty.contains(OCCUPIED.pack()), "adding a job site did not mark its column for saving");
        CountDownLatch workerStarted = new CountDownLatch(1);
        CountDownLatch flushed = new CountDownLatch(1);
        AtomicBoolean cleanAfterFlush = new AtomicBoolean();
        AtomicBoolean claimed = new AtomicBoolean();
        Runnable task = () -> {
            if (CurrentWave.isWorkerThread()) {
                workerStarted.countDown();
                await(flushed, "early flush gate timed out");
                claimed.set(this.claim(OCCUPIED_SITE));
                return;
            }

            try {
                await(workerStarted, "no worker joined the wave");
                this.poi.flush(OCCUPIED);
                cleanAfterFlush.set(!this.dirty.contains(OCCUPIED.pack()));
            } finally {
                flushed.countDown();
            }
        };
        try (WorkerPool pool = new WorkerPool(1)) {
            pool.runWave(List.of(task, task));
        }

        check(cleanAfterFlush.get(), "the early flush left the column dirty");
        check(claimed.get(), "the worker could not claim the flushed job site");
        check(this.dirty.contains(OCCUPIED.pack()), "a claim after an early flush did not mark its column for saving");
        check(this.occupiedRecord.pack().freeTickets() == 0 && this.drainedLevel(OCCUPIED_SITE) == 0,
                "claimed job site is not a village centre");
    }

    /** Whether both chunks have been unloaded. Each one's column is checked in the tick that sees its event. */
    private boolean areDowngraded() {
        this.waited++;
        check(this.waited <= UNLOAD_TICKS, () -> "no C2ME downgrade within " + UNLOAD_TICKS + " ticks: events="
                + this.unloads + " freeRemoved=" + this.freeRemoved + " occupiedKept=" + this.occupiedKept
                + " holders free=" + (this.source.getVisibleChunkIfPresent(FREE.pack()) != null)
                + " occupied=" + (this.source.getVisibleChunkIfPresent(OCCUPIED.pack()) != null)
                + " (needs C2ME's chunk-system rewrite and Fabric lifecycle events, which C2ME fires on unload)");
        check(this.unloads.values().stream().noneMatch(Unload::inWave), "a chunk was unloaded during a wave");
        Unload occupied = this.unloads.remove(OCCUPIED);
        if (occupied != null) {
            this.checkOccupiedKept(occupied);
            this.occupiedKept = true;
        }
        Unload free = this.unloads.remove(FREE);
        if (free != null) {
            this.checkFreeRemoved(free);
            this.freeRemoved = true;
        }
        return this.freeRemoved && this.occupiedKept;
    }

    private void checkOccupiedKept(Unload event) {
        check(!this.isFull(OCCUPIED), "occupied chunk is still FULL after its unload");
        Optional<PoiSection> stored = PoiChecks.stored(this.poi, SectionPos.asLong(OCCUPIED_SITE));
        check(stored != null && stored.orElse(null) == this.occupiedSection && this.isLoaded(OCCUPIED),
                "C2ME's downgrade unloaded a POI column holding a village centre (event on " + event.thread + ")");
        check(installedRecord(this.occupiedSection, OCCUPIED_SITE) == this.occupiedRecord
                && this.occupiedRecord.pack().freeTickets() == 0, "the kept column lost its claimed record or ticket");
        // ReadFromDisk's chunk save flushes the column before c2me$unloadPoi (a POI tick may have written it first).
        check(!this.dirty.contains(OCCUPIED.pack()), "the downgrade left the kept column's claim unflushed");
        check(this.drainedLevel(OCCUPIED_SITE) == 0, "the kept occupied column is no longer a village centre");
        check(this.c2me.unloadVetoed(OCCUPIED), "the kept column is no longer vetoed");
    }

    private static PoiRecord installedRecord(PoiSection section, BlockPos site) {
        synchronized (section) {
            return ((PoiSectionAccess) section).vanadium$recordAt(site);
        }
    }

    private void checkFreeRemoved(Unload event) {
        check(!this.isFull(FREE), "free chunk is still FULL after its unload");
        for (int y = this.level.getMinSectionY(); y <= this.level.getMaxSectionY(); y++) {
            check(PoiChecks.stored(this.poi, SectionPos.asLong(FREE.x(), y, FREE.z())) == null,
                    "C2ME's downgrade left section " + y + " of the free, eligible POI column installed (event on "
                            + event.thread + ")");
        }
        check(!this.isLoaded(FREE), "the removed free column is still marked loaded");
        check(this.drainedLevel(FREE_SITE) >= PoiChecks.NOT_A_VILLAGE, "the removed free column is a village centre");
    }

    private void checkStored() {
        Integer released = this.diskTickets(FREE_SITE);
        check(Objects.equals(released, 1), "the region file holds " + released
                + " free tickets for the released job site, not 1");
        Integer claimed = this.diskTickets(OCCUPIED_SITE);
        check(Objects.equals(claimed, 0), "the region file holds " + claimed
                + " free tickets for the job site claimed after an early flush, not 0");
    }

    private void checkReloaded() {
        check(PoiChecks.stored(this.poi, SectionPos.asLong(FREE_SITE)) == null,
                "the free column was reloaded before its reload check");
        PoiRecord reloaded = Objects.requireNonNull(PoiChecks.currentRecord(this.poi, FREE_SITE),
                "the removed free job site did not reload");
        check(reloaded != this.freeRecord && reloaded.pack().freeTickets() == 1,
                "the reloaded job site did not keep its free ticket");
        check(this.drainedLevel(FREE_SITE) >= PoiChecks.NOT_A_VILLAGE,
                "the reloaded free job site is a village centre");
        check(this.drainedLevel(OCCUPIED_SITE) == 0, "the kept occupied job site is no longer a village centre");
    }

    /** Free tickets of the site's record in the POI region file itself, read-only; null if not stored there. */
    private @Nullable Integer diskTickets(BlockPos site) {
        CompoundTag column = this.readColumn(ChunkPos.containing(site));
        if (column == null) {
            return null;
        }

        String sectionY = String.valueOf(SectionPos.blockToSectionCoord(site.getY()));
        Tag section = column.getCompoundOrEmpty("Sections").get(sectionY);
        if (section == null) {
            return null;
        }

        RegistryOps<Tag> ops = this.level.registryAccess().createSerializationContext(NbtOps.INSTANCE);
        for (PoiRecord.Packed stored : PoiSection.Packed.CODEC.parse(ops, section).getOrThrow().records()) {
            if (stored.pos().equals(site)) {
                return stored.freeTickets();
            }
        }
        return null;
    }

    /** The chunk's POI column as its region file has it, or null if it isn't there. */
    private @Nullable CompoundTag readColumn(ChunkPos chunk) {
        Path world = this.level.getServer().getWorldPath(LevelResource.ROOT);
        Path file = DimensionType.getStorageFolder(this.level.dimension(), world).resolve("poi")
                .resolve("r." + chunk.getRegionX() + "." + chunk.getRegionZ() + ".mca");
        if (!Files.isRegularFile(file)) {
            return null;
        }

        try (FileChannel channel = FileChannel.open(file, StandardOpenOption.READ)) {
            long entry = 4L * (chunk.getRegionLocalX() + chunk.getRegionLocalZ() * ChunkPos.REGION_SIZE);
            int location = readFully(channel, entry, Integer.BYTES).getInt();
            if (location == 0) {
                return null;
            }

            long offset = (long) (location >>> 8) * SECTOR_SIZE;
            int capacity = (location & 0xFF) * SECTOR_SIZE;
            // The last allocated sector need not be padded while the region file is open.
            ByteBuffer header = readFully(channel, offset, 5);
            int length = header.getInt();
            check(length >= 1 && length <= capacity - Integer.BYTES,
                    "POI column " + chunk + " has invalid record length " + length);
            int version = header.get();
            check((version & EXTERNAL_FILE_FLAG) == 0,
                    "POI column " + chunk + " is in an external .mcc file, which this reader does not follow");
            RegionFileVersion compression = Objects.requireNonNull(RegionFileVersion.fromId(version),
                    "POI column " + chunk + " has unknown compression " + version);
            ByteBuffer payload = readFully(channel, offset + 5, length - 1);
            try (DataInputStream input =
                    new DataInputStream(compression.wrap(new ByteArrayInputStream(payload.array())))) {
                return NbtIo.read(input);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static ByteBuffer readFully(FileChannel channel, long at, int size) throws IOException {
        ByteBuffer buffer = ByteBuffer.allocate(size);
        while (buffer.hasRemaining()) {
            check(channel.read(buffer, at + buffer.position()) >= 0, "region file ends before " + (at + size));
        }
        return buffer.flip();
    }
}
