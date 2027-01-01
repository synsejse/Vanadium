package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.menu.MenuGate;
import org.jspecify.annotations.Nullable;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/** Holds the first click that a turn works out for one viewer, and lets all others pass. */
final class HeldClick implements MenuGate {
    private static final long MAX_HOLD_SECONDS = 60;

    private final UUID viewer;
    final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
    final CountDownLatch released = new CountDownLatch(1);

    HeldClick(UUID viewer) {
        this.viewer = viewer;
    }

    @Override
    public void decided(UUID viewer) {
        if (!viewer.equals(this.viewer) || !this.held.compareAndSet(null, Thread.currentThread())) {
            return;
        }
        try {
            check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held click was not released");
        } catch (InterruptedException e) {
            throw new AssertionError("the held click was interrupted", e);
        }
    }
}
