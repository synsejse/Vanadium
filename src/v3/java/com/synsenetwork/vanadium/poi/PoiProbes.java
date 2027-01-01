package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.pathfinder.Node;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * Lets workers find the ways of one level's villagers to free beds, job sites and bells. Each search is an owner of its
 * own ({@link PoiProbe}), and the villager ticks on meanwhile. Answers arrive in a queue, and each tick hands them to
 * the {@link PoiSearch} that asked, which checks everything again and claims the place.
 *
 * <p>The villagers' walks are searched for by {@link VillagerWalks}, which shares the blocks' table and the lifecycle.
 *
 * <p>A probe is in no save. Until the claim the world has only what vanilla would have before its search.
 *
 * <p>One per level, which closes it. Server thread.
 */
public final class PoiProbes implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Probes at a time, each of which holds the places it has found. Who finds no room asks later. Not measured. */
    private static final int MAX_PROBES = 64;

    /** How long a villager waits for an answer, in game ticks. Chosen, not measured. */
    private static final int MAX_WAITING_TICKS = 600;

    /** So much further than the longest way vanilla's searches look for chunks, in blocks. */
    private static final int REGION_MARGIN = 8;

    /** What the published terrain says of a way at this moment. */
    enum WayState {
        OPEN,
        BLOCKED,
        /** Terrain is missing, and has been asked for. */
        UNKNOWN
    }

    /**
     * What a check of a way has found.
     *
     * @param places from where the villager is to the end, as a path of vanilla's keeps them. Empty unless it is open
     */
    record CheckedWay(WayState state, List<Node> places) {
    }

    /** A probe that runs or has an answer. */
    private static final class Active {
        private final TurnHandle handle;
        private final PoiRequest request;
        private boolean answered;

        private Active(TurnHandle handle, PoiRequest request) {
            this.handle = handle;
            this.request = request;
        }
    }

    private final VanadiumServer server;
    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final WalkTable table;
    private final VillagerWalks walks;

    private final Reference2ObjectLinkedOpenHashMap<PoiProbe, Active> active =
            new Reference2ObjectLinkedOpenHashMap<>();

    /** Filled by the workers. */
    private final Queue<PoiProbe> answers = new ConcurrentLinkedQueue<>();

    /** What the server thread reads the published terrain with. It publishes nothing. */
    private final Plan plan;
    private final TerrainView terrain;

    private ProbeGate gate = ProbeGate.OPEN;
    private boolean warnedOfFullPool;
    private boolean closed;

    private long claimed;
    private long refused;
    private long unreachable;
    private long dropped;

    /** Before the level ticks, once the data packs are loaded. */
    public PoiProbes(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.server = server;
        this.level = level;
        this.columns = columns;
        this.table = WalkTable.ofRegisteredBlocks();
        this.plan = server.publications().newPlan();
        this.terrain = columns.view(this.plan);
        this.walks = new VillagerWalks(server, level, columns, this);
    }

    /** The level's, or null before they start and after they have closed. */
    public static @Nullable PoiProbes of(ServerLevel level) {
        WorldSimulation world = WorldSimulation.of(level);
        return world == null ? null : world.probes();
    }

    public VillagerWalks walks() {
        return this.walks;
    }

    /** For tests: every probe that begins from now on passes this gate. */
    public void setGate(ProbeGate gate) {
        this.gate = gate;
    }

    public ProbeProgress progress() {
        return new ProbeProgress(this.claimed, this.refused, this.unreachable, this.dropped);
    }

    boolean hasRoom() {
        return !this.closed && this.active.size() < MAX_PROBES;
    }

    /**
     * Begins a probe, whose answer goes to {@link PoiSearch#settle}. Returns false if the pool has no place for it.
     *
     * @param reach how near to a candidate the villager has to get, in blocks along the axes together
     */
    boolean begin(PoiSearch search, PathfinderMob body, List<PoiRequest.Candidate> candidates, int reach) {
        Walker walker = Walker.of(body);
        WalkSteps steps = this.steps(walker);
        List<BlockPos> goals = candidates.stream().map(candidate -> candidate.record().getPos()).toList();
        PoiProbe probe = new PoiProbe(body.getUUID(), new WalkSearch(steps, walker, goals, reach),
                this.server::requireRunning, this.columns::view, this.server.publications().newPlan(), this.answers,
                this.gate);

        // Not BACKGROUND: generation may take all of those workers for longer, and a slice is as short as a mob's turn.
        TurnPool pool = this.server.turns();
        TurnHandle handle = pool.admit(TurnPriority.ORDINARY, Math.floorMod(body.getId(), pool.workerCount()), probe);
        if (handle == null) {
            if (!this.warnedOfFullPool) {
                LOGGER.warn("Vanadium has no room for the searches of villagers in {}. They look for beds and job "
                        + "sites again later", this.level.dimension().identifier());
            }
            this.warnedOfFullPool = true;
            return false;
        }
        PoiRequest request = new PoiRequest(search, body, body.getBrain(), candidates,
                this.level.getGameTime() + MAX_WAITING_TICKS);
        this.active.put(probe, new Active(handle, request));
        handle.signal();
        return true;
    }

    /** For one search or check, with the chunks that are loaded now. */
    WalkSteps steps(Walker walker) {
        return new WalkSteps(this.table, walker, this.loadedChunks(walker));
    }

    /** The chunks that vanilla's search would read, by packed position, without those that aren't loaded. */
    private LongSet loadedChunks(Walker walker) {
        LongSet loaded = new LongOpenHashSet();
        BlockPos middle = BlockPos.containing(walker.position());
        int radius = (int) (walker.maxLength() + REGION_MARGIN);
        int lastX = SectionPos.blockToSectionCoord(middle.getX() + radius);
        int lastZ = SectionPos.blockToSectionCoord(middle.getZ() + radius);
        for (int x = SectionPos.blockToSectionCoord(middle.getX() - radius); x <= lastX; x++) {
            for (int z = SectionPos.blockToSectionCoord(middle.getZ() - radius); z <= lastZ; z++) {
                if (this.level.getChunkSource().getChunkNow(x, z) != null) {
                    loaded.add(ChunkPos.pack(x, z));
                }
            }
        }
        return loaded;
    }

    /**
     * In each tick of the level, also while the game is frozen: hands on the answers, and ends the probes that nobody
     * waits for any more.
     */
    public void tick() {
        this.walks.tick();
        for (PoiProbe probe = this.answers.poll(); probe != null; probe = this.answers.poll()) {
            Active answered = this.active.get(probe);
            // Null if it was ended in its last turn.
            if (answered != null) {
                answered.answered = true;
            }
        }

        boolean runs = this.level.tickRateManager().runsNormally();
        Iterator<Reference2ObjectMap.Entry<PoiProbe, Active>> iterator =
                this.active.reference2ObjectEntrySet().iterator();
        while (iterator.hasNext()) {
            Reference2ObjectMap.Entry<PoiProbe, Active> entry = iterator.next();
            if (this.isOver(entry.getKey(), entry.getValue(), runs)) {
                entry.getValue().handle.retire();
                iterator.remove();
            }
        }
    }

    /** Whether nothing is left to do for the probe, after doing what there was. */
    private boolean isOver(PoiProbe probe, Active active, boolean runs) {
        PoiRequest request = active.request;
        PoiSearch search = request.search();
        if (!request.isCurrent(this.level) || !search.isWanted(request.body())) {
            search.drop();
            this.dropped++;
            return true;
        }
        if (!runs) {
            return false;
        }

        boolean overdue = this.level.getGameTime() >= request.deadline();
        if (!active.answered && !overdue) {
            return false;
        }
        PoiSearch.Outcome outcome = search.settle(this.level, this, request, active.answered ? probe.way() : null);
        switch (outcome) {
            case CLAIMED -> this.claimed++;
            case REFUSED -> this.refused++;
            case UNREACHABLE -> this.unreachable++;
            case NOT_YET -> {
                if (!overdue) {
                    return false;
                }
                this.refused++;
            }
        }
        search.drop();
        return true;
    }

    /**
     * Whether the villager can follow the way from where it is now. The published terrain is the level's own here: each
     * block that changes is published before the server thread goes on.
     *
     * @param places packed block positions, one step from each to the next
     */
    CheckedWay check(Mob body, long[] places) {
        WalkSteps steps = this.steps(Walker.of(body));
        steps.begin(this.terrain);
        try {
            List<Node> followed = steps.follow(places);
            if (steps.isMissing()) {
                return new CheckedWay(WayState.UNKNOWN, List.of());
            }
            return followed == null ? new CheckedWay(WayState.BLOCKED, List.of())
                    : new CheckedWay(WayState.OPEN, followed);
        } finally {
            steps.end();
            // Lets go of the images.
            this.plan.clear();
        }
    }

    /** Before the level is saved for the last time. Ends all probes; calling it again does nothing. */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.walks.close();
        for (Active probe : this.active.values()) {
            probe.handle.retire();
            probe.request.search().drop();
        }
        this.active.clear();
        this.answers.clear();
    }
}
