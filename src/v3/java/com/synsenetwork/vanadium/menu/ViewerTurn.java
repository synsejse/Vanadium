package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Objects;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * One player's clicks in the menus of one level. A turn works them out in their order, each with a plan of its own,
 * from published state alone. Two viewers of one container meet in its slot, where the later one decides again.
 * {@link PublishedMenus} gives it clicks and ends them.
 */
final class ViewerTurn implements Turn {
    /** Clicks that are open, and likewise those that no turn has looked at, at a time. Chosen, not measured. */
    static final int MAX_OPEN = 16;

    private static final MenuPart[] NO_PARTS = new MenuPart[0];

    final UUID id;

    private final Publications publications;
    private final LongAdder decided;
    private final LongAdder retried;

    /** The turn's. */
    private final Plan plan;

    private final Queue<OpenClick> inbox = new ConcurrentLinkedQueue<>();

    /** At least as many as are in {@link #inbox}. Only the host adds to it. */
    private final AtomicInteger queued = new AtomicInteger();

    /** The rest is the host's. */
    private @Nullable TurnHandle handle;

    /** The live menu that {@link #parts} are of, or null if none is published. */
    @Nullable Object menu;
    MenuPart[] parts = NO_PARTS;

    /** What hasn't ended, oldest first. */
    final ArrayDeque<OpenClick> open = new ArrayDeque<>();

    /**
     * @param decided counts published clicks
     * @param retried counts attempts that failed
     */
    ViewerTurn(UUID id, Publications publications, LongAdder decided, LongAdder retried) {
        this.id = id;
        this.publications = publications;
        this.decided = decided;
        this.retried = retried;
        this.plan = publications.newPlan();
    }

    /** Host, once, before the first click. */
    void begin(TurnHandle handle) {
        this.handle = handle;
    }

    /** Host. A turn that is stuck can hold as many clicks that have ended meanwhile. */
    boolean hasRoom() {
        return this.open.size() < MAX_OPEN && this.queued.get() < MAX_OPEN;
    }

    /** Host, if there {@linkplain #hasRoom is room}. */
    void submit(OpenClick click) {
        this.open.add(click);
        this.queued.incrementAndGet();
        this.inbox.add(click);
        Objects.requireNonNull(this.handle).signal();
    }

    /** Host. Once no click is open. */
    void forgetMenu() {
        this.menu = null;
        this.parts = NO_PARTS;
    }

    /** Host. No turn begins after this. */
    void endTurns() {
        Objects.requireNonNull(this.handle).retire();
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        // A click arriving during this turn signals the next one.
        for (int remaining = this.queued.get(); remaining > 0; remaining--) {
            OpenClick click = this.inbox.peek();
            if (click == null) {
                return;
            }
            boolean settled = this.decide(click, worker);
            // Lets go of the images.
            this.plan.clear();
            if (!settled) {
                this.retried.increment();
                handle.signal();
                return;
            }

            this.inbox.remove();
            this.queued.decrementAndGet();
        }
    }

    /** One attempt. False if nothing was published and it has to be made again. */
    private boolean decide(OpenClick open, int worker) {
        this.plan.clear();
        MenuPart[] parts = open.parts;
        @Nullable HeldSlots[] before = new HeldSlots[parts.length];
        long[] revisions = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            revisions[i] = ClickResult.UNTOUCHED;
            if (!open.click.touches(i, parts.length)) {
                continue;
            }
            Image<HeldSlots> image = this.plan.require(parts[i].slot);
            if (!image.isPresent()) {
                // The host has ended the click, and nobody brings the part back.
                return true;
            }
            before[i] = image.value();
            revisions[i] = image.revision();
        }

        MenuDraft draft = new MenuDraft(before);
        ClickRules.apply(open.click, draft);
        for (int i = 0; i < parts.length; i++) {
            if (before[i] != null && draft.part(i) != before[i]) {
                this.plan.update(this.plan.require(parts[i].slot), draft.part(i));
            }
        }
        open.gate.decided(this.id);

        if (this.publications.publisher(worker).publish(this.plan) == PublishResult.RETRY) {
            return false;
        }
        open.result = new ClickResult(draft.changes(), draft.search(), revisions);
        this.decided.increment();
        return true;
    }

    @Override
    public String toString() {
        return "menu clicks of " + this.id;
    }
}
