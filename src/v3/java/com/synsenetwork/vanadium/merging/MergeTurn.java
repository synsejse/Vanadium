package com.synsenetwork.vanadium.merging;

import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.turn.Turn;
import com.synsenetwork.vanadium.turn.TurnHandle;
import it.unimi.dsi.fastutil.HashCommon;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Queue;

/**
 * One item's search for others that it can be one stack with, from published state alone. It reserves those that it
 * takes, in a plan that changes them and depends on nothing else. So two searches meet only if they want the same item,
 * and then one of them has it.
 *
 * <p>The largest stack stays, and of equal ones not the asker, as in vanilla. Vanilla gets to the same result through
 * the asker, which takes the smaller ones and then goes into the larger one.
 */
final class MergeTurn implements Turn {
    /** Items that one merge takes besides the asker. The one that stays looks for more. Chosen, not measured. */
    static final int MAX_PARTNERS = 15;

    /** Items that one turn looks at before others get the worker. Chosen, not measured. */
    static final int MAX_EXAMINED = 256;

    /** After so many the item goes to the back of the queue. With each failure somebody else got on with an item. */
    private static final int MAX_ATTEMPTS = 8;

    private final Slot<MergeItem> slot;
    private final MergeCells cells;
    private final Publications publications;
    private final MergeGate gate;
    private final Queue<MergeTurn> finished;
    private final MergeCounters counters;

    /** Of the current attempt: null before it begins. */
    private @Nullable Image<MergeItem> asker;
    private List<MergeCell> around = List.of();
    /** Those that fit, each slot once. */
    private final List<Image<MergeItem>> partners = new ArrayList<>();

    /** Which of {@link #around} is next, and how many of its items have been looked at. */
    private int cell;
    private int examined;
    private int attempts;

    /** The answer. Written before the turn is in {@link #finished}. */
    private @Nullable Merge merge;
    private boolean contested;

    /**
     * @param slot     the asking item's
     * @param finished where the turn puts itself once it is done
     */
    MergeTurn(Slot<MergeItem> slot, MergeCells cells, Publications publications, MergeGate gate,
              Queue<MergeTurn> finished, MergeCounters counters) {
        this.slot = slot;
        this.cells = cells;
        this.publications = publications;
        this.gate = gate;
        this.finished = finished;
        this.counters = counters;
    }

    Slot<MergeItem> slot() {
        return this.slot;
    }

    /** Host, once the turn is finished: what it has published, or null if it found nothing. */
    @Nullable Merge merge() {
        return this.merge;
    }

    /** Host, once the turn is finished: whether others were faster each time. */
    boolean isContested() {
        return this.contested;
    }

    @Override
    public void run(TurnHandle handle, int worker) {
        if (this.asker == null && !this.begin()) {
            this.finish(handle);
            return;
        }
        if (!this.search()) {
            handle.signal();
            return;
        }
        if (this.partners.isEmpty()) {
            this.finish(handle);
            return;
        }

        if (!this.reserve(worker)) {
            this.counters.retried.increment();
            this.asker = null;
            this.attempts++;
            if (this.attempts < MAX_ATTEMPTS) {
                handle.signal();
                return;
            }
            this.contested = true;
        }
        this.finish(handle);
    }

    /** False if there is nothing to look for: the item is gone, or a merge has it, after which it asks again. */
    private boolean begin() {
        Image<MergeItem> image = this.slot.observe();
        MergeItem item = image.value();
        if (item == null || item.reserved()) {
            return false;
        }

        this.asker = image;
        this.around = this.cells.around(item, this.gate);
        this.partners.clear();
        this.cell = 0;
        this.examined = 0;
        return true;
    }

    /** Looks at some more items. False if others are left for another turn. */
    private boolean search() {
        // Neighbours that search at the same time begin at different places, so that they don't all want the same.
        int first = (int) (HashCommon.mix(this.slot.key().low()) >>> Integer.SIZE + 1);
        int left = MAX_EXAMINED;
        while (this.cell < this.around.size()) {
            MergeCell members = this.around.get(this.cell);
            int offset = first % members.size();
            while (this.examined < members.size()) {
                if (left == 0) {
                    return false;
                }
                left--;
                this.examine(members.item((offset + this.examined) % members.size()));
                this.examined++;
                if (this.partners.size() == MAX_PARTNERS) {
                    return true;
                }
            }

            this.cell++;
            this.examined = 0;
        }
        return true;
    }

    private void examine(Slot<MergeItem> slot) {
        if (slot == this.slot) {
            return;
        }
        Image<MergeItem> image = slot.observe();
        MergeItem item = image.value();
        MergeItem asking = item(Objects.requireNonNull(this.asker));
        if (item == null || item.reserved() || !asking.takes(item)
                || !MergeItem.reaches(asking.box(), item.box())) {
            return;
        }

        // One that moved while the cells were read can be in two of them. At most MAX_PARTNERS to compare.
        for (int i = 0; i < this.partners.size(); i++) {
            if (this.partners.get(i).slot() == slot) {
                // The later image: a plan with the other one could only fail.
                this.partners.set(i, image);
                return;
            }
        }
        this.partners.add(image);
    }

    /** One attempt. False if nothing was published. */
    private boolean reserve(int worker) {
        List<Image<MergeItem>> participants = this.choose(Objects.requireNonNull(this.asker));
        Plan plan = this.publications.newPlan();
        List<Slot<MergeItem>> slots = new ArrayList<>(participants.size());
        for (Image<MergeItem> image : participants) {
            plan.update(image, item(image).reserve());
            slots.add(image.slot());
        }
        this.gate.decided(item(this.asker).id(), item(participants.getFirst()).id());
        if (this.publications.publisher(worker).publish(plan) == PublishResult.RETRY) {
            return false;
        }

        this.merge = new Merge(this.slot, List.copyOf(slots));
        this.counters.decided.increment();
        return true;
    }

    /** The one that stays, the asker and those partners that still fit, each once. At least two. */
    private List<Image<MergeItem>> choose(Image<MergeItem> asker) {
        Image<MergeItem> survivor = asker;
        for (Image<MergeItem> partner : this.partners) {
            if (item(partner).stack().count() >= item(survivor).stack().count()) {
                survivor = partner;
            }
        }

        List<Image<MergeItem>> participants = new ArrayList<>(this.partners.size() + 1);
        participants.add(survivor);
        int room = item(survivor).room();
        if (survivor != asker) {
            participants.add(asker);
            room -= item(asker).stack().count();
        }
        for (Image<MergeItem> partner : this.partners) {
            int count = item(partner).stack().count();
            if (partner != survivor && count <= room) {
                participants.add(partner);
                room -= count;
            }
        }
        return participants;
    }

    /** Of an image that is known to have one. */
    private static MergeItem item(Image<MergeItem> image) {
        return Objects.requireNonNull(image.value());
    }

    private void finish(TurnHandle handle) {
        // Lets go of the images.
        this.asker = null;
        this.around = List.of();
        this.partners.clear();
        this.finished.add(this);
        this.counters.answered.increment();
        handle.retire();
    }

    @Override
    public String toString() {
        return "merges of item " + this.slot.key().low();
    }
}
