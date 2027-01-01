package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.combat.CombatGate;
import org.jspecify.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Holds the first blow that a turn works out for one attacker, and lets all others pass. */
final class HeldBlow implements CombatGate {
    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 60;

    private final UUID attacker;
    final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
    final CountDownLatch released = new CountDownLatch(1);

    HeldBlow(UUID attacker) {
        this.attacker = attacker;
    }

    @Override
    public void decided(UUID attacker, UUID target) {
        if (!attacker.equals(this.attacker) || !this.held.compareAndSet(null, Thread.currentThread())) {
            return;
        }
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held blow was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held blow was interrupted", e);
        }
    }

    /** The turn is still at the gate, on a worker of Vanadium. */
    void checkHeld() {
        Thread worker = this.held.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        check(this.released.getCount() == 1, "the turn was released");
        check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                "the blow isn't held in a turn");
    }
}
