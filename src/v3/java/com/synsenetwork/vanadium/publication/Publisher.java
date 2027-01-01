package com.synsenetwork.vanadium.publication;

import org.jspecify.annotations.Nullable;

/**
 * Publishes plans, one at a time. Each worker has its own, and with it the announcement and the dirty tables that a
 * save cut looks at, so publishers share nothing but the slots of their plans. Nothing here waits: whoever finds a slot
 * changed or claimed gives back what it has claimed and returns.
 */
public final class Publisher {
    private final int index;
    private final Slots slots;
    private final SaveCuts saves;
    private final StepGate gate;

    /** What was committed since the latest generation that this publisher knows of. */
    private volatile DirtyTable dirty = new DirtyTable(SaveCuts.FIRST_GENERATION);

    /** The table before {@link #dirty}, which a cut may still have to read. Written before it. */
    private volatile DirtyTable previous = this.dirty;

    Publisher(int index, Slots slots, SaveCuts saves, StepGate gate) {
        this.index = index;
        this.slots = slots;
        this.saves = saves;
        this.gate = gate;
    }

    /**
     * Publishes all changes of the plan at once if everything it depends on is current, and nothing otherwise. Either
     * way the plan has to be cleared before its next use. A plan without changes is only checked.
     *
     * @throws IllegalArgumentException if the plan is another server's
     * @throws IllegalStateException if an earlier publication or save cut failed halfway; the server has to stop
     */
    public PublishResult publish(Plan plan) {
        if (plan.slots() != this.slots) {
            throw new IllegalArgumentException("the plan belongs to another server");
        }
        this.saves.checkIntact();
        plan.prepare();
        int changes = plan.changes();
        if (plan.conflict() != null || changes == 0) {
            return plan.isCurrent() ? PublishResult.APPLIED : PublishResult.RETRY;
        }

        DirtyTable table = this.currentTable();
        if (!table.reserve(changes)) {
            return PublishResult.RETRY;
        }

        Claim<?> decision = plan.claim(0);
        boolean announced = false;
        boolean committed = false;
        boolean recorded = false;
        try {
            if (!plan.installClaims(this.index, this.gate)) {
                return PublishResult.RETRY;
            }
            this.gate.pass(this.index, StepGate.Step.ALL_CLAIMED);

            // After the claims: a change that overwrites what another one required then never lands in an earlier save.
            announced = true;
            if (!this.saves.announce(this.index, table.generation()) || !plan.validateRequired()) {
                return PublishResult.RETRY;
            }
            this.gate.pass(this.index, StepGate.Step.VALIDATED);

            committed = true;
            decision.commit();
            this.gate.pass(this.index, StepGate.Step.DECIDED);
            for (int i = 0; i < changes; i++) {
                Image<?> image = plan.claim(i).after();
                if (image.slot().key().kind().isSaved()) {
                    table.record(image);
                }
            }
            recorded = true;
            this.gate.pass(this.index, StepGate.Step.RECORDED);
            return PublishResult.APPLIED;
        } finally {
            if (committed && !recorded) {
                this.saves.fail("a publication failed after its decision");
            }
            for (int i = changes - 1; i >= 0; i--) {
                plan.claim(i).release();
            }
            if (announced) {
                this.saves.withdraw(this.index, table.generation());
            }
        }
    }

    /**
     * The table of the current generation. If a cut ends that before the changes are recorded, the announcement fails,
     * and nothing is written to a table that the cut may already have read.
     */
    private DirtyTable currentTable() {
        long generation = this.saves.generation();
        DirtyTable table = this.dirty;
        if (table.generation() != generation) {
            this.previous = table;
            table = new DirtyTable(generation);
            this.dirty = table;
        }
        return table;
    }

    /** What this publisher committed in the generation, once it can't any more; null if it knows of nothing. */
    @Nullable DirtyTable sealed(long generation) {
        DirtyTable latest = this.dirty;
        if (latest.generation() == generation) {
            return latest;
        }

        DirtyTable before = this.previous;
        return before.generation() == generation ? before : null;
    }
}
