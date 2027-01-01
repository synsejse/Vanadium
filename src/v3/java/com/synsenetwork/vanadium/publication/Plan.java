package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * One attempt at a change: the images it depends on and the values that replace some of them. Nobody sees any of it
 * before {@link Publisher#publish}. Every change starts from an image, so nothing is overwritten unseen.
 *
 * <p>A plan belongs to one thread at a time. It is reused: {@link #clear} begins the next attempt.
 */
public final class Plan {
    private static final int INITIAL_KEYS = 8;

    /** A slot that the plan depends on, and what it does to it. Reused, as the plan is. */
    private static final class Entry {
        private @Nullable Image<?> before;
        private boolean changed;

        /** The life and the value to publish, if {@link #changed}; null for none. */
        private long life;
        private @Nullable Object value;
    }

    private final Slots slots;
    private final int maxChanges;
    private final int maxKeys;
    private final AtomicLong lives;

    /** Sorted by key, each key once; cleared entries for later follow after {@link #size}. */
    private Entry[] entries = new Entry[INITIAL_KEYS];
    private int size;
    private int changes;

    /** What {@link #prepare} makes of the entries. */
    private Claim<?>[] claims = new Claim<?>[INITIAL_KEYS];
    private Image<?>[] required = new Image<?>[INITIAL_KEYS];

    private boolean prepared;
    private @Nullable Slot<?> conflict;

    /** @param slots the only ones that the plan can be about */
    Plan(Slots slots, int maxChanges, int maxKeys, AtomicLong lives) {
        this.slots = slots;
        this.maxChanges = maxChanges;
        this.maxKeys = maxKeys;
        this.lives = lives;
    }

    /** Forgets everything, for the next attempt. Also lets go of the images that the last one used. */
    public void clear() {
        for (int i = 0; i < this.size; i++) {
            Entry entry = this.entries[i];
            entry.before = null;
            entry.changed = false;
            entry.value = null;
        }
        // A missing input can end a large draft before prepare has sized or populated either array.
        if (this.prepared) {
            Arrays.fill(this.claims, 0, this.changes, null);
            Arrays.fill(this.required, 0, this.size - this.changes, null);
        }

        this.size = 0;
        this.changes = 0;
        this.prepared = false;
        this.conflict = null;
    }

    /**
     * What is in the slot, present or not. The plan is only applied if that is still current then. Asked again, it
     * returns the same image; {@link #draft} has what the plan itself made of it.
     */
    public <T> Image<T> require(Slot<T> slot) {
        this.checkOpen();
        int index = this.find(slot.key());
        if (index >= 0 && before(this.entries[index]).slot() == slot) {
            return typed(before(this.entries[index]));
        }

        Image<T> image = slot.observe();
        this.entry(image);
        return image;
    }

    /** Makes the plan depend on an image that was observed before. */
    public void require(Image<?> image) {
        this.entry(image);
    }

    /** The value that the plan has for the slot of a required image so far: its own, or the image's. */
    @SuppressWarnings("unchecked")
    public <T> @Nullable T draft(Image<T> image) {
        Entry entry = this.entry(image);
        return entry == null || !entry.changed ? image.value() : (T) entry.value;
    }

    /** Gives what is there another value. */
    public <T> void update(Image<T> image, T value) {
        Entry entry = this.entry(image);
        if (entry != null) {
            this.checkPresent(entry);
            this.change(entry, entry.life, Objects.requireNonNull(value));
        }
    }

    /** Puts something new at the key: where nothing is, or in place of what is there. It begins a life of its own. */
    public <T> void create(Image<T> image, T value) {
        Entry entry = this.entry(image);
        if (entry != null) {
            this.change(entry, this.lives.incrementAndGet(), Objects.requireNonNull(value));
        }
    }

    /** Leaves nothing at the key. */
    public void retire(Image<?> image) {
        Entry entry = this.entry(image);
        if (entry != null) {
            this.checkPresent(entry);
            this.change(entry, entry.life, null);
        }
    }

    /**
     * Whether everything that the plan depends on is current, together and with no change under way. True also means
     * that all of it was current at once, so a plan without changes is a way to read several slots as of one moment.
     */
    public boolean isCurrent() {
        if (this.conflict != null) {
            return false;
        }

        for (int i = 0; i < this.size; i++) {
            Image<?> image = before(this.entries[i]);
            if (!image.isHead()) {
                this.conflict = image.slot();
                return false;
            }
        }
        return true;
    }

    /**
     * The slot that somebody else changed or was changing, after an attempt that failed; null if there was none and a
     * save cut came between.
     */
    public @Nullable Slot<?> conflict() {
        return this.conflict;
    }

    /** Builds everything that publishing needs, before the first claim. Nothing can be added any more. */
    void prepare() {
        this.checkOpen();
        this.prepared = true;
        if (this.claims.length < this.changes) {
            this.claims = new Claim<?>[this.entries.length];
        }
        if (this.required.length < this.size - this.changes) {
            this.required = new Image<?>[this.entries.length];
        }

        int claim = 0;
        int read = 0;
        for (int i = 0; i < this.size; i++) {
            Entry entry = this.entries[i];
            if (entry.changed) {
                this.claims[claim] = claim(before(entry), entry, claim == 0 ? null : this.claims[0]);
                claim++;
            } else {
                this.required[read++] = before(entry);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> Claim<T> claim(Image<T> before, Entry entry, @Nullable Claim<?> decision) {
        long revision = entry.life == before.life() ? before.revision() + 1 : 0;
        return new Claim<>(before, new Image<>(before.slot(), entry.life, revision, (T) entry.value), decision);
    }

    Slots slots() {
        return this.slots;
    }

    int changes() {
        return this.changes;
    }

    /** In the order of the keys, after {@link #prepare}. */
    Claim<?> claim(int index) {
        return this.claims[index];
    }

    /** Takes all slots that the plan changes. After false, some of them may be taken. */
    boolean installClaims(int publisher, StepGate gate) {
        for (int i = 0; i < this.changes; i++) {
            Claim<?> claim = this.claims[i];
            if (!claim.tryInstall()) {
                this.conflict = claim.slot();
                return false;
            }
            gate.pass(publisher, StepGate.Step.CLAIMED);
        }
        return true;
    }

    /**
     * Whether what the plan only reads is current, now that the rest is claimed. Looks at the heads themselves: if
     * another's claim counted as its old image, two plans that each read what the other changes could both pass.
     */
    boolean validateRequired() {
        int reads = this.size - this.changes;
        for (int i = 0; i < reads; i++) {
            if (!this.required[i].isHead()) {
                this.conflict = this.required[i].slot();
                return false;
            }
        }
        return true;
    }

    private void change(Entry entry, long life, @Nullable Object value) {
        if (!entry.changed) {
            if (this.changes == this.maxChanges) {
                throw new IllegalStateException("a plan changes at most " + this.maxChanges + " slots");
            }
            this.changes++;
            entry.changed = true;
        }
        entry.life = life;
        entry.value = value;
    }

    /** The entry of the image; null if the plan has another image of the key, in which case it can only fail. */
    private @Nullable Entry entry(Image<?> image) {
        this.checkOpen();
        this.slots.checkOwns(image.slot());
        int index = this.find(image.slot().key());
        if (index >= 0) {
            Entry entry = this.entries[index];
            if (entry.before == image) {
                return entry;
            }
            this.conflict = image.slot();
            return null;
        }

        if (this.size == this.maxKeys) {
            throw new IllegalStateException("a plan depends on at most " + this.maxKeys + " slots");
        }
        if (this.size == this.entries.length) {
            this.entries = Arrays.copyOf(this.entries, this.size * 2);
        }
        Entry entry = this.entries[this.size];
        if (entry == null) {
            entry = new Entry();
        }
        int insertion = ~index;
        System.arraycopy(this.entries, insertion, this.entries, insertion + 1, this.size - insertion);
        this.entries[insertion] = entry;
        this.size++;
        entry.before = image;
        entry.life = image.life();
        return entry;
    }

    /** Index of the key's entry, or the complement of where it belongs. */
    private int find(SlotKey<?> key) {
        int low = 0;
        int high = this.size - 1;
        while (low <= high) {
            int middle = (low + high) >>> 1;
            int order = before(this.entries[middle]).slot().key().compareTo(key);
            if (order == 0) {
                return middle;
            }
            if (order < 0) {
                low = middle + 1;
            } else {
                high = middle - 1;
            }
        }
        return ~low;
    }

    private void checkOpen() {
        if (this.prepared) {
            throw new IllegalStateException("the plan was published: clear it first");
        }
    }

    private void checkPresent(Entry entry) {
        Image<?> before = before(entry);
        if ((entry.changed ? entry.value : before.value()) == null) {
            throw new IllegalStateException("nothing is at " + before.slot());
        }
    }

    /** Of an entry in use. */
    private static Image<?> before(Entry entry) {
        return Objects.requireNonNull(entry.before);
    }

    /** An image has the type of its slot. */
    @SuppressWarnings("unchecked")
    private static <T> Image<T> typed(Image<?> image) {
        return (Image<T>) image;
    }
}
