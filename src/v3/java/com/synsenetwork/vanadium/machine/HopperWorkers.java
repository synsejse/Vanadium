package com.synsenetwork.vanadium.machine;

import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.turn.TurnClock;

import java.util.List;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;

/**
 * What the hoppers' turns of one level share.
 *
 * @param plans     one for each worker, which no other thread uses
 * @param running   makes a plan depend on the turns being let go, and returns whether they are
 * @param completed how many transfers turns have published, installed or not
 */
record HopperWorkers(Publications publications, List<Plan> plans, TurnClock clock, Predicate<Plan> running,
                     LongAdder completed) {
}
