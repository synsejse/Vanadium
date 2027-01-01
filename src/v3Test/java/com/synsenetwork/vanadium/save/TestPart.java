package com.synsenetwork.vanadium.save;

import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.concurrent.CompletableFuture;

/** A part whose copies and writes end when a test says so. The test's thread is the server's. */
final class TestPart implements FlushPart {
    final CompletableFuture<Void> writes = new CompletableFuture<>();

    private final String name;

    /** What was called, of all parts of a test. */
    private final List<String> calls;

    /** How many more times something can't be copied yet. */
    int copiesLeft;
    @Nullable RuntimeException beginFailure;
    @Nullable RuntimeException copyFailure;

    TestPart(String name, List<String> calls) {
        this.name = name;
        this.calls = calls;
    }

    @Override
    public String name() {
        return this.name;
    }

    @Override
    public void begin() {
        this.calls.add("begin " + this.name);
        throwIfSet(this.beginFailure);
    }

    @Override
    public boolean copyRest(long deadlineNanos) {
        throwIfSet(this.copyFailure);
        if (this.copiesLeft > 0) {
            this.copiesLeft--;
            return false;
        }
        return true;
    }

    @Override
    public CompletableFuture<?> finishWrites() {
        this.calls.add("finish " + this.name);
        return this.writes;
    }

    private static void throwIfSet(@Nullable RuntimeException failure) {
        if (failure != null) {
            throw failure;
        }
    }
}
