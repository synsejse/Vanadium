package com.synsenetwork.vanadium.stage;

import com.google.common.base.Throwables;
import com.synsenetwork.vanadium.diagnostics.TickProfile;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.WaveHomes;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * One persistent task per member of a tick list, kept across ticks, so that dispatching an unchanged list costs nothing
 * per member. The list ({@link TickList}) reports membership changes ({@link #changed}) and possible serial-rule
 * changes ({@link #reclassify}) from any thread; they take effect at the next {@link #dispatch}, which runs on the
 * server thread between waves. That matches vanilla's iteration over a snapshot: a member added during a tick first
 * ticks next tick, and one removed during a tick may still be visited by it (vanilla's body returns early for removed
 * entities).
 *
 * <p>Classification is cached per task: the fixed part ({@link TickList#fixedSerial}) is recomputed when the
 * {@code rulesKey} passed to {@link #dispatch} changes; the changing part ({@link TickList#changingSerial}) for members
 * reported through {@link #reclassify} and their owners up the {@link TickList#owner} chain, and at every dispatch for
 * members that are serial only through it, so they return to the wave once it no longer holds.
 *
 * <p>The wave is ordered by expected cost: kinds ({@link TickList#kind}) run costliest member first
 * ({@link Kind#longestNanos}), each in member order, cut into {@link Group}s of about equal expected cost, about
 * {@link #GROUPS_PER_PARTICIPANT} per participant. Groups time themselves; that is the only measurement. Groups are cut
 * again, without visiting members, only when a kind's ideal size drifts; members are reordered only when the list is
 * rebuilt or a kind becomes clearly costlier than one ahead of it. Correctness never depends on the order. With homes
 * ({@link WaveHomes}), each kind is also cut into equal slices of member order, one per home.
 * docs/src/content/docs/architecture.mdx ("Flat entity wave") explains why.
 *
 * <p>Each {@link #dispatch} runs in three steps: assembly ({@link #plan}: order and groups, from the learned costs),
 * the wave, and learning ({@link #learn}: kind costs and {@link #longestNanos}, from the groups' times). Profile-only
 * accounting ({@link #recordLastWave}) reads the same times afterwards and feeds nothing back.
 *
 * <p>A dispatch may have a deadline. Members that {@link TickList#canWait} and whose turn comes after it do not tick;
 * the next dispatch begins with them, so under a lasting overload all of them tick equally often.
 *
 * <p>Not thread-safe apart from {@link #changed} and {@link #reclassify}; {@link #dispatch} and {@link #stop} belong to
 * the server thread.
 */
public final class PersistentTickTasks<E> {
    /** A {@link #dispatch} without a deadline: every member ticks. */
    public static final long NO_DEADLINE = Long.MAX_VALUE;

    private static final int INITIAL_CAPACITY = 256;
    private static final int INITIAL_GROUPS = 64;
    private static final int MAX_OWNER_DEPTH = 64;

    /** Queued reports beyond which a full rescan is cheaper, and an idle list never grows without bound. */
    private static final int MAX_PENDING = 1 << 16;

    /** The time {@link #plan} cuts groups for at least, however late a dispatch begins. */
    private static final double LEAST_NANOS = 1_000_000;

    /**
     * Expected-cost share of a group: the wave's expected cost over this many groups per participant. With sizes
     * rounded down, 10 balanced a replayed 600-mob fight as well as claiming every member alone, while a wave of
     * thousands of cheap members needs only about 10 claims per participant.
     */
    private static final int GROUPS_PER_PARTICIPANT = 10;

    /** How much costlier a kind must become than one ahead of it before members are reordered. */
    private static final double REORDER_MARGIN = 1.25;

    /** How far a kind's group size may drift from the ideal before its groups are cut again. */
    private static final double RESIZE_MARGIN = 1.25;

    private static final double COST_SMOOTHING = 0.1;

    /** Smoothing of {@link #longestNanos}: slow up, fast down, so an overestimate (which costs threads) is brief. */
    private static final double LONGEST_RISE = 0.1;
    private static final double LONGEST_FALL = 0.5;

    /** Assumed cost per member before any kind was measured. */
    private static final double DEFAULT_NANOS = 50_000;

    /**
     * Unmeasured kinds first, so that they are measured alone, then by costliest member, costliest first. Ties keep
     * their previous order (the sort is stable).
     */
    private static final Comparator<Kind> BY_LONGEST = (a, b) -> a.longestNanos == 0 || b.longestNanos == 0
            ? Boolean.compare(a.longestNanos != 0, b.longestNanos != 0)
            : Double.compare(b.longestNanos, a.longestNanos);

    /** The tick list the tasks serve: its members, their rules, and how its waves run. */
    public interface TickList<E> {
        /** Unique while the member exists. */
        int id(E item);

        /** Whether the item is currently in the tick list. Read at dispatch, never during a wave. */
        boolean isMember(E item);

        /** Serial for reasons that change only with {@link #dispatch}'s rules key. */
        boolean fixedSerial(E item);

        /** Serial for reasons that change only after a {@link #reclassify} report for the item or one it owns. */
        boolean changingSerial(E item);

        /** The member whose classification depends on this one's (a vehicle), or null. */
        @Nullable E owner(E item);

        /**
         * What predicts the member's tick cost (for entities, the type); compared with equals, fixed for the member's
         * life.
         */
        Object kind(E item);

        /** Whether the item may miss a tick when a dispatch runs out of time. */
        boolean canWait(E item);

        /** Runs one member's wave task with this tick's body. */
        void tick(E item, Consumer<E> body);

        /** Visits every current member: the rescan when tracking (re)starts. */
        void forEachMember(Consumer<E> action);

        /**
         * The threads, the caller included, to run a wave of {@code members} members with: they size the groups.
         *
         * @param longestNanos the wave's expected longest group, 0 before any was measured
         */
        int participants(int members, double longestNanos);

        /**
         * Runs a wave's {@code groups}, which tick {@code members} members between them, as one flat wave of
         * {@code participants} threads. {@code groups} stays unchanged until the next dispatch.
         *
         * @param homes says which participant runs which groups, or is null
         */
        void runWave(List<? extends Runnable> groups, int members, int participants, @Nullable WaveHomes homes);
    }

    /** One member's place and classification. */
    private static final class Task<E> {
        private final E item;
        private final Kind kind;

        /** Its place in {@link #all}, or -1 once it has been removed. */
        private int slot;

        /** What {@link TickList#fixedSerial} said last. */
        private boolean fixed;
        private boolean serial;

        private Task(E item, Kind kind) {
            this.item = item;
            this.kind = kind;
        }
    }

    /** Members sharing a {@link TickList#kind}: their place in {@link #order} and their measured cost. */
    static final class Kind {
        /** Smoothed wall time per member tick; 0 until measured. */
        private double nanosPerTask;

        /**
         * Smoothed cost of the kind's costliest member: per wave, the largest per-member time of its groups (a costly
         * kind's groups hold one member each, so that is its longest tick). Ranks the kinds; 0 until measured.
         */
        private double longestNanos;

        /** All of them, the serial ones included. */
        private int members;

        /** Those in the wave: {@code count} from {@code start} on. */
        private int start;
        private int count;

        /** How many of those {@link #orderWave} has put in place so far. */
        private int placed;

        /** Members per group. */
        private int perGroup;

        /** Where its groups end in {@link #wave}; they begin where those of the kind before it end. */
        private int groupsEnd;

        private double estimate(double fallback) {
            return this.nanosPerTask > 0 ? this.nanosPerTask : fallback;
        }

        /** For checks. */
        double nanosPerTask() {
            return this.nanosPerTask;
        }

        /** For checks. */
        double longestNanos() {
            return this.longestNanos;
        }
    }

    /**
     * One claim of the wave: members {@code start} until {@code end} of {@link #order}, all of one kind. Runs every
     * member even when one throws (as the pool does for separate tasks) and rethrows the first failure afterwards.
     * Begun after the deadline, it runs only the members that cannot wait. Its time is the wave's only measurement
     * ({@link #timed}); the groups themselves are only read during a wave.
     */
    private final class Group implements Runnable {
        /** Its place in {@link #wave}. */
        private final int index;
        private int start;
        private int end;

        private Group(int index) {
            this.index = index;
        }

        @Override
        public void run() {
            TickList<E> list = PersistentTickTasks.this.list;
            Consumer<E> body = PersistentTickTasks.this.body;
            if (body == null) {
                throw new IllegalStateException("a group outside a dispatch");
            }

            long began = PersistentTickTasks.this.clock.getAsLong();
            boolean late = began > PersistentTickTasks.this.deadline;
            int waiting = 0;
            Throwable failure = null;
            for (int i = this.start; i < this.end; i++) {
                E item = PersistentTickTasks.this.order[i].item;
                if (late && list.canWait(item)) {
                    waiting++;
                    continue;
                }

                try {
                    list.tick(item, body);
                } catch (Throwable t) {
                    if (failure == null) {
                        failure = t;
                    }
                }
            }
            PersistentTickTasks.this.timed(this.index, began, PersistentTickTasks.this.clock.getAsLong(), waiting);

            if (failure != null) {
                Throwables.throwIfUnchecked(failure);
                throw new RuntimeException(failure);
            }
        }
    }

    private final TickList<E> list;
    private final LongSupplier clock;

    private final Queue<E> changes = new ConcurrentLinkedQueue<>();
    private final Queue<E> reclassifications = new ConcurrentLinkedQueue<>();

    /** Reports in both queues. */
    private final AtomicInteger pending = new AtomicInteger();

    /** Hooks queue nothing until the first dispatch and after {@link #stop} or an overflow; dispatch then rescans. */
    private volatile boolean tracking;

    private final Int2ObjectOpenHashMap<Task<E>> byId = new Int2ObjectOpenHashMap<>();

    /** In member order. {@link #size} places are used; those of removed members are null until the next rebuild. */
    private @Nullable Task<E>[] all = newTasks(INITIAL_CAPACITY);
    private int size;

    /** Whether {@link #all}, {@link #serialTasks} and {@link #order} have to be rebuilt. */
    private boolean rebuild = true;

    /** The last dispatch's, or null before one. */
    private @Nullable Object rulesKey;

    private final List<Task<E>> serialTasks = new ArrayList<>();
    private final Map<Object, Kind> kinds = new HashMap<>();

    /** Kinds with wave members, in wave order; their segments of {@link #order} are contiguous and in this order. */
    private final List<Kind> ranked = new ArrayList<>();

    // Assembly (plan): the wave's order and its groups.

    /** The wave's members, by kind; {@link #waveSize} are used. */
    private @Nullable Task<E>[] order = newTasks(INITIAL_CAPACITY);
    private int waveSize;
    private final List<Group> wave = new ArrayList<>();

    /** {@link #wave} beginning with the groups that waited, while there are any. */
    private final List<Group> turn = new ArrayList<>();

    /** Whether {@link #wave}'s groups match {@link #order} and the homes; cleared when either changes. */
    private boolean planned;

    /**
     * Homes of the wave ({@link WaveHomes}), 0 for none: each kind's members are cut into this many equal slices, and a
     * group never crosses a slice. Slice h of every kind is home h.
     */
    private int homeCount;
    private final WaveHomes homes = new WaveHomes(1);

    // Measurement (timed): dense arrays by group index, which the server thread reads after the wave without touching
    // group objects.

    private int[] groupMembers = new int[INITIAL_GROUPS];

    /** Each group's time: the input of {@link #learn}, and the profile's. */
    private long[] groupNanos = new long[INITIAL_GROUPS];

    /** Profile only ({@link #recordLastWave}): when each group began and ended. */
    private long[] groupBegins = new long[INITIAL_GROUPS];
    private long[] groupEnds = new long[INITIAL_GROUPS];

    /** How many members of each group did not tick; the times of a group with any say nothing about its kind. */
    private int[] groupWaiting = new int[INITIAL_GROUPS];

    /**
     * The wave's expected longest group: smoothed per wave, rising slowly and falling fast, so a long group that stops
     * recurring soon stops limiting the wave's participants. 0 until measured.
     */
    private double longestNanos;

    /** Profile only ({@link #recordLastWave}): the dispatching thread and when its wave started. */
    private @Nullable Thread caller;
    private long waveStarted;

    /** Profile only: the end of the last group the dispatching thread ran; written only by that thread. */
    private long callerDone;

    /** The running dispatch's, or null. */
    private @Nullable Consumer<E> body;

    /** The running dispatch's, in the clock's time. */
    private long deadline = NO_DEADLINE;

    /**
     * Where the next dispatch begins: the first member that waited, as its place in {@link #order} and in
     * {@link #serialTasks}, or -1. Members that came or went meanwhile shift the places, which costs a few members a
     * turn or gives them one more.
     */
    private int waveResumes = -1;
    private int serialResumes = -1;

    private long waited;

    public PersistentTickTasks(TickList<E> list) {
        this(list, System::nanoTime);
    }

    /** For checks: {@code clock} is what groups are timed with, in nanoseconds. */
    PersistentTickTasks(TickList<E> list, LongSupplier clock) {
        this.list = list;
        this.clock = clock;
    }

    /** Java makes no arrays of a generic type. */
    @SuppressWarnings("unchecked")
    private static <E> @Nullable Task<E>[] newTasks(int size) {
        return (Task<E>[]) new Task<?>[size];
    }

    /** Membership of {@code item} may have changed. Any thread. */
    public void changed(E item) {
        this.report(this.changes, item);
    }

    /** The serial rule of {@code item} or of an owner may have changed. Any thread. */
    public void reclassify(E item) {
        this.report(this.reclassifications, item);
    }

    private void report(Queue<E> queue, E item) {
        if (!this.tracking) {
            return;
        }

        queue.add(item);
        if (this.pending.incrementAndGet() > MAX_PENDING) {
            // The next dispatch rescans, and drops the backlog.
            this.tracking = false;
        }
    }

    /**
     * Brings the tasks up to date, runs serial members through {@code body} on the calling thread in list order, then
     * runs the rest as one wave ({@link TickList#runWave}) on the threads {@link TickList#participants} chooses.
     *
     * <p>With {@code homes} homes ({@link WaveHomes}; 0 or 1 for none) each participant runs the same slice of every
     * kind from wave to wave, with kinds still claimed costliest first. Only a wave that gets {@code homes}
     * participants has homes. One with fewer is bounded by its longest group; there homes measured 5% slower in a
     * 600-mob fight and changed no cache traffic (PR #18, 2026-11-17), and slots would own a varying number of homes.
     * Nor has a wave that begins with the members that waited.
     *
     * <p>After {@code deadline}, in the clock's time, only members that cannot wait tick. Serial ones that can get at
     * most half of the time there is, and the wave gets the other half even if those that cannot wait took longer.
     *
     * @param rulesKey another object whenever {@link TickList#fixedSerial} may answer differently
     */
    public void dispatch(Object rulesKey, int homes, Consumer<E> body, long deadline) {
        this.update(rulesKey);

        int participants = this.waveSize == 0
                ? 1 : Math.max(1, this.list.participants(this.waveSize, this.longestNanos));
        this.arrangeHomes(homes, participants);
        long now = this.clock.getAsLong();
        this.plan(participants, deadline == NO_DEADLINE ? Double.MAX_VALUE : Math.max(LEAST_NANOS, deadline - now));

        this.body = body;
        this.deadline = deadline;
        try {
            if (deadline == NO_DEADLINE) {
                this.runSerial(body, NO_DEADLINE);
            } else {
                long half = (deadline - now) / 2;
                this.runSerial(body, now + half);
                this.deadline = Math.max(deadline, this.clock.getAsLong() + half);
            }

            List<Group> groups = this.inTurn();
            this.caller = Thread.currentThread();
            this.waveStarted = this.clock.getAsLong();
            this.callerDone = this.waveStarted;
            this.list.runWave(groups, this.waveSize, participants,
                    this.homeCount > 0 && !groups.isEmpty() ? this.homes : null);

            this.learn();
            this.noteWaiting(groups);
        } finally {
            this.body = null;
            this.caller = null;
        }
    }

    /** Drops all state: for the disabled path, where the tick list is iterated directly. */
    public void stop() {
        if (this.tracking || this.size > 0) {
            this.tracking = false;
            this.clear();
        }
    }

    /** Applies what was reported and the rules, and rebuilds the lists if that changed them. */
    private void update(Object rulesKey) {
        if (!this.tracking) {
            // Tracking first, so a change during the scan is queued and applied after it.
            this.clear();
            this.tracking = true;
            this.list.forEachMember(this::sync);
        }

        for (E item = this.changes.poll(); item != null; item = this.changes.poll()) {
            this.pending.decrementAndGet();
            this.sync(item);
        }

        if (rulesKey != this.rulesKey) {
            this.rulesKey = rulesKey;
            for (int i = 0; i < this.size; i++) {
                Task<E> task = this.all[i];
                if (task != null) {
                    task.fixed = this.list.fixedSerial(task.item);
                    this.classify(task);
                }
            }
        }

        for (E item = this.reclassifications.poll(); item != null; item = this.reclassifications.poll()) {
            this.pending.decrementAndGet();
            this.classifyWithOwners(item);
        }
        for (Task<E> task : this.serialTasks) {
            if (!task.fixed && task.slot >= 0) {
                this.classify(task);
            }
        }

        if (this.rebuild) {
            this.compactMembers();
            this.orderWave();
            this.rebuild = false;
        }
    }

    /** Gives {@code item} a task or takes it away, as the tick list has it now. */
    private void sync(E item) {
        int id = this.list.id(item);
        Task<E> task = this.byId.get(id);
        boolean known = task != null && task.item == item;
        if (!this.list.isMember(item)) {
            if (known) {
                this.remove(task);
            }
            return;
        }
        if (known) {
            return;
        }

        // The id is another member's, which has left.
        if (task != null) {
            this.remove(task);
        }
        this.add(item, id);
    }

    private void add(E item, int id) {
        Task<E> task = new Task<>(item, this.kinds.computeIfAbsent(this.list.kind(item), _ -> new Kind()));
        task.fixed = this.list.fixedSerial(item);
        task.serial = task.fixed || this.list.changingSerial(item);
        if (this.size == this.all.length) {
            this.all = Arrays.copyOf(this.all, this.size * 2);
        }
        task.slot = this.size;
        this.all[this.size++] = task;
        this.byId.put(id, task);
        this.rebuild = true;
    }

    private void remove(Task<E> task) {
        this.all[task.slot] = null;
        task.slot = -1;
        this.byId.remove(this.list.id(task.item));
        this.rebuild = true;
    }

    private void classify(Task<E> task) {
        boolean serial = task.fixed || this.list.changingSerial(task.item);
        if (serial != task.serial) {
            task.serial = serial;
            this.rebuild = true;
        }
    }

    private void classifyWithOwners(E item) {
        E current = item;
        for (int depth = 0; current != null && depth < MAX_OWNER_DEPTH; depth++) {
            Task<E> task = this.byId.get(this.list.id(current));
            if (task != null && task.item == current) {
                this.classify(task);
            }
            current = this.list.owner(current);
        }
    }

    /**
     * Compacts the member array in place, refills the serial list in member order, counts the members of each kind and
     * forgets kinds without any.
     */
    private void compactMembers() {
        this.serialTasks.clear();
        for (Kind kind : this.kinds.values()) {
            kind.members = 0;
            kind.count = 0;
        }

        int kept = 0;
        for (int i = 0; i < this.size; i++) {
            Task<E> task = this.all[i];
            if (task == null) {
                continue;
            }

            task.slot = kept;
            this.all[kept++] = task;
            task.kind.members++;
            if (task.serial) {
                this.serialTasks.add(task);
            } else {
                task.kind.count++;
            }
        }
        Arrays.fill(this.all, kept, this.size, null);
        this.size = kept;
        if (this.all.length > INITIAL_CAPACITY && this.size < this.all.length / 4) {
            this.all = Arrays.copyOf(this.all, Math.max(INITIAL_CAPACITY, this.all.length / 2));
        }
        this.kinds.values().removeIf(kind -> kind.members == 0);
    }

    /** Refills the wave's {@link #order} by kind: costliest first, each in member order. */
    private void orderWave() {
        this.ranked.clear();
        for (Kind kind : this.kinds.values()) {
            if (kind.count > 0) {
                this.ranked.add(kind);
            }
        }
        this.ranked.sort(BY_LONGEST);
        this.waveSize = 0;
        for (Kind kind : this.ranked) {
            kind.start = this.waveSize;
            kind.placed = 0;
            this.waveSize += kind.count;
        }

        int capacity = this.order.length;
        if (capacity < this.waveSize || capacity > INITIAL_CAPACITY && this.waveSize < capacity / 4) {
            this.order = newTasks(Math.max(INITIAL_CAPACITY, this.waveSize + this.waveSize / 2));
        } else {
            Arrays.fill(this.order, this.waveSize, capacity, null);
        }
        // A counting sort: each kind's segment fills in member order.
        for (int i = 0; i < this.size; i++) {
            Task<E> task = this.all[i];
            if (!task.serial) {
                this.order[task.kind.start + task.kind.placed++] = task;
            }
        }
        this.planned = false;
    }

    /** Gives the wave its homes or none; {@link #dispatch} says when. */
    private void arrangeHomes(int homes, int participants) {
        int homeCount = homes > 1 && participants >= homes && this.waveResumes < 0 ? homes : 0;
        if (homeCount != this.homeCount) {
            this.homeCount = homeCount;
            this.planned = false;
        }
    }

    /**
     * Assembly: reorders the kinds' segments when one became clearly costlier than one ahead of it, then cuts the
     * groups. A steady wave keeps its groups, and the server thread writes none of them.
     *
     * <p>The wave has {@code available} nanoseconds. Work beyond that does not make the groups larger: a group runs to
     * its end once it began, so the last ones overrun the deadline by up to their length.
     */
    private void plan(int participants, double available) {
        if (this.isOutOfOrder()) {
            this.reorder();
        }
        if (this.waveSize == 0) {
            this.wave.clear();
            return;
        }

        boolean resized = this.resizeGroups(participants, available);
        if (resized || !this.planned) {
            this.cutGroups();
            this.planned = true;
        }
    }

    /** Whether some kind's costliest member is costlier, by more than {@link #REORDER_MARGIN}, than one ahead of it. */
    private boolean isOutOfOrder() {
        for (int rank = 1; rank < this.ranked.size(); rank++) {
            double ahead = this.ranked.get(rank - 1).longestNanos;
            double behind = this.ranked.get(rank).longestNanos;
            if (ahead > 0 && (behind == 0 || behind > ahead * REORDER_MARGIN)) {
                return true;
            }
        }
        return false;
    }

    /** Copies the kinds' segments of {@link #order} into their new order, without visiting members. */
    private void reorder() {
        @Nullable Task<E>[] reordered = newTasks(this.order.length);
        this.ranked.sort(BY_LONGEST);
        int start = 0;
        for (Kind kind : this.ranked) {
            System.arraycopy(this.order, kind.start, reordered, start, kind.count);
            kind.start = start;
            start += kind.count;
        }
        this.order = reordered;
        this.planned = false;
    }

    /**
     * Sizes each kind's groups so that one costs about the wave's expected cost over {@link #GROUPS_PER_PARTICIPANT}
     * groups per participant. A kind keeps its group size while that stays within {@link #RESIZE_MARGIN} of the ideal.
     * Returns whether any changed.
     */
    private boolean resizeGroups(int participants, double available) {
        double fallback = this.fallbackNanos();
        double expected = 0;
        for (Kind kind : this.ranked) {
            expected += kind.estimate(fallback) * kind.count;
        }
        double share = Math.min(expected / participants, available) / GROUPS_PER_PARTICIPANT;

        boolean resized = false;
        for (Kind kind : this.ranked) {
            double ideal = share / kind.estimate(fallback);
            if (kind.perGroup >= 1 && kind.perGroup <= kind.count
                    && kind.perGroup >= ideal / RESIZE_MARGIN && kind.perGroup <= ideal * RESIZE_MARGIN) {
                continue;
            }

            // Rounded down: a member that costs more than half a group's share runs alone.
            int perGroup = Math.clamp((long) ideal, 1, kind.count);
            if (perGroup != kind.perGroup) {
                kind.perGroup = perGroup;
                resized = true;
            }
        }
        return resized;
    }

    /** Cost assumed for unmeasured kinds: the measured kinds' mean per member, or a default before any. */
    private double fallbackNanos() {
        double nanos = 0;
        int members = 0;
        for (Kind kind : this.ranked) {
            if (kind.nanosPerTask > 0) {
                nanos += kind.nanosPerTask * kind.count;
                members += kind.count;
            }
        }
        return members == 0 ? DEFAULT_NANOS : nanos / members;
    }

    /** Cuts {@link #wave}'s groups anew: within each kind, and with homes within each slice of it. */
    private void cutGroups() {
        // With homes, phase = kind and cell = one home's slice of it: every participant claims a kind out before the
        // next, so kinds still start costliest first.
        if (this.homeCount > 0) {
            this.homes.reset(this.ranked.size(), this.homeCount);
        }

        int slices = Math.max(1, this.homeCount);
        int groups = 0;
        for (int rank = 0; rank < this.ranked.size(); rank++) {
            Kind kind = this.ranked.get(rank);
            for (int slice = 0; slice < slices; slice++) {
                if (this.homeCount > 0) {
                    this.homes.set(rank, slice, groups);
                }
                int from = (int) ((long) kind.count * slice / slices);
                int to = (int) ((long) kind.count * (slice + 1) / slices);
                groups = this.cutSlice(groups, kind.start + from, to - from, kind.perGroup);
            }
            kind.groupsEnd = groups;
        }

        if (this.homeCount > 0) {
            this.homes.set(this.ranked.size(), 0, groups);
        }
        this.wave.subList(groups, this.wave.size()).clear();
    }

    /**
     * Cuts the {@code members} members from {@code start} on into about equal groups of at most {@code perGroup}, the
     * first of which is group {@code index}. Returns the index after the last.
     */
    private int cutSlice(int index, int start, int members, int perGroup) {
        if (members == 0) {
            return index;
        }

        int count = (members + perGroup - 1) / perGroup;
        this.ensureGroups(index + count);
        // Equal sizes: the first (members % count) groups take one extra member.
        int smaller = members / count;
        int larger = members % count;
        int next = start;
        for (int i = 0; i < count; i++) {
            Group group = this.wave.get(index + i);
            group.start = next;
            next += i < larger ? smaller + 1 : smaller;
            group.end = next;
            this.groupMembers[index + i] = group.end - group.start;
        }
        return index + count;
    }

    private void ensureGroups(int count) {
        while (this.wave.size() < count) {
            this.wave.add(new Group(this.wave.size()));
        }
        if (this.groupMembers.length < count) {
            int capacity = Math.max(count, this.groupMembers.length + this.groupMembers.length / 2);
            this.groupMembers = Arrays.copyOf(this.groupMembers, capacity);
            this.groupNanos = new long[capacity];
            this.groupBegins = new long[capacity];
            this.groupEnds = new long[capacity];
            this.groupWaiting = new int[capacity];
        }
    }

    /** Runs the serial members, beginning with the first that waited in the last dispatch. */
    private void runSerial(Consumer<E> body, long deadline) {
        int count = this.serialTasks.size();
        int first = this.serialResumes >= 0 && this.serialResumes < count ? this.serialResumes : 0;
        this.serialResumes = -1;
        for (int i = 0; i < count; i++) {
            int place = (first + i) % count;
            E item = this.serialTasks.get(place).item;
            if (deadline == NO_DEADLINE || this.clock.getAsLong() <= deadline || !this.list.canWait(item)) {
                body.accept(item);
                continue;
            }

            if (this.serialResumes < 0) {
                this.serialResumes = place;
            }
            this.waited++;
        }
    }

    /** The wave's groups, beginning with the first that waited in the last one. */
    private List<Group> inTurn() {
        if (this.waveResumes < 0) {
            return this.wave;
        }

        int first = 0;
        while (first < this.wave.size() && this.wave.get(first).end <= this.waveResumes) {
            first++;
        }
        this.turn.clear();
        this.turn.addAll(this.wave);
        Collections.rotate(this.turn, -first);
        return this.turn;
    }

    /**
     * A group's measurement, on the thread that ran it: its time, how many members did not tick, and for the profile
     * only, when it began and ended and, on the dispatching thread, how far that thread got. The wave's barrier
     * publishes them to {@link #learn}.
     */
    private void timed(int index, long began, long ended, int waiting) {
        this.groupNanos[index] = ended - began;
        this.groupWaiting[index] = waiting;
        this.groupBegins[index] = began;
        this.groupEnds[index] = ended;
        if (Thread.currentThread() == this.caller && ended > this.callerDone) {
            this.callerDone = ended;
        }
    }

    /**
     * Notes where the next wave begins: with the first of {@code groups}, in the order they were claimed in, that
     * waited.
     */
    private void noteWaiting(List<Group> groups) {
        this.waveResumes = -1;
        for (Group group : groups) {
            int waiting = this.groupWaiting[group.index];
            if (waiting > 0 && this.waveResumes < 0) {
                this.waveResumes = group.start;
            }
            this.waited += waiting;
        }
    }

    /** Learning, after a completed wave: the kinds' costs, then the wave's expected longest group. */
    private void learn() {
        if (this.wave.isEmpty()) {
            return;
        }

        this.learnKinds();
        int group = this.longestGroup();
        if (this.groupWaiting[group] == 0) {
            double longest = this.groupNanos[group];
            this.longestNanos = smooth(this.longestNanos, longest,
                    longest > this.longestNanos ? LONGEST_RISE : LONGEST_FALL);
        }
    }

    /**
     * Each kind's mean and costliest-member cost from its groups' times: a group's per-member time is its time over its
     * size, so the costliest member of a kind whose groups hold several is known only as its group's share.
     */
    private void learnKinds() {
        int group = 0;
        for (Kind kind : this.ranked) {
            long nanos = 0;
            int ticked = 0;
            double costliest = 0;
            for (; group < kind.groupsEnd; group++) {
                if (this.groupWaiting[group] > 0) {
                    continue;
                }

                nanos += this.groupNanos[group];
                ticked += this.groupMembers[group];
                costliest = Math.max(costliest, (double) this.groupNanos[group] / this.groupMembers[group]);
            }

            if (ticked > 0) {
                kind.nanosPerTask = smooth(kind.nanosPerTask, (double) nanos / ticked, COST_SMOOTHING);
                kind.longestNanos = smooth(kind.longestNanos, costliest, COST_SMOOTHING);
            }
        }
    }

    /**
     * The index of the last wave's longest group whose members all ticked, the first of equals; the wave must have
     * groups.
     */
    private int longestGroup() {
        int longest = 0;
        for (int group = 1; group < this.wave.size(); group++) {
            if (this.groupWaiting[group] == 0
                    && (this.groupWaiting[longest] > 0 || this.groupNanos[group] > this.groupNanos[longest])) {
                longest = group;
            }
        }
        return longest;
    }

    private static double smooth(double previous, double sample, double weight) {
        return previous == 0 ? sample : previous + (sample - previous) * weight;
    }

    /**
     * Profile-only accounting of the last wave: its groups, the longest one and when it started after the wave did, and
     * how many were still running when the dispatching thread finished its last group (the start of its tail wait).
     * Reads the measurement and changes nothing. Server thread, after dispatch.
     */
    void recordLastWave(TickProfile profile, Stage stage) {
        if (this.wave.isEmpty()) {
            return;
        }

        int longest = this.longestGroup();
        int running = 0;
        for (int group = 0; group < this.wave.size(); group++) {
            if (this.groupEnds[group] > this.callerDone) {
                running++;
            }
        }
        profile.recordFlatGroups(stage, this.wave.size(), this.groupNanos[longest],
                this.groupBegins[longest] - this.waveStarted, running);
    }

    private void clear() {
        this.changes.clear();
        this.reclassifications.clear();
        this.pending.set(0);
        this.byId.clear();
        Arrays.fill(this.all, 0, this.size, null);
        this.size = 0;
        this.rebuild = true;
        this.rulesKey = null;
        this.serialTasks.clear();
        this.ranked.clear();
        Arrays.fill(this.order, null);
        this.waveSize = 0;
        this.wave.clear();
        this.waveResumes = -1;
        this.serialResumes = -1;
    }

    /** Member ticks that did not happen for want of time, ever. */
    public long waited() {
        return this.waited;
    }

    /** For checks. */
    double longestNanos() {
        return this.longestNanos;
    }

    /** Members with a task, for checks. Server thread, outside dispatch. */
    public int memberCount() {
        return this.byId.size();
    }

    /** Whether {@code item} has a task and it is serial (true), in the wave (false) or absent (null). For checks. */
    public @Nullable Boolean isSerial(E item) {
        Task<E> task = this.byId.get(this.list.id(item));
        return task != null && task.item == item ? task.serial : null;
    }

    /** The wave's current members' tasks in wave order, for checks. */
    List<?> waveTasks() {
        return List.of(Arrays.copyOf(this.order, this.waveSize));
    }

    /** The wave's current groups, for checks. */
    List<? extends Runnable> waveGroups() {
        return List.copyOf(this.wave);
    }

    /** The learned costs of the members of kind {@code key}, or null without members; for checks. */
    @Nullable Kind learnedKind(Object key) {
        return this.kinds.get(key);
    }
}
