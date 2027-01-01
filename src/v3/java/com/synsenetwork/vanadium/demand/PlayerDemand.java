package com.synsenetwork.vanadium.demand;

import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrays;
import it.unimi.dsi.fastutil.longs.LongIterator;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.TriState;
import net.minecraft.world.level.ChunkPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * Which chunks the players of one level need loaded, and where mobs can spawn because of them. It replaces vanilla's
 * two searches through all chunks near players. Each chunk with players is a {@link DemandSource}. When its square
 * moves, a turn works out the difference and the loading order, and {@link #pump} only counts the chunks that enter
 * and leave. A source whose turn takes long holds up no other.
 *
 * <p>Chunks that enter are counted before those that leave. A {@link Departure} also waits for the sources near it that
 * were asked for before it, so that a chunk which one player leaves to another keeps its ticket. It is removed with the
 * last source. Other kinds of tickets, and the levels that follow from all of them, are vanilla's.
 *
 * <p>One per level, which closes it. Server thread, except {@link #progress}.
 */
public final class PlayerDemand implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** How many chunks of one source may be on their way at a time. Vanilla allows so many for all players. */
    static final int MAX_LOADING_PER_SOURCE = 4;

    /** The same for all sources, because each of them keeps the chunks around it in memory. Chosen, not measured. */
    static final int MAX_LOADING = 64;

    /**
     * After so many chunks a pump leaves the rest of a step to the next. The plans are never split, and have 4225 at
     * most for the largest view distance. Chosen, not measured.
     */
    static final int MAX_COUNTED = 4096;
    static final int MAX_LOOKED_AT = 1024;
    static final int MAX_DEPARTED = 256;

    /** @param chunk packed position */
    private record LoadingChunk(DemandSource source, long chunk) {
    }

    private final TurnPool turns;
    private final DemandHost host;
    private final Thread hostThread = Thread.currentThread();
    private DemandGate gate = DemandGate.OPEN;

    /** In chunks. */
    private int viewDistance;

    /** Those with players, by the packed position of their chunk. */
    private final Long2ObjectOpenHashMap<DemandSource> sources = new Long2ObjectOpenHashMap<>();

    /** A source that lost its last player, until somebody else's does or the next pump, and that player. */
    private @Nullable DemandSource vacated;
    private @Nullable Object vacatedBy;

    /** Those with a request. A pump moves the ones that have no plan yet to the end. */
    private final ArrayDeque<DemandSource> waiting = new ArrayDeque<>();
    private final ArrayDeque<Departure> departures = new ArrayDeque<>();

    /** Of the newest request or departure. */
    private long lastNumber;

    /** What the sources have installed. Those that they left count for loading until their departure. */
    private final ChunkCounts wanted = new ChunkCounts();
    private final ChunkCounts spawn = new ChunkCounts();
    private final ChunkCounts closeSpawn = new ChunkCounts();

    /** Chunks of {@link #wanted} that have their ticket, by packed position. */
    private final LongOpenHashSet ticketed = new LongOpenHashSet();

    /** Sources that may have chunks without a ticket. They take turns. */
    private final ArrayDeque<DemandSource> loadable = new ArrayDeque<>();
    private final List<LoadingChunk> loading = new ArrayList<>();

    /** Whether the last pump left something that the next one can do at once. */
    private boolean unfinished;
    private boolean closed;

    private final LongAdder plannedByTurns = new LongAdder();
    private final LongAdder plannedByHost = new LongAdder();
    private final LongAdder installed = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private final LongAdder ticketsAdded = new LongAdder();
    private final LongAdder ticketsRemoved = new LongAdder();

    /** @param viewDistance in chunks */
    PlayerDemand(TurnPool turns, DemandHost host, int viewDistance) {
        this.turns = turns;
        this.host = host;
        this.viewDistance = viewDistance;
    }

    /** When the level has loaded, before its first player. Its distance manager asks here from now on. */
    public static PlayerDemand start(TurnPool turns, ServerLevel level) {
        if (!level.players().isEmpty()) {
            throw new IllegalStateException(level + " has players already, whom Minecraft has counted");
        }

        PlayerDemandAccess access = accessOf(level);
        PlayerDemand demand = new PlayerDemand(turns, new LiveTickets(access), access.vanadium$viewDistance());
        access.vanadium$setDemand(demand);
        return demand;
    }

    /** The level's, or null before it starts. */
    public static @Nullable PlayerDemand of(ServerLevel level) {
        return accessOf(level).vanadium$demand();
    }

    private static PlayerDemandAccess accessOf(ServerLevel level) {
        return (PlayerDemandAccess) level.getChunkSource().chunkMap.getDistanceManager();
    }

    /** For tests: the plans of all sources that begin from now on pass this gate. */
    public void setGate(DemandGate gate) {
        this.gate = gate;
    }

    /** Any thread. */
    public DemandProgress progress() {
        return new DemandProgress(this.plannedByTurns.sum(), this.plannedByHost.sum(), this.installed.sum(),
                this.refused.sum(), this.ticketsAdded.sum(), this.ticketsRemoved.sum());
    }

    /** @param player only compared, to tell a move from one who leaves and another who comes */
    public void addPlayer(int chunkX, int chunkZ, Object player) {
        if (this.closed) {
            return;
        }

        long centre = ChunkPos.pack(chunkX, chunkZ);
        DemandSource source = this.sources.get(centre);
        if (source == null) {
            if (this.vacated != null && this.vacatedBy == player) {
                source = this.vacated;
                this.vacated = null;
                this.vacatedBy = null;
            } else {
                source = this.createSource(centre);
            }
            this.sources.put(centre, source);
            this.setTarget(source, new ChunkSquare(chunkX, chunkZ, this.viewDistance));
        }
        source.players++;
    }

    /** As in vanilla, a move is this and then {@link #addPlayer}. */
    public void removePlayer(int chunkX, int chunkZ, Object player) {
        if (this.closed) {
            return;
        }

        long centre = ChunkPos.pack(chunkX, chunkZ);
        DemandSource source = this.sources.get(centre);
        if (source == null) {
            throw new IllegalStateException("no player is in the chunk " + chunkX + ", " + chunkZ);
        }
        source.players--;
        if (source.players == 0) {
            this.sources.remove(centre);
            this.endVacated();
            this.vacated = source;
            this.vacatedBy = player;
        }
    }

    /** @param viewDistance in chunks */
    public void setViewDistance(int viewDistance) {
        if (this.closed) {
            return;
        }

        this.viewDistance = viewDistance;
        this.endVacated();
        for (Long2ObjectMap.Entry<DemandSource> entry : this.sources.long2ObjectEntrySet()) {
            long centre = entry.getLongKey();
            this.setTarget(entry.getValue(),
                    new ChunkSquare(ChunkPos.getX(centre), ChunkPos.getZ(centre), viewDistance));
        }
    }

    private DemandSource createSource(long centre) {
        DemandTurn turn = new DemandTurn(this.hostThread, this.gate, this.plannedByTurns, this.refused);
        int home = Math.floorMod(HashCommon.mix(centre), this.turns.workerCount());
        return new DemandSource(turn, this.turns.admit(TurnPriority.PLAYER, home, turn));
    }

    private void endVacated() {
        if (this.vacated == null) {
            return;
        }

        DemandSource ending = this.vacated;
        this.vacated = null;
        this.vacatedBy = null;
        ending.setLoadingOrder(LongArrays.EMPTY_ARRAY);
        this.setTarget(ending, null);
    }

    private void setTarget(DemandSource source, @Nullable ChunkSquare target) {
        if (target != null && target.equals(source.target)) {
            return;
        }

        source.target = target;
        if (source.requested == null) {
            source.waitingSince = ++this.lastNumber;
            this.waiting.add(source);
        }
        DemandRequest request = source.createRequest();
        source.requested = request;
        source.turn.request(request);

        TurnHandle handle = source.handle;
        if (handle == null || !handle.signal()) {
            if (this.plannedByHost.sum() == 0) {
                LOGGER.warn("Planning player chunk tickets on the server thread when no worker slot is available");
            }
            source.turn.answer(request.plan());
            this.plannedByHost.increment();
        }
    }

    /**
     * Installs what turns have planned, and removes and adds tickets. Before each of vanilla's updates of the chunk
     * levels, which also come between ticks while the server has time.
     */
    public void pump() {
        if (this.closed) {
            return;
        }

        this.unfinished = false;
        this.endVacated();
        this.installPlanned();
        this.applyDepartures();
        this.finishLoading();
        this.addTickets();
    }

    /** Whether it is worth calling {@link #pump} again at once. */
    public boolean isUnfinished() {
        return !this.closed && this.unfinished;
    }

    private void installPlanned() {
        int counted = 0;
        for (int left = this.waiting.size(); left > 0; left--) {
            if (counted >= MAX_COUNTED) {
                this.unfinished = true;
                return;
            }

            DemandSource source = this.waiting.remove();
            DemandChange change = source.turn.takePlanned();
            if (change == null || change.request() != source.requested) {
                this.waiting.add(source);
                if (change != null) {
                    this.refused.increment();
                }
                continue;
            }
            this.install(source, change);
            counted += change.view().entering().length;
        }
    }

    private void install(DemandSource source, DemandChange change) {
        this.wanted.add(change.view().entering());
        this.spawn.install(change.spawn());
        this.closeSpawn.install(change.closeSpawn());
        if (source.installed != null && change.view().leaving().length > 0) {
            this.departures.add(new Departure(change.view().leaving(), source.installed, ++this.lastNumber));
        }

        source.requested = null;
        source.installed = source.target;
        source.setLoadingOrder(change.loadingOrder());
        if (source.hasUnloaded() && !source.isLoadable) {
            source.isLoadable = true;
            this.loadable.add(source);
        }
        if (source.target == null) {
            source.retire();
        }
        this.installed.increment();
    }

    private void applyDepartures() {
        int departed = 0;
        for (int left = this.departures.size(); left > 0; left--) {
            Departure departure = this.departures.remove();
            if (this.isAwaited(departure)) {
                this.departures.add(departure);
                continue;
            }

            for (; departure.next < departure.chunks.length; departure.next++) {
                if (departed == MAX_DEPARTED) {
                    this.departures.addFirst(departure);
                    this.unfinished = true;
                    return;
                }
                departed++;
                long chunk = departure.chunks[departure.next];
                if (this.wanted.remove(chunk) && this.ticketed.remove(chunk)) {
                    this.host.removeTicket(chunk);
                    this.ticketsRemoved.increment();
                }
            }
        }
    }

    /** Only by requests from before it. Otherwise players who keep moving nearby would hold it up for good. */
    private boolean isAwaited(Departure departure) {
        for (DemandSource source : this.waiting) {
            if (source.waitingSince < departure.number && source.target != null
                    && source.target.overlaps(departure.left)) {
                return true;
            }
        }
        return false;
    }

    private void finishLoading() {
        for (int i = this.loading.size() - 1; i >= 0; i--) {
            LoadingChunk next = this.loading.get(i);
            if (!this.host.isLoading(next.chunk)) {
                next.source.loading--;
                this.loading.remove(i);
            }
        }
    }

    /** One chunk of each source in turn, so that nobody's long way delays the others' nearest chunks. */
    private void addTickets() {
        int lookedAt = 0;
        int busyInARow = 0;
        while (busyInARow < this.loadable.size() && this.loading.size() < MAX_LOADING) {
            if (lookedAt == MAX_LOOKED_AT) {
                this.unfinished = true;
                return;
            }

            DemandSource source = this.loadable.remove();
            if (!source.hasUnloaded()) {
                source.isLoadable = false;
                continue;
            }
            this.loadable.add(source);
            if (source.loading == MAX_LOADING_PER_SOURCE) {
                busyInARow++;
                continue;
            }

            busyInARow = 0;
            lookedAt++;
            long chunk = source.nextUnloaded();
            if (this.ticketed.add(chunk)) {
                this.host.addTicket(chunk);
                this.ticketsAdded.increment();
                this.loading.add(new LoadingChunk(source, chunk));
                source.loading++;
                // Another ticket may have loaded it long ago. Then the next pump can go on.
                this.unfinished = true;
            }
        }
    }

    /** In place of vanilla's search for the nearest player. Whether mobs can spawn in a chunk, by packed position. */
    public TriState hasPlayersNearby(long chunk) {
        if (this.closeSpawn.contains(chunk)) {
            return TriState.TRUE;
        }
        return this.spawn.contains(chunk) ? TriState.DEFAULT : TriState.FALSE;
    }

    /** How many chunks are near enough to players for mobs to spawn. */
    public int spawnChunkCount() {
        return this.spawn.size();
    }

    /** Packed positions, only valid until the next {@link #pump}. */
    public LongIterator spawnChunks() {
        return this.spawn.chunks();
    }

    /** For tests: whether nobody waits for a plan, a departure or a chunk. */
    boolean isIdle() {
        return this.vacated == null && this.waiting.isEmpty() && this.departures.isEmpty() && this.loadable.isEmpty()
                && this.loading.isEmpty();
    }

    /**
     * When the level goes, before it is saved. The tickets stay until vanilla takes back those of all kinds, and the
     * answers about spawning stay as they are. Nobody is counted any more. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;

        if (this.vacated != null) {
            this.vacated.retire();
            this.vacated = null;
            this.vacatedBy = null;
        }
        this.sources.values().forEach(DemandSource::retire);
        this.waiting.forEach(DemandSource::retire);
        this.sources.clear();
        this.waiting.clear();
        this.departures.clear();
        this.loadable.clear();
        this.loading.clear();
    }
}
