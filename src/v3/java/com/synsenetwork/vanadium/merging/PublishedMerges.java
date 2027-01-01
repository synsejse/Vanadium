package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Publisher;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.publication.Slots;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * The published items of one level, their searches, and what becomes of the merges that these decide. Knows nothing of
 * a live world, so that tests need none. Host, except {@link #progress}.
 *
 * <p>An item is published from its first search until it merges with nothing any more or goes. Two change it: a turn
 * reserves it with the others of a merge, and the host does everything else. So no other merge has a reserved item
 * before the host has done this one to the live items, or has refused it because one of them is no longer as published.
 * Either way the host then publishes those that are left as they are, and they search again.
 *
 * <p>Searches wait in the order in which they were asked for, each item once. Some at a time have a turn. One that
 * takes long keeps its turn and reserves nothing, so the items that it looks at merge without it.
 */
final class PublishedMerges<E> implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Searches that have a turn or its answer at a time. Chosen, not measured. */
    static final int MAX_SEARCHES = 128;

    /** Only a save cut makes the host plan again where no turn can interfere, and cuts come one at a time. */
    private static final int MAX_ATTEMPTS = 16;

    /** What the host keeps of a published item. */
    private static final class Member<E> {
        private final E entity;
        private final Slot<MergeItem> slot;

        /** What the host published last, which a turn may have reserved since, and the live stack at that time. */
        private MergeItem item;
        private Object stack;

        /** Whether a search of it has a turn, and whether another was asked for since. */
        private boolean searching;
        private boolean askedAgain;

        private Member(E entity, Slot<MergeItem> slot, MergeItem item, Object stack) {
            this.entity = entity;
            this.slot = slot;
            this.item = item;
            this.stack = stack;
        }
    }

    private final int dimension;
    private final Publications publications;
    private final Slots slots;
    private final Publisher publisher;
    private final TurnPool turns;
    private final MergeHost<E> host;
    private final MergeCells cells;
    private final Plan plan;

    private final Reference2ObjectOpenHashMap<E, Member<E>> members = new Reference2ObjectOpenHashMap<>();

    /** The same by their slots, for what comes back from turns. */
    private final Reference2ObjectOpenHashMap<Slot<MergeItem>, Member<E>> bySlot =
            new Reference2ObjectOpenHashMap<>();

    /** Those that want to search, the oldest first. None of them is {@link Member#searching}. */
    private final ReferenceLinkedOpenHashSet<Member<E>> waiting = new ReferenceLinkedOpenHashSet<>();

    /** No longer members, but a turn kept the host from taking them away. */
    private final ArrayDeque<Member<E>> unretired = new ArrayDeque<>();

    /** Searches that the host hasn't ended, at most {@link #MAX_SEARCHES}. */
    private final Reference2ObjectOpenHashMap<MergeTurn, TurnHandle> searches = new Reference2ObjectOpenHashMap<>();

    /** From the turns to the host: those of {@link #searches} that are done. */
    private final Queue<MergeTurn> finished = new ConcurrentLinkedQueue<>();

    /** Of the searches that begin from now on. */
    private MergeGate gate = MergeGate.OPEN;

    private long lastNumber;
    private boolean warnedOfFullPool;
    private boolean closed;

    private final MergeCounters counters = new MergeCounters();

    /** @param dimension the server's number for the level in the keys of its slots */
    PublishedMerges(int dimension, Publications publications, Publisher publisher, TurnPool turns,
                    MergeHost<E> host) {
        this.dimension = dimension;
        this.publications = publications;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.turns = turns;
        this.host = host;
        this.cells = new MergeCells(this.slots, dimension);
        this.plan = publications.newPlan();
    }

    /** For tests: every search that begins from now on passes this gate. */
    void setGate(MergeGate gate) {
        this.gate = gate;
    }

    /** Any thread. */
    MergeProgress progress() {
        return this.counters.progress();
    }

    /** For tests: whether no search waits, runs or has been answered without the host looking at it. */
    boolean isIdle() {
        return this.searches.isEmpty() && this.waiting.isEmpty();
    }

    /** Has a turn look for others that the item can merge with. Nothing happens if it merges with nothing. */
    void ask(E entity) {
        if (this.closed) {
            return;
        }

        Member<E> member = this.members.get(entity);
        if (member == null) {
            member = this.join(entity);
        } else if (!this.refresh(member)) {
            return;
        }
        if (member != null) {
            this.requestSearch(member);
            this.sendWaiting();
        }
    }

    /** In each tick of an item: others have to find it where it is, with what it has. */
    void track(E entity) {
        Member<E> member = this.members.get(entity);
        if (member != null && (this.host.stackOf(entity) != member.stack || !this.host.isNear(entity, member.item))) {
            this.refresh(member);
        }
    }

    /** When an item goes. A merge that has it is refused. Nothing happens if it isn't published. */
    void remove(E entity) {
        Member<E> member = this.members.get(entity);
        if (member != null) {
            this.leave(member);
        }
    }

    private @Nullable Member<E> join(E entity) {
        MergeItem item = this.host.capture(entity);
        if (item == null) {
            return null;
        }

        // A number of its own: an item that is loaded again must not meet what is left of the last time.
        Slot<MergeItem> slot = this.slots.slot(new SlotKey<>(this.dimension, MergeItem.KIND, ++this.lastNumber));
        int attempt = 0;
        do {
            this.plan.clear();
            this.plan.create(this.plan.require(slot), item);
            this.cells.stage(this.plan, slot, null, item);
        } while (this.mustRetry(++attempt));

        Member<E> member = new Member<>(entity, slot, item, this.host.stackOf(entity));
        this.members.put(entity, member);
        this.bySlot.put(slot, member);
        return member;
    }

    /**
     * Publishes the item as it is now, unless a merge has it, which ends with the same. If a turn is about to reserve
     * it, the next tick tries again. False if the item merges with nothing any more, and is no member after this.
     */
    private boolean refresh(Member<E> member) {
        MergeItem item = this.host.capture(member.entity);
        if (item == null) {
            this.leave(member);
            return false;
        }
        if (item.equals(member.item) && this.host.stackOf(member.entity) == member.stack) {
            return true;
        }

        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<MergeItem> image = this.plan.require(member.slot);
            if (Objects.requireNonNull(image.value()).reserved()) {
                break;
            }
            this.stageUpdate(member, image, item);
            if (this.publish()) {
                this.noteUpdate(member, item);
                break;
            }
        }
        this.plan.clear();
        return true;
    }

    /** Ends the reservation of an item that the host has looked at. False like {@link #refresh}. */
    private boolean release(Member<E> member) {
        MergeItem item = this.host.capture(member.entity);
        if (item == null) {
            this.leave(member);
            return false;
        }

        int attempt = 0;
        do {
            this.plan.clear();
            this.stageUpdate(member, this.plan.require(member.slot), item);
        } while (this.mustRetry(++attempt));
        this.noteUpdate(member, item);
        return true;
    }

    private void stageUpdate(Member<E> member, Image<MergeItem> image, MergeItem item) {
        this.plan.update(image, item);
        this.cells.stage(this.plan, member.slot, member.item, item);
    }

    private void noteUpdate(Member<E> member, MergeItem item) {
        this.cells.forgetEmpty(member.slot, member.item);
        member.item = item;
        member.stack = this.host.stackOf(member.entity);
    }

    private void leave(Member<E> member) {
        this.members.remove(member.entity);
        this.bySlot.remove(member.slot);
        this.waiting.remove(member);
        if (!this.closed && !this.tryRetire(member)) {
            this.unretired.add(member);
        }
    }

    /** Also takes away an item that is reserved. */
    private boolean tryRetire(Member<E> member) {
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            this.plan.clear();
            this.plan.retire(this.plan.require(member.slot));
            this.cells.stage(this.plan, member.slot, member.item, null);
            if (this.publish()) {
                this.slots.forget(member.slot);
                this.cells.forgetEmpty(member.slot, member.item);
                return true;
            }
        }
        return false;
    }

    private void requestSearch(Member<E> member) {
        if (member.searching) {
            member.askedAgain = true;
        } else {
            this.waiting.add(member);
        }
    }

    /** Gives turns to those that wait, as far as there is room. */
    private void sendWaiting() {
        while (this.searches.size() < MAX_SEARCHES && !this.waiting.isEmpty()) {
            Member<E> member = this.waiting.first();
            MergeTurn turn = new MergeTurn(member.slot, this.cells, this.publications, this.gate, this.finished,
                    this.counters);
            int home = (int) (member.slot.key().low() % this.turns.workerCount());
            TurnHandle handle = this.turns.admit(TurnPriority.ORDINARY, home, turn);
            if (handle == null) {
                if (!this.warnedOfFullPool && !this.turns.isClosed()) {
                    this.warnedOfFullPool = true;
                    LOGGER.warn("Vanadium's workers are full. Items on the ground wait for room to merge");
                }
                return;
            }

            this.waiting.removeFirst();
            member.searching = true;
            this.searches.put(turn, handle);
            this.counters.submitted.increment();
            handle.signal();
        }
    }

    /**
     * Does to the live items what the turns have decided. Waits for nothing: an answer that isn't there yet is left for
     * the next call, and searches that begin here are answered no earlier than that.
     */
    void settle() {
        if (this.closed) {
            return;
        }

        for (int i = this.unretired.size(); i > 0; i--) {
            Member<E> member = this.unretired.remove();
            if (!this.tryRetire(member)) {
                this.unretired.add(member);
            }
        }

        // What a merge sets off can begin searches, and those answered meanwhile are for the next call.
        for (int left = this.finished.size(); left > 0; left--) {
            MergeTurn turn = this.finished.remove();
            this.searches.remove(turn);
            this.endSearch(turn);
        }
        this.sendWaiting();
    }

    private void endSearch(MergeTurn turn) {
        Member<E> asker = this.bySlot.get(turn.slot());
        if (asker != null) {
            asker.searching = false;
            if (asker.askedAgain || turn.isContested()) {
                asker.askedAgain = false;
                this.waiting.add(asker);
            }
        }
        Merge merge = turn.merge();
        if (merge != null) {
            this.land(merge);
        }
    }

    private void land(Merge merge) {
        List<Member<E>> participants = new ArrayList<>(merge.participants().size());
        for (Slot<MergeItem> slot : merge.participants()) {
            Member<E> member = this.bySlot.get(slot);
            if (member != null) {
                participants.add(member);
            }
        }

        if (participants.size() == merge.participants().size() && this.isPossible(merge, participants)) {
            E survivor = participants.getFirst().entity;
            for (int i = 1; i < participants.size(); i++) {
                this.host.merge(survivor, participants.get(i).entity);
            }
            this.counters.landed.increment();
            this.counters.absorbed.add(participants.size() - 1);
        } else {
            this.counters.refused.increment();
        }

        for (Member<E> member : participants) {
            // Those that went have left by now.
            if (this.bySlot.get(member.slot) == member && this.release(member)) {
                this.requestSearch(member);
            }
        }
    }

    /** Whether all live items are still as the merge was decided for, and near the one that asked. */
    private boolean isPossible(Merge merge, List<Member<E>> participants) {
        E asker = this.bySlot.get(merge.asker()).entity;
        for (Member<E> member : participants) {
            if (this.host.stackOf(member.entity) != member.stack || !this.host.isExactly(member.entity, member.item)
                    || member.entity != asker && !this.host.reaches(asker, member.entity)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Ends the searches and forgets everything. What isn't landed has not happened: the live items are complete. What
     * is published goes with the server, as in its other slots. A turn that runs is its search's last and ends unheard,
     * and one that waits doesn't begin. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (TurnHandle handle : this.searches.values()) {
            handle.retire();
        }
        this.searches.clear();
        this.members.clear();
        this.bySlot.clear();
        this.waiting.clear();
        this.unretired.clear();
        this.finished.clear();
        this.gate = MergeGate.OPEN;
    }

    /** Publishes a plan that no turn can interfere with. True if nothing happened and it has to be made again. */
    private boolean mustRetry(int attempt) {
        if (this.publish()) {
            return false;
        }
        if (attempt == MAX_ATTEMPTS) {
            throw new IllegalStateException("an item could not be published in " + MAX_ATTEMPTS + " attempts");
        }
        return true;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        // Lets go of the images.
        this.plan.clear();
        return applied;
    }
}
