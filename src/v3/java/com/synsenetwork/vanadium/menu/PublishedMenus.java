package com.synsenetwork.vanadium.menu;

import com.synsenetwork.vanadium.inventory.HeldSlots;
import com.synsenetwork.vanadium.inventory.HeldStack;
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
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.LongAdder;

/**
 * The published slots of one level's open menus, and the order in which the live ones get the clicks: a viewer's in
 * that of their packets, a container's in that of its revisions. Knows nothing of a live world, so that tests need
 * none. Host, except {@link #progress}.
 *
 * <p>A click ends here once, when it is taken from its viewer's open ones, and only then can it reach the live slots.
 * It waits for no turn: one that is late is vanilla's, and what its turn publishes afterwards is left behind in parts
 * that nobody uses any more.
 *
 * <p>The host only writes a part that no open click is about, so it never competes with a turn.
 */
final class PublishedMenus implements AutoCloseable {
    /** After so many calls of {@link #settle} vanilla works a click out. A turn has two whole ticks. */
    static final int MAX_OPEN_TICKS = 3;

    /** Only a save cut that begins meanwhile, or a turn that is too late, makes the host plan again. */
    private static final int ATTEMPTS = 4;

    private final int dimension;
    private final Publications publications;
    private final Slots slots;
    private final Publisher publisher;
    private final TurnPool turns;
    private final Plan plan;

    private final Map<UUID, ViewerTurn> viewers = new HashMap<>();

    /** Those with open clicks. */
    private final Set<ViewerTurn> busy = new LinkedHashSet<>();

    /** Those that a menu shows and that aren't broken, by live container. */
    private final Map<Object, MenuPart> containers = new IdentityHashMap<>();

    /** Slots whose content could not be taken away yet. */
    private final ArrayDeque<Slot<HeldSlots>> unretired = new ArrayDeque<>();

    /** Of the clicks that come from now on. */
    private MenuGate gate = MenuGate.OPEN;

    private long ticks;
    private long lastNumber;
    private boolean closed;

    private final LongAdder submitted = new LongAdder();
    private final LongAdder decided = new LongAdder();
    private final LongAdder retried = new LongAdder();
    private final LongAdder installed = new LongAdder();
    private final LongAdder handedOver = new LongAdder();
    private final LongAdder dropped = new LongAdder();

    PublishedMenus(int dimension, Publications publications, Publisher publisher, TurnPool turns) {
        this.dimension = dimension;
        this.publications = publications;
        this.slots = publications.slots();
        this.publisher = publisher;
        this.turns = turns;
        this.plan = publications.newPlan();
    }

    /** For tests: every click from now on passes this gate. */
    void setGate(MenuGate gate) {
        this.gate = gate;
    }

    /** Gives a player turns. Null if the pool has no room. */
    @Nullable ViewerTurn join(UUID id) {
        if (this.viewers.containsKey(id)) {
            throw new IllegalStateException(id + " has turns already");
        }

        ViewerTurn viewer = new ViewerTurn(id, this.publications, this.decided, this.retried);
        int home = Math.floorMod(id.hashCode(), this.turns.workerCount());
        TurnHandle handle = this.turns.admit(TurnPriority.PLAYER, home, viewer);
        if (handle == null) {
            return null;
        }
        viewer.begin(handle);
        this.viewers.put(id, viewer);
        return viewer;
    }

    /**
     * Opens a click. False if vanilla has to do it, after this viewer's open ones: there are too many of those, they
     * are in another menu, or what is published of this one is wrong or contested.
     *
     * @param menu       the live menu, which is only compared
     * @param containers the live ones in the menu's order, {@link MenuPart#CONTAINER_SLOTS} slots each
     */
    boolean submit(ViewerTurn viewer, Object menu, List<?> containers, MenuClick click, MenuHost host) {
        if (this.closed || !viewer.hasRoom()) {
            return false;
        }
        if (viewer.menu != menu || isAnyBroken(viewer.parts)) {
            if (!viewer.open.isEmpty()) {
                return false;
            }
            this.closeMenu(viewer);
            this.openMenu(viewer, menu, containers);
        }

        MenuPart[] parts = viewer.parts;
        for (int i = 0; i < parts.length; i++) {
            // While clicks are open the published slots are ahead of the live ones.
            if (parts[i].open == 0 && !this.capture(parts[i], MenuPart.firstSlot(i), host)) {
                return false;
            }
        }

        for (MenuPart part : parts) {
            part.open++;
        }
        this.busy.add(viewer);
        this.submitted.increment();
        viewer.submit(new OpenClick(click, parts, this.ticks, this.gate, host));
        return true;
    }

