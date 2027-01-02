package com.synsenetwork.vanadium.commands;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * The large {@code /fill} and {@code /clone} commands of one server that are under way, in the order in which they were
 * entered. Each gets short visits between two ticks, in turn with the others, while the server thread has nothing else
 * to do, and one of them has a visit before each tick in any case.
 *
 * <p>One whose {@link EditArea} conflicts with that of an earlier one waits for it, also if the earlier one waits
 * itself. So the blocks end up as if the commands had been run one after the other, and nobody waits for an edit
 * elsewhere.
 *
 * <p>Server thread.
 */
public final class DirectEdits implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** After this much time a visit ends with the position it is at. Chosen, not measured. */
    private static final long VISIT_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    /** In the order of entry. */
    private final List<DirectEdit> edits = new ArrayList<>();

    /**
     * The same ones, with the one first that has gone longest without a visit. One that is added goes behind all
     * others, so a stream of new commands can't keep an older one from its turn.
     */
    private final List<DirectEdit> turns = new ArrayList<>();

    private boolean running;
    private boolean closed;

    /** From then on vanilla runs every command in one piece. */
    public boolean isClosed() {
        return this.closed;
    }

    /** Behind all that were entered before. */
    public void add(DirectEdit edit) {
        if (this.closed) {
            throw new IllegalStateException("the edits are closed");
        }
        this.edits.add(edit);
        this.turns.add(edit);
    }

    /** Whether a command that is entered at this moment can't run before one that is under way. */
    public boolean hasToWait(EditArea area) {
        return this.conflictsWithFirst(this.edits.size(), area);
    }

    /** @param count how many of {@link #edits}, from the oldest on */
    private boolean conflictsWithFirst(int count, EditArea area) {
        for (int i = 0; i < count; i++) {
            if (area.conflictsWith(this.edits.get(i).area())) {
                return true;
            }
        }
        return false;
    }

    /** How many of a kind are under way. */
    public int count(Class<? extends DirectEdit> kind) {
        int count = 0;
        for (DirectEdit edit : this.edits) {
            if (kind.isInstance(edit)) {
                count++;
            }
        }
        return count;
    }

    /** One visit to the next edit that can go on. Returns false if none can. */
    public boolean runNext() {
        if (this.running || this.closed || this.edits.isEmpty()) {
            return false;
        }

        this.running = true;
        try {
            for (int i = 0; i < this.turns.size(); i++) {
                DirectEdit edit = this.turns.get(i);
                if (this.conflictsWithFirst(this.edits.indexOf(edit), edit.area()) || !this.visit(edit)) {
                    continue;
                }

                this.turns.remove(i);
                if (edit.isEnded()) {
                    this.edits.remove(edit);
                } else {
                    this.turns.add(edit);
                }
                return true;
            }
            return false;
        } finally {
            this.running = false;
        }
    }

    /** As in vanilla, an edit that fails ends its command and not the server. */
    private boolean visit(DirectEdit edit) {
        try {
            return edit.visit(VISIT_NANOS);
        } catch (Exception e) {
            this.fail(edit, e);
            return true;
        }
    }

    private void fail(DirectEdit edit, Exception e) {
        LOGGER.error("A /{} failed", edit.command(), e);
        try {
            edit.cancel("an edit failed, see the server's log");
        } catch (Exception again) {
            LOGGER.error("The end of the failed /{} failed as well", edit.command(), again);
        }
    }

    /**
     * When the server begins to stop, before it saves. Finishes what was entered before, as vanilla would have done by
     * then, and in the same order. Calling it again does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (DirectEdit edit : this.edits) {
            try {
                finish(edit);
            } catch (Exception e) {
                this.fail(edit, e);
            }
        }
        this.edits.clear();
        this.turns.clear();
    }

    /** Missing terrain ends it, as nothing loads it any more. */
    private static void finish(DirectEdit edit) {
        while (!edit.isEnded()) {
            if (!edit.visit(Long.MAX_VALUE)) {
                edit.cancel("the server stopped before its chunks were loaded");
            }
        }
    }

    /** When the server has crashed: the levels can't be trusted with more edits. In front of {@link #close}. */
    public void abandon() {
        this.closed = true;
        if (!this.edits.isEmpty()) {
            LOGGER.error("The crash ended {} /fill or /clone command(s) early. The blocks they have changed stay",
                    this.edits.size());
            this.edits.clear();
            this.turns.clear();
        }
    }
}
