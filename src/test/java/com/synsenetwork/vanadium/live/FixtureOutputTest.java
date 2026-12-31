package com.synsenetwork.vanadium.live;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.StringWriter;
import java.io.Writer;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class FixtureOutputTest {
    @Test
    void valuesKeepTheFixtureCsvRules() {
        Locale previous = Locale.getDefault();
        // A decimal comma locale must not leak into the CSV.
        Locale.setDefault(Locale.GERMANY);
        try {
            assertEquals("", FixtureOutput.format(null));
            assertEquals("1.500", FixtureOutput.format(1.5));
            assertEquals("-2.250", FixtureOutput.format(-2.25));
            assertEquals("12345678", FixtureOutput.format(12_345_678L));
            assertEquals("7", FixtureOutput.format(7));
            assertEquals("2.5", FixtureOutput.format(2.5f));
            assertEquals("true", FixtureOutput.format(true));
            assertEquals("entity_wave_worker", FixtureOutput.format("entity_wave_worker"));
        } finally {
            Locale.setDefault(previous);
        }
    }

    @Test
    void linesEndInNewlineAndWriteErrorsThrow() throws IOException {
        StringWriter out = new StringWriter();
        FixtureOutput.line(out, "a,b");
        FixtureOutput.line(out, "");
        assertEquals("a,b\n\n", out.toString());

        Writer failing = new Writer() {
            @Override
            public void write(char[] buffer, int offset, int length) throws IOException {
                throw new IOException("closed");
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        assertEquals("closed", assertThrows(IOException.class, () -> FixtureOutput.line(failing, "x")).getMessage());
    }
}