    private static boolean isAnyBroken(MenuPart[] parts) {
        for (MenuPart part : parts) {
            if (part.broken) {
                return true;
            }
        }
        return false;
    }

    private void openMenu(ViewerTurn viewer, Object menu, List<?> containers) {
        MenuPart[] parts = new MenuPart[containers.size() + 1];
        for (int i = 0; i < containers.size(); i++) {
            Object container = containers.get(i);
            MenuPart part = this.containers.get(container);
            if (part == null) {
                part = this.newPart(MenuPart.CONTAINER_SLOTS, container);
                this.containers.put(container, part);
            }
            part.viewers++;
            parts[i] = part;
        }
        MenuPart own = this.newPart(MenuPart.PLAYER_SLOTS, null);
        own.viewers++;
        parts[containers.size()] = own;
        viewer.menu = menu;
        viewer.parts = parts;
    }

    private MenuPart newPart(int size, @Nullable Object container) {
        SlotKey<HeldSlots> key = new SlotKey<>(this.dimension, MenuPart.KIND, ++this.lastNumber);
        return new MenuPart(this.slots.slot(key), size, container);
    }

    /** Publishes what the live slots have, if that is anything else. False if that didn't work. */
    private boolean capture(MenuPart part, int firstSlot, MenuHost host) {
        HeldSlots published = part.slot.observe().value();
        HeldSlots current = published == null ? HeldSlots.empty(part.size) : published;
        for (int i = 0; i < part.size; i++) {
            if (!host.isExactly(firstSlot + i, current.get(i))) {
                HeldStack live = host.hold(firstSlot + i);
                current = current.with(i, live);
            }
        }
        if (current == published) {
            return true;
        }

        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<HeldSlots> image = this.plan.require(part.slot);
            if (image.isPresent()) {
                this.plan.update(image, current);
            } else {
                this.plan.create(image, current);
            }
            if (this.publish()) {
                part.revision = part.slot.observe().revision();
                return true;
            }
        }
        return false;
    }

    /** Ends the clicks that are decided, in an order in which that was published, and those that took too long. */
    void settle() {
        this.ticks++;
        this.retryRetirements();
        this.endDue();

        for (ViewerTurn viewer : List.copyOf(this.busy)) {
            OpenClick click;
            while ((click = viewer.open.peek()) != null && this.ticks - click.openedTick >= MAX_OPEN_TICKS) {
                viewer.open.remove();
                this.end(click);
            }
        }
        // Those had others waiting behind them.
        this.endDue();
    }

    private void endDue() {
        boolean progressed;
        do {
            progressed = false;
            for (ViewerTurn viewer : List.copyOf(this.busy)) {
                OpenClick click;
                while ((click = viewer.open.peek()) != null && click.isDue()) {
                    viewer.open.remove();
                    this.end(click);
                    progressed = true;
                }
                if (viewer.open.isEmpty()) {
                    this.busy.remove(viewer);
                }
            }
        } while (progressed);
    }

    /**
     * Ends all open clicks of a player now, decided or not. Before anything of theirs that depends on them. If others
     * have clicks in the same container, those that are decided end first, because these may be built on them.
     */
    void settleAll(ViewerTurn viewer) {
        for (MenuPart part : viewer.parts) {
            if (part.open > viewer.open.size()) {
                this.endDue();
                break;
            }
        }

        OpenClick click;
        // One at a time: a click can have consequences that end the others, such as a command that closes the menu.
        while ((click = viewer.open.poll()) != null) {
            this.end(click);
        }
        this.busy.remove(viewer);
    }

    /** The only place where a click reaches the live slots. It is no longer among the open ones. */
    private void end(OpenClick click) {
        ClickResult result = click.isBroken() ? null : click.result;
        boolean landed = click.host.land(result);
        if (landed && result != null) {
            this.installed.increment();
        } else {
            this.handedOver.increment();
        }

        this.letFollow(click, landed);
    }

    /** Counts a click as ended, whichever way it went, so that those decided on top of it are next. */
    private void letFollow(OpenClick click, boolean landed) {
        if (!landed) {
            // A turn may still publish a click that went another way.
            for (MenuPart part : click.parts) {
                this.retire(part);
            }
        }

        // Read after that: its turn may have published it until then. One that is only noted later holds up those on
        // top of it until they are too old.
        ClickResult result = click.result;
        for (int i = 0; i < click.parts.length; i++) {
            MenuPart part = click.parts[i];
            if (result != null && result.changesPart(i)) {
                part.revision++;
            }
            part.open--;
        }
    }

    /** Ends the player's open clicks and lets go of the menu. When it closes, while it is still the live one. */
    void closeMenu(ViewerTurn viewer) {
        this.settleAll(viewer);
        this.release(viewer);
    }

    private void release(ViewerTurn viewer) {
        MenuPart[] parts = viewer.parts;
        viewer.forgetMenu();
        for (MenuPart part : parts) {
            part.viewers--;
            if (part.viewers == 0) {
                this.retire(part);
            }
        }
    }

    /** Ends the turns of a player who left the level. What is open doesn't happen. */
    void leave(ViewerTurn viewer) {
        viewer.endTurns();
        this.viewers.remove(viewer.id);
        this.busy.remove(viewer);
        OpenClick click;
        while ((click = viewer.open.poll()) != null) {
            this.dropped.increment();
            this.letFollow(click, false);
        }
        this.release(viewer);
    }

    /**
     * Ends all open clicks, decided or not. What is published goes with the server, whose publisher may be of no use
     * any more. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        try {
            for (ViewerTurn viewer : List.copyOf(this.busy)) {
                this.settleAll(viewer);
            }
        } finally {
            for (ViewerTurn viewer : List.copyOf(this.viewers.values())) {
                this.leave(viewer);
            }
            this.unretired.clear();
        }
    }

    /** Any thread. */
    MenuProgress progress() {
        return new MenuProgress(this.submitted.sum(), this.decided.sum(), this.retried.sum(), this.installed.sum(),
                this.handedOver.sum(), this.dropped.sum());
    }

    /** Breaks the part, and leaves nothing in its slot, now or in a later tick. Again, it does nothing. */
    private void retire(MenuPart part) {
        if (part.broken) {
            return;
        }
        part.broken = true;
        if (part.container != null) {
            this.containers.remove(part.container);
        }
        if (!this.closed && !this.tryRetire(part.slot)) {
            this.unretired.add(part.slot);
        }
    }

    private void retryRetirements() {
        for (int i = this.unretired.size(); i > 0; i--) {
            Slot<HeldSlots> slot = this.unretired.remove();
            if (!this.tryRetire(slot)) {
                this.unretired.add(slot);
            }
        }
    }

    private boolean tryRetire(Slot<HeldSlots> slot) {
        for (int attempt = 0; attempt < ATTEMPTS; attempt++) {
            this.plan.clear();
            Image<HeldSlots> image = this.plan.require(slot);
            if (image.isPresent()) {
                this.plan.retire(image);
            }
            if (this.publish()) {
                // Not while a late turn has a claim on it, which comes to nothing.
                return this.slots.forget(slot);
            }
        }
        return false;
    }

    private boolean publish() {
        boolean applied = this.publisher.publish(this.plan) == PublishResult.APPLIED;
        this.plan.clear();
        return applied;
    }
}
