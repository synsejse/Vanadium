package com.synsenetwork.vanadium.furnace;

import com.synsenetwork.vanadium.inventory.ItemIdentities;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnClock;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.HashCommon;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * Exchanges one level's live furnaces with the states that their turns work on. Knows no level, so that tests need
 * none. Server thread, which never waits here: what can't be published is tried again in the next tick.
 *
 * <p>The turns go on from what they have published, however much of it is installed. The live furnace gets the
 * difference: what was used since the last installation is taken from what it has now, and the results are added. So a
 * player or a hopper can change the slots meanwhile, and no item is lost or doubled. Only if what was used is gone, or
 * the results don't fit, has none of it happened. In both cases the turns go on from what is there then.
 */
final class FurnaceMirrors {
    /** What became of one tick of a furnace. */
    enum Tick {
        /** Its turns did or will do it. */
        DONE,
        /** It has no turns and needs none, nor any other tick, until somebody touches it. */
        RESTING,
        /** Vanilla has to do it. */
        VANILLA
    }

    /** A worker that is about to fail, or a save cut, can come between. */
    private static final int MAX_ATTEMPTS = 16;

    private final int dimension;
    private final FurnaceHost host;
    private final Slots slots;
    private final Publisher publisher;
    private final Plan plan;
    private final TurnPool turns;
    private final FurnaceWorkers workers;
    private final ItemIdentities identities;

    /** By packed block position. */
    private final Long2ObjectOpenHashMap<MirroredFurnace> furnaces = new Long2ObjectOpenHashMap<>();

    /** Empty between two calls of {@link #sweep}. */
    private final List<MirroredFurnace> leaving = new ArrayList<>();

    private boolean full;

    private final LongAdder smelted = new LongAdder();
    private final LongAdder refused = new LongAdder();

    /** @param identities also those of what {@code host} returns */
    FurnaceMirrors(int dimension, FurnaceHost host, ItemIdentities identities, Publications publications,
                   Publisher publisher, TurnPool turns, TurnClock clock, Predicate<Plan> running) {
        this.dimension = dimension;
        this.host = host;
        this.identities = identities;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.plan = publications.newPlan();
        this.turns = turns;

        List<Plan> plans = new ArrayList<>();
        for (int i = 0; i < turns.workerCount(); i++) {
            plans.add(publications.newPlan());
        }
        this.workers = new FurnaceWorkers(publications, List.copyOf(plans), clock, running);
    }

    /** For tests: every turn from now on passes this gate. */
    void setGate(FurnaceGate gate) {
        this.workers.gate = gate;
    }

    /** Any thread. */
    FurnaceProgress progress() {
        return new FurnaceProgress(this.smelted.sum(), this.refused.sum());
    }

    /** Whether the pool had no room for a furnace, which vanilla ticks until somebody touches it. */
    boolean isFull() {
        return this.full;
    }

    /** The furnace at a packed block position, or null if it has no turns. */
    @Nullable MirroredFurnace find(long position) {
        return this.furnaces.get(position);
    }

    /**
     * The tick of a live furnace.
     *
     * @param position packed block position
     * @param now      the clock's slot
     */
    Tick tick(long position, FurnaceAccess live, long now, long gameTime) {
        MirroredFurnace furnace = this.furnaces.get(position);
        if (furnace != null && (furnace.releasing || furnace.live != live)) {
            if (!this.release(furnace)) {
                return Tick.VANILLA;
            }
            furnace = null;
        }
        if (furnace == null) {
            return this.begin(position, live, now, gameTime);
        }

        furnace.tickedAt = gameTime;
        if (!this.exchange(furnace, now)) {
            this.release(furnace);
            live.vanadium$refuse(this.host.version());
            return Tick.VANILLA;
        }
        // What the installation set off can have changed the furnace again.
        if (live.vanadium$isTouched() || furnace.slot.observe().value() != furnace.installed
                || !furnace.installed.isRestingAt(furnace.shownAt)) {
            return Tick.DONE;
        }
        return this.release(furnace) ? Tick.RESTING : Tick.DONE;
    }

