package com.synsenetwork.vanadium.featurebench;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.FilterWriter;
import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

final class MeasurementsTest {
    @TempDir
    Path directory;

    /** Cases of a few microseconds, without recordings. */
    private static Measurements.Settings settings(String filter, int rounds) {
        return new Measurements.Settings(filter, rounds, 0.0001, false);
    }

    private Measurements measurements(String filter, int rounds) throws IOException {
        return new Measurements(this.directory.resolve("feature-bench"), settings(filter, rounds));
    }

    @Test
    void selectedCaseWritesAlternatingPairs() throws IOException {
        List<Boolean> arms = new ArrayList<>();
        try (Measurements bench = this.measurements("chosen", 4)) {
            bench.compare("skipped", _ -> fail("an unselected case ran"), () -> {
            });
            bench.compare("chosen", arms::add, () -> {
            });
            bench.requireSelection();
        }
        // Warmup off then on, AB/BA rounds, then the case leaves the feature on.
        assertEquals(List.of(false, true, false, true, true, false, false, true, true, false, true), arms);

        List<String> lines = Files.readAllLines(this.directory.resolve("feature-bench/samples.csv"));
        assertEquals("case,enabled,round,operations,wall_ns,caller_cpu_ns,worker_cpu_ns,allocated_bytes",
                lines.getFirst());
        assertEquals(1 + 4 * 2, lines.size());
        List<List<String>> rows = new ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            List<String> row = List.of(line.split(",", -1));
            assertEquals(8, row.size(), line);
            assertEquals("chosen", row.getFirst(), line);
            for (String number : row.subList(2, 8)) {
                assertDoesNotThrow(() -> Long.parseLong(number), line);
            }
            rows.add(row);
        }
        assertEquals(List.of("false", "true", "true", "false", "false", "true", "true", "false"),
                rows.stream().map(row -> row.get(1)).toList());
        assertEquals(List.of("0", "0", "1", "1", "2", "2", "3", "3"), rows.stream().map(row -> row.get(2)).toList());
    }

    @Test
    void emptyFilterSelectsEveryCase() throws IOException {
        List<String> ran = new ArrayList<>();
        try (Measurements bench = this.measurements("", 2)) {
            for (String name : List.of("a", "b")) {
                bench.compare(name, _ -> {
                }, () -> {
                    if (ran.isEmpty() || !ran.getLast().equals(name)) {
                        ran.add(name);
                    }
                });
            }
            bench.requireSelection();
        }
        assertEquals(List.of("a", "b"), ran);
    }

    @Test
    void unmatchedFilterFailsNamingTheCases() throws IOException {
        try (Measurements bench = this.measurements("nav.*", 2)) {
            for (String name : List.of("tracking-8-players-256-mobs", "spawning")) {
                bench.compare(name, _ -> fail("an unselected case ran"), () -> {
                });
            }
            IllegalStateException failure = assertThrows(IllegalStateException.class, bench::requireSelection);
            assertEquals("bench.filter 'nav.*' matched no feature benchmark case; "
                    + "cases: tracking-8-players-256-mobs, spawning", failure.getMessage());
        }
    }

    @Test
    void invalidFilterFailsAtStart() {
        IllegalArgumentException failure =
                assertThrows(IllegalArgumentException.class, () -> this.measurements("(", 2));
        assertEquals("bench.filter '(' is not a valid regular expression", failure.getMessage());
        assertTrue(Files.notExists(this.directory.resolve("feature-bench")),
                "an invalid filter opened the samples file");
    }

    @Test
    void writeFailuresPropagate() throws IOException {
        Writer failing = new FilterWriter(new StringWriter()) {
            @Override
            public void flush() throws IOException {
                throw new IOException("disk full");
            }
        };
        try (Measurements bench = new Measurements(this.directory, settings("", 1), failing)) {
            IOException failure = assertThrows(IOException.class, () -> bench.compare("case", _ -> {
            }, () -> {
            }));
            assertEquals("disk full", failure.getMessage());
        }
        assertTrue(Files.notExists(this.directory.resolve("samples.csv")));
    }
}
