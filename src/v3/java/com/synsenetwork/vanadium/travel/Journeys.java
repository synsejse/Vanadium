package com.synsenetwork.vanadium.travel;

import com.synsenetwork.vanadium.travel.Journey.Search;
import com.synsenetwork.vanadium.travel.Journey.Stage;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import it.unimi.dsi.fastutil.objects.Reference2ObjectLinkedOpenHashMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectMap;
import net.minecraft.core.BlockPos;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * The journeys from one level to another. Each has chunks, a copy of the terrain and a turn of its own, and none
 * waits for what another does. They only share a bound on how many are under way and the server thread's time for
 * copying. A traveller that isn't in the portal any more is forgotten with everything that was done for it.
 *
 * <p>Host. Knows the travellers only as keys, so that tests need no level.
 *
 * @param <T> the traveller, by identity
 */
final class Journeys<T> implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Journeys under way at a time, each of which keeps chunks loaded. Others queue. Chosen, not measured. */
    static final int MAX_STARTED = 64;

    /** So many ticks a traveller may be out of the portal and go on with the same journey. Chosen, not measured. */
    static final int PATIENCE_TICKS = 5;

    /** After this much time in a tick no other part is copied; one always is. Chosen, not measured. */
    private static final long CAPTURE_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private final ArrivalHost host;
    private final TurnPool pool;
    private final Supplier<TravelGate> gate;
    private final Predicate<T> isPresent;
    private final Predicate<T> isFrozen;

    /** The oldest first. */
    private final Reference2ObjectLinkedOpenHashMap<T, Journey> journeys = new Reference2ObjectLinkedOpenHashMap<>();

    /** They keep their chunks until the end of the tick, when what comes after them has asked for its own. */
    private final List<Journey> ended = new ArrayList<>();

    /** How many have begun to load and aren't closed. */
    private int started;
    private int tick;

    /** When the tick's time for copying is over, or 0 before the first copy in it. */
    private long captureDeadline;
    private boolean warnedOfFullPool;

    private long departed;
    private long built;
    private long dropped;
    private long refused;

    /**
     * @param gate      what each search that begins has to pass
     * @param isPresent whether a traveller is alive and in the level
     * @param isFrozen  whether a traveller can't say that it is still in the portal, because it doesn't tick
     */
    Journeys(ArrivalHost host, TurnPool pool, Supplier<TravelGate> gate, Predicate<T> isPresent,
             Predicate<T> isFrozen) {
        this.host = host;
        this.pool = pool;
        this.gate = gate;
        this.isPresent = isPresent;
        this.isFrozen = isFrozen;
    }

    TravelProgress progress() {
        return new TravelProgress(this.journeys.size(), this.departed, this.built, this.dropped, this.refused);
    }

    /** The journey of a traveller who is in the portal in this tick, or null if it has none yet. */
    @Nullable Journey ask(T traveller) {
        Journey journey = this.journeys.get(traveller);
        if (journey != null) {
            journey.lastTick = this.tick;
        }
        return journey;
    }

    /** The journey of a traveller who wants to leave from there, which begins if none can be gone on with. */
    Journey resume(T traveller, UUID id, Departure departure) {
        Journey journey = this.ask(traveller);
        return journey != null && journey.beginsAt(departure) && this.isUsable(journey) ? journey
                : this.begin(traveller, id, departure);
    }

    /**
     * False if it needs a place for a new portal and the border has moved away from its exit. Until it has looked for a
     * portal that doesn't matter: it may find one, and a border that goes on moving can't keep it from that.
     */
    private boolean isUsable(Journey journey) {
        return journey.portal != null || journey.stage == Stage.QUEUED || journey.stage == Stage.LOOKING
                || this.host.isInReach(journey.departure.exit());
    }

    /** Begins a journey in place of the one that the traveller may have had. */
    Journey begin(T traveller, UUID id, Departure departure) {
        Journey old = this.journeys.remove(traveller);
        if (old != null) {
            this.dropped++;
            this.ended.add(old);
        }

        Journey journey = new Journey(id, departure);
        if (old != null) {
            // Or else nobody would notice that the traveller was moved out of the portal in the same tick.
            journey.heldAt = old.heldAt;
        }
        journey.lastTick = this.tick;
        this.journeys.put(traveller, journey);
        return journey;
    }

    /**
     * Whether the traveller can go at this moment. If the world has changed since the journey was prepared, it goes on
     * from there, and the answer is no.
     */
    boolean confirm(Journey journey) {
        if (journey.stage != Stage.READY) {
            return false;
        }

        if (journey.portal != null) {
            if (this.host.isPortal(journey.portal)) {
                return true;
            }
            journey.noPortals.add(journey.portal);
            this.look(journey);
            return false;
        }
        // Somebody may have built one meanwhile.
        if (this.closestPortal(journey) != null) {
            this.look(journey);
            return false;
        }

        SiteTurn found = Objects.requireNonNull(journey.search, "no search").turn();
        if (!this.host.isUnchanged(Objects.requireNonNull(found.site(), "no site"), found.terrain())) {
            this.beginCapture(journey);
            return false;
        }
        return true;
    }

    /** The others look for it before they build one of their own. */
    void portalBuilt() {
        this.built++;
    }

    /** When the traveller goes, which it does once. */
    void depart(T traveller) {
        this.ended.add(Objects.requireNonNull(this.journeys.remove(traveller), "no journey"));
        this.departed++;
    }

    /** When the traveller hears that it can't go. */
    void giveUp(T traveller) {
        this.ended.add(Objects.requireNonNull(this.journeys.remove(traveller), "no journey"));
    }

    /** After all travellers have asked: forgets those that left, and goes on with the others. */
    void endTick() {
        this.captureDeadline = 0;
        ObjectIterator<Reference2ObjectMap.Entry<T, Journey>> present =
                this.journeys.reference2ObjectEntrySet().iterator();
        while (present.hasNext()) {
            Reference2ObjectMap.Entry<T, Journey> entry = present.next();
            T traveller = entry.getKey();
            Journey journey = entry.getValue();
            if (!this.isPresent.test(traveller)
                    || this.tick - journey.lastTick > PATIENCE_TICKS && !this.isFrozen.test(traveller)) {
                this.dropped++;
                this.end(journey);
                present.remove();
                continue;
            }
            if (journey.stage == Stage.QUEUED && this.started < MAX_STARTED) {
                this.started++;
                journey.reach = this.host.loadReach(journey.departure.exit());
                journey.stage = Stage.LOOKING;
            }

            Stage before;
            do {
                before = journey.stage;
                this.advance(journey);
            } while (journey.stage != before);
        }

        this.ended.forEach(this::end);
        this.ended.clear();
        this.tick++;
    }

    private void advance(Journey journey) {
        switch (journey.stage) {
            case LOOKING -> {
                if (this.isLoaded(journey, journey.reach)) {
                    this.look(journey);
                }
            }
            case APPROACHING -> {
                if (!this.isLoaded(journey, journey.surroundings)) {
                    return;
                }
                if (journey.portal != null) {
                    journey.stage = Stage.READY;
                } else {
                    this.beginCapture(journey);
                }
            }
            case CAPTURING -> this.capture(journey);
            case SEARCHING -> this.search(journey);
            case QUEUED, READY, REFUSED -> {
            }
        }
    }

    private boolean isLoaded(Journey journey, @Nullable ChunkLoad load) {
        return switch (Objects.requireNonNull(load, "nothing was asked for").state()) {
            case RUNNING -> false;
            case SUCCESS -> true;
            case FAILED, CANCELLED -> {
                this.refuse(journey, "the chunks there can't be loaded");
                yield false;
            }
        };
    }

    /** Looks for a portal, and loads its surroundings or those of the place without one. */
    private void look(Journey journey) {
        journey.endSearch();
        journey.knownPortals = this.built;
        BlockPos exit = journey.departure.exit();
        journey.portal = this.closestPortal(journey);
        if (journey.portal == null && !journey.departure.mayBuild()) {
            journey.stage = Stage.REFUSED;
            return;
        }

        // Before the old ones go, which are often the same.
        ChunkLoad old = journey.surroundings;
        journey.surroundings = this.host.loadSurroundings(journey.portal == null ? exit : journey.portal);
        if (old != null) {
            old.close();
        }
        journey.stage = Stage.APPROACHING;
    }

    private @Nullable BlockPos closestPortal(Journey journey) {
        // Somebody may have built one there since.
        journey.noPortals.removeIf(this.host::isPortal);
        return this.host.closestPortal(journey.departure.exit(), journey.noPortals);
    }

    /** Goes on to a portal that another traveller got since this one looked for one. Most are too far away for that. */
    private boolean takesBuiltPortal(Journey journey) {
        if (journey.knownPortals == this.built) {
            return false;
        }
        journey.knownPortals = this.built;
        if (this.closestPortal(journey) == null) {
            return false;
        }
        this.look(journey);
        return true;
    }

    private void beginCapture(Journey journey) {
        journey.endSearch();
        journey.capture = this.host.capture(journey.departure.exit());
        journey.stage = Stage.CAPTURING;
    }

    private void capture(Journey journey) {
        if (this.takesBuiltPortal(journey)) {
            return;
        }

        SiteCapture capture = Objects.requireNonNull(journey.capture, "no copy has begun");
        while (this.hasCaptureTime()) {
            SiteTerrain terrain = capture.advance();
            if (terrain != null) {
                journey.capture = null;
                journey.search = new Search(
                        new SiteTurn(journey.traveller, terrain, journey.departure, this.gate.get()), null);
                journey.stage = Stage.SEARCHING;
                return;
            }
        }
    }

    private boolean hasCaptureTime() {
        long now = System.nanoTime();
        if (this.captureDeadline == 0) {
            this.captureDeadline = now + CAPTURE_NANOS;
            return true;
        }
        return now - this.captureDeadline < 0;
    }

    private void search(Journey journey) {
        if (this.takesBuiltPortal(journey)) {
            return;
        }

        SiteTurn turn = Objects.requireNonNull(journey.search, "no search has begun").turn();
        if (journey.search.handle() == null) {
            // Not BACKGROUND: generation may take all of those workers for longer.
            int home = Math.floorMod(journey.traveller.hashCode(), this.pool.workerCount());
            TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, home, turn);
            if (handle == null) {
                this.warnOfFullPool();
                return;
            }
            journey.search = new Search(turn, handle);
            handle.signal();
        }
        if (!turn.isDone()) {
            return;
        }

        if (turn.site() == null) {
            this.refuse(journey, "there is no place for a portal");
        } else {
            journey.stage = Stage.READY;
        }
    }

    private void warnOfFullPool() {
        if (!this.warnedOfFullPool && !this.pool.isClosed()) {
            this.warnedOfFullPool = true;
            LOGGER.warn("Vanadium's workers are full. Travellers in Nether portals wait for room to look for the place "
                    + "of a new portal");
        }
    }

    private void refuse(Journey journey, String reason) {
        LOGGER.error("{} can't leave through the portal at {}: {}, near {} on the other side", journey.traveller,
                journey.departure.corner().toShortString(), reason, journey.departure.exit().toShortString());
        this.refused++;
        journey.stage = Stage.REFUSED;
    }

    private void end(Journey journey) {
        if (journey.stage != Stage.QUEUED) {
            this.started--;
        }
        journey.close();
    }

    /** Lets go of all chunks without waiting for a turn. Calling it again does nothing. */
    @Override
    public void close() {
        this.journeys.values().forEach(this::end);
        this.journeys.clear();
        this.ended.forEach(this::end);
        this.ended.clear();
    }
}