    /** Gives the furnace turns if there is something to do for them. */
    private Tick begin(long position, FurnaceAccess live, long now, long gameTime) {
        int version = this.host.version();
        if (live.vanadium$isCold()) {
            live.vanadium$settle();
            return Tick.RESTING;
        }
        if (live.vanadium$refusedVersion() == version) {
            return Tick.VANILLA;
        }

        FurnaceTimers timers = live.vanadium$timers();
        FurnaceContents contents = FurnaceContents.of(live, this.identities);
        FurnaceSupplies supplies = timers.isOrdinary() ? this.host.find(live, contents) : null;
        if (supplies == null) {
            live.vanadium$refuse(version);
            return Tick.VANILLA;
        }

        // The tick of this slot is the first that is theirs.
        FurnaceState state = supplies.begin(now - 1, contents, timers);
        live.vanadium$settle();
        if (state.isRestingAt(now - 1)) {
            return Tick.RESTING;
        }

        Slot<FurnaceState> slot = this.slots.slot(new SlotKey<>(this.dimension, FurnaceTurn.KIND, position));
        int home = Math.floorMod(HashCommon.mix(position), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, new FurnaceTurn(this.workers, slot));
        if (handle == null) {
            this.full = true;
            this.slots.forget(slot);
            live.vanadium$refuse(version);
            return Tick.VANILLA;
        }
        if (!this.create(slot, state)) {
            handle.retire();
            this.slots.forget(slot);
            return Tick.VANILLA;
        }

        MirroredFurnace furnace = new MirroredFurnace(live, handle, slot, state, supplies);
        furnace.tickedAt = gameTime;
        this.furnaces.put(position, furnace);
        handle.signal();
        return Tick.DONE;
    }

