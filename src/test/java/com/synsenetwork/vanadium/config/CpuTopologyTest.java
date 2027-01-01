package com.synsenetwork.vanadium.config;

import org.junit.jupiter.api.Test;

import java.util.function.IntSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class CpuTopologyTest {
    @Test
    void usesTheReportedPhysicalCoreCount() {
        // Topology and package handling belong to OSHI on every platform.
        for (int cores : new int[]{1, 4, 24, 36}) {
            assertEquals(cores, CpuTopology.detect(() -> cores));
        }
    }

    @Test
    void invalidCountsUseTheFallback() {
        assertNull(CpuTopology.detect(() -> 0));
        assertNull(CpuTopology.detect(() -> -1));
    }

    @Test
    void unsupportedOrRestrictedHardwareQueriesUseTheFallback() {
        assertNull(CpuTopology.detect(() -> {
            throw new UnsupportedOperationException("unsupported OS");
        }));
        assertNull(CpuTopology.detect(() -> {
            throw new SecurityException("restricted native access");
        }));
    }

    @Test
    void unexpectedHardwareErrorsPropagate() {
        IntSupplier query = () -> {
            throw new IllegalStateException("broken hardware provider");
        };
        assertThrows(IllegalStateException.class, () -> CpuTopology.detect(query));
    }

    @Test
    void missingNativeLibrariesUseTheFallback() {
        assertNull(CpuTopology.detect(() -> {
            throw new UnsatisfiedLinkError("native library unavailable");
        }));
        assertNull(CpuTopology.detect(() -> {
            throw new NoClassDefFoundError("hardware provider unavailable");
        }));
    }

    @Test
    void fatalErrorsAreNotSwallowed() {
        IntSupplier query = () -> {
            throw new OutOfMemoryError("test");
        };
        assertThrows(OutOfMemoryError.class, () -> CpuTopology.detect(query));
    }
}
