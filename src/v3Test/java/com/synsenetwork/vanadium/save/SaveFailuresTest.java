package com.synsenetwork.vanadium.save;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** That a part which fails neither ends the save nor is forgotten. */
final class SaveFailuresTest {
    private final SaveFailures failures = new SaveFailures();

    @Test
    void theOthersAreSavedAndTheFailureIsReportedOnce() {
        List<String> saved = new ArrayList<>();
        this.failures.attempt("first", () -> saved.add("first"));
        this.failures.attempt("second", () -> CompletableFuture.failedFuture(
                new IllegalStateException("the test fails this write")).join());
        this.failures.attempt("third", () -> saved.add("third"));

        assertEquals(List.of("first", "third"), saved);
        assertTrue(this.failures.takeFailed(), "a later part has hidden the failure");
        assertFalse(this.failures.takeFailed(), "the next save was told of it, too");
    }

    @Test
    void aSaveWithoutFailuresHasNone() {
        this.failures.attempt("first", () -> {
        });
        assertFalse(this.failures.takeFailed());
    }
}