    private boolean create(Slot<FurnaceState> slot, FurnaceState state) {
        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            this.plan.clear();
            this.plan.create(this.plan.require(slot), state);
            if (this.publish()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Installs what the turns have done, and tells them what somebody else has changed. Returns false if only vanilla
     * can go on with what is in the furnace.
     */
    private boolean exchange(MirroredFurnace furnace, long now) {
        FurnaceState ahead = Objects.requireNonNull(furnace.slot.observe().value(), "the furnace has no state");
        boolean current = furnace.supplies.version() == this.host.version();
        if (current && ahead == furnace.installed && !furnace.live.vanadium$isTouched()) {
            furnace.show(now);
            return true;
        }

        if (current && furnace.hasShownTimers() && furnace.hasInstalledContents()) {
            furnace.live.vanadium$settle();
            this.install(furnace, furnace.installed.contents(), ahead, ahead.contents(), ahead, now);
            return true;
        }
        return this.recapture(furnace, now);
    }

    /**
     * Begins a new life of the furnace's state with what is there now, and with what the turns did before that as far
     * as it is still possible. Returns false if vanilla has to go on.
     */
    private boolean recapture(MirroredFurnace furnace, long now) {
        FurnaceAccess live = furnace.live;
        FurnaceTimers timers = live.vanadium$timers();
        if (!timers.isOrdinary()) {
            return false;
        }
        live.vanadium$settle();
        int version = this.host.version();
        FurnaceContents before = FurnaceContents.of(live, this.identities);
        boolean canInstall = furnace.supplies.version() == version && furnace.hasShownTimers();

        for (int i = 0; i < MAX_ATTEMPTS; i++) {
            Image<FurnaceState> image = furnace.slot.observe();
            FurnaceState ahead = Objects.requireNonNull(image.value(), "the furnace has no state");
            FurnaceContents after = canInstall ? before.afterWork(furnace.installed.contents(), ahead.contents(),
                    furnace.supplies.recipe()) : null;
            FurnaceContents contents = after == null ? before : after;
            FurnaceSupplies supplies = furnace.supplies.covers(version, contents) ? furnace.supplies
                    : this.host.find(live, contents);
            if (supplies == null) {
                return false;
            }

            // What was changed counts from this tick on. An event that is late by then is not made up for, or an
            // ingredient could have cooked before it was there.
            long start = Math.max(now - 1, after == null ? furnace.shownAt : ahead.slot());
            FurnaceState state = supplies.begin(start, contents, after == null ? timers : ahead.timersAt(start));
            this.plan.clear();
            this.plan.create(image, state);
            if (!this.publish()) {
                continue;
            }

            if (after == null) {
                this.refuse(furnace, ahead);
                furnace.installed = state;
                furnace.supplies = supplies;
                furnace.show(now);
            } else {
                this.install(furnace, before, ahead, after, state, now);
                furnace.supplies = supplies;
            }
            furnace.handle.signal();
            return true;
        }

        live.vanadium$touch();
        return true;
    }

    /**
     * Puts into the live furnace what the turns have done.
     *
     * @param before what it has
     * @param ahead  how far the turns are
     * @param after  what it has with that
     * @param state  what the turns go on from: {@code ahead}, or a new life with {@code after}
     */
    private void install(MirroredFurnace furnace, FurnaceContents before, FurnaceState ahead, FurnaceContents after,
                         FurnaceState state, long now) {
        FurnaceAccess live = furnace.live;
        boolean wasLit = furnace.installed.isLit();
        int cooked = ahead.smelted() - furnace.installed.smelted();

        // All of it before anyone hears of it.
        furnace.write(before, after);
        if (cooked > 0) {
            live.vanadium$addRecipeUses(Objects.requireNonNull(furnace.supplies.recipeKey(), "cooked by no recipe"),
                    cooked);
            this.smelted.add(cooked);
        }
        furnace.installed = state;
        live.vanadium$setTimers(state.timersAt(now));
        furnace.shownAt = now;

        if (wasLit != ahead.isLit()) {
            this.host.showFire(live, ahead.isLit());
        }
        if (wasLit != ahead.isLit() || !after.equals(before)) {
            this.host.noteChange(live);
        }
    }

    private void refuse(MirroredFurnace furnace, @Nullable FurnaceState ahead) {
        if (ahead != null && ahead != furnace.installed) {
            this.refused.increment();
        }
    }

    /**
     * Ends the furnace's turns and gives it back to vanilla. What they did without its being installed never happened.
     * Returns false if what they published is still there, and {@link #sweep} has to go on.
     */
    private boolean release(MirroredFurnace furnace) {
        if (this.furnaces.get(furnace.position()) != furnace) {
            return true;
        }
        if (!furnace.releasing) {
            furnace.releasing = true;
            furnace.handle.retire();
            this.refuse(furnace, furnace.slot.observe().value());
        }

        for (int i = 0; i < MAX_ATTEMPTS && furnace.slot.observe().isPresent(); i++) {
            this.plan.clear();
            Image<FurnaceState> image = this.plan.require(furnace.slot);
            this.plan.retire(image);
            this.publish();
        }
        // A last turn that planned before that can still have its claim here, only to give it up.
        if (!this.slots.forget(furnace.slot)) {
            return false;
        }
        this.furnaces.remove(furnace.position());
        return true;
    }

    /** When the live furnace leaves its place. */
    void forget(long position, FurnaceAccess live) {
        MirroredFurnace furnace = this.furnaces.get(position);
        if (furnace != null && furnace.live == live) {
            this.release(furnace);
        }
    }

    /** After the level's furnaces have ticked: releases those that haven't. */
    void sweep(long gameTime) {
        for (MirroredFurnace furnace : this.furnaces.values()) {
            if (furnace.releasing || furnace.tickedAt != gameTime) {
                this.leaving.add(furnace);
            }
        }
        for (MirroredFurnace furnace : this.leaving) {
            this.release(furnace);
        }
        this.leaving.clear();
    }

    /** Ends all turns without publishing anything: the published state goes with the server. */
    void close() {
        for (MirroredFurnace furnace : this.furnaces.values()) {
            furnace.handle.retire();
        }
        this.furnaces.clear();
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        // Lets go of the images.
        this.plan.clear();
        return applied;
    }
}
