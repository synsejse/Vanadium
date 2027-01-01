package com.synsenetwork.vanadium.merging;

import java.util.concurrent.atomic.LongAdder;

/** What the host and the turns of one level count for {@link MergeProgress}. Any thread. */
final class MergeCounters {
    final LongAdder submitted = new LongAdder();
    final LongAdder answered = new LongAdder();
    final LongAdder decided = new LongAdder();
    final LongAdder retried = new LongAdder();
    final LongAdder landed = new LongAdder();
    final LongAdder absorbed = new LongAdder();
    final LongAdder refused = new LongAdder();

    MergeProgress progress() {
        return new MergeProgress(this.submitted.sum(), this.answered.sum(), this.decided.sum(), this.retried.sum(),
                this.landed.sum(), this.absorbed.sum(), this.refused.sum());
    }
}
