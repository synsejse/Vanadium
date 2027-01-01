package com.synsenetwork.vanadium.poi;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.mixin.world.entity.ai.navigation.WalkGoalInvoker;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.pathfinder.Path;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.List;

/**
 * Lets workers find the ways of one level's grown villagers to where they want to go. A villager has one search at a
 * time, which is an owner of its own ({@link WalkTurn}). {@link WalkToTarget} asks for it and takes the answer, which
 * is checked here against the villager's place and the terrain of that moment.
 *
 * <p>A search is in no save, and neither is the walk in vanilla. {@link PoiProbes} has one per level and closes it.
 * Server thread.
 */
public final class VillagerWalks implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Searches at a time, each of which holds the places it has found. Who finds no room asks later. Not measured. */
    private static final int MAX_SEARCHES = 256;

    /** How long a villager waits for an answer before it asks anew, in game ticks. Chosen, not measured. */
    private static final int MAX_WAITING_TICKS = 600;

    /** Vanilla's: a walk ends at the very block. */
    private static final int REACH = 0;

    private final VanadiumServer server;
    private final ServerLevel level;
    private final ColumnDirectory columns;
    private final PoiProbes probes;

    /** By the villager. */
    private final Reference2ObjectLinkedOpenHashMap<Mob, WalkRequest> active =
            new Reference2ObjectLinkedOpenHashMap<>();

    private ProbeGate gate = ProbeGate.OPEN;
    private boolean warnedOfFullPool;
    private boolean closed;

    private long found;
    private long refused;
    private long dropped;
    private long interrupted;

    /** @param probes the level's, which checks ways */
    VillagerWalks(VanadiumServer server, ServerLevel level, ColumnDirectory columns, PoiProbes probes) {
        this.server = server;
        this.level = level;
        this.columns = columns;
        this.probes = probes;
    }

    /** The level's, or null before they start and after they have closed. */
    public static @Nullable VillagerWalks of(ServerLevel level) {
        PoiProbes probes = PoiProbes.of(level);
        return probes == null ? null : probes.walks();
    }

    /** Whether a detached search knows all that vanilla's would do for the mob. */
    static boolean supports(Mob mob) {
        return Walker.isOrdinary(mob) && !mob.isBaby();
    }

    /** For tests: every search that begins from now on passes this gate. */
    public void setGate(ProbeGate gate) {
        this.gate = gate;
    }

    /** For tests, which hold the next search of a villager. */
    public boolean isSearching(Mob body) {
        return this.active.containsKey(body);
    }

    public WalkProgress progress() {
        return new WalkProgress(this.active.size(), this.found, this.refused, this.dropped, this.interrupted);
    }

    /** Where vanilla's search would look for a way to a block, or null if its chunk isn't loaded. */
    @Nullable BlockPos goalAt(Mob body, BlockPos target) {
        LevelChunk chunk = this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(target.getX()),
                SectionPos.blockToSectionCoord(target.getZ()));
        return chunk == null ? null
                : ((WalkGoalInvoker) body.getNavigation()).vanadium$surfaceAt(chunk, target, REACH);
    }

    /**
     * Begins a search in place of the villager's last one. Returns null if there is no room for it.
     *
     * @param target  where the villager wants to go
     * @param goal    where the search looks for a way to
     * @param partial whether the goal is only a place on the way to the target
     */
    @Nullable WalkRequest begin(Mob body, BlockPos target, BlockPos goal, boolean partial) {
        WalkRequest last = this.active.get(body);
        if (last != null) {
            this.drop(last);
        }
        if (this.closed || this.active.size() >= MAX_SEARCHES) {
            return null;
        }

        Walker walker = Walker.of(body);
        WalkSearch search = new WalkSearch(this.probes.steps(walker), walker, List.of(goal), REACH);
        WalkTurn turn = new WalkTurn(body.getUUID(), search, this.server::requireRunning, this.columns::view,
                this.server.publications().newPlan(), this.gate);
        // Not BACKGROUND, for the same reason as a probe.
        TurnPool pool = this.server.turns();
        TurnHandle handle = pool.admit(TurnPriority.ORDINARY, Math.floorMod(body.getId(), pool.workerCount()), turn);
        if (handle == null) {
            if (!this.warnedOfFullPool) {
                LOGGER.warn("Vanadium has no room for the walks of villagers in {}. They wait until there is some",
                        this.level.dimension().identifier());
            }
            this.warnedOfFullPool = true;
            return null;
        }

        WalkRequest request = new WalkRequest(turn, handle, body, target, goal, partial,
                this.level.getGameTime() + MAX_WAITING_TICKS);
        this.active.put(body, request);
        handle.signal();
        return request;
    }

    /**
     * The way that was found, if the villager can follow it from where it is now. Otherwise null, and the request
     * {@linkplain WalkRequest#isOver is over} unless there is something left to wait for: the answer, missing terrain
     * or a villager in mid-air.
     */
    @Nullable WalkRoute take(WalkRequest request) {
        Mob body = request.body();
        if (!request.turn().isAnswered() || !Walker.canSearch(body)) {
            return null;
        }
        PoiProbes.CheckedWay way = this.probes.check(body, request.turn().way().places());
        if (way.state() == PoiProbes.WayState.UNKNOWN) {
            return null;
        }

        this.end(request);
        if (way.state() == PoiProbes.WayState.BLOCKED) {
            this.refused++;
            return null;
        }
        this.found++;
        return new WalkRoute(new Path(way.places(), request.goal(), request.reachesTarget()), request.target());
    }

    /** Looks at a route again after blocks around it have changed, and blocks it if it can't be followed any more. */
    void recheck(Mob body, WalkRoute route) {
        long gameTime = this.level.getGameTime();
        if (!route.isCheckDue(gameTime) || !Walker.canSearch(body)) {
            return;
        }
        PoiProbes.WayState state = this.probes.check(body, route.remaining()).state();
        route.noteCheck(gameTime, state != PoiProbes.WayState.UNKNOWN);
        if (state == PoiProbes.WayState.BLOCKED) {
            route.block();
            this.interrupted++;
        }
    }

    /** Ends a search whose answer nobody wants any more. */
    void drop(WalkRequest request) {
        if (!request.isOver()) {
            this.end(request);
            this.dropped++;
        }
    }

    private void end(WalkRequest request) {
        request.end();
        this.active.remove(request.body());
    }

    /** In each tick of the level, also while the game is frozen: ends the searches that nobody waits for any more. */
    void tick() {
        ObjectIterator<WalkRequest> iterator = this.active.values().iterator();
        while (iterator.hasNext()) {
            WalkRequest request = iterator.next();
            if (!request.isWanted(this.level)) {
                request.end();
                iterator.remove();
                this.dropped++;
            }
        }
    }

    /** Before the level is saved for the last time. Ends all searches; calling it again does nothing. */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.active.values().forEach(WalkRequest::end);
        this.active.clear();
    }
}
