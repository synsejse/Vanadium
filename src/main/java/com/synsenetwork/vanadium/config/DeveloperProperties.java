package com.synsenetwork.vanadium.config;

import com.synsenetwork.vanadium.Vanadium;
import org.jspecify.annotations.Nullable;

import java.util.function.Consumer;

/**
 * {@code -Dvanadium.*} developer and measurement inputs, read once per JVM. A malformed or out-of-range value never
 * silently changes behaviour: it logs a warning and the default applies. The overload with a text and a warner is for
 * tests.
 */
public final class DeveloperProperties {
    private DeveloperProperties() {
    }

    /**
     * {@code name} as an integer from {@code least} to {@code most}; absent is {@code defaultValue}, and anything else
     * warns and is the default too.
     */
    public static long integer(String name, long defaultValue, long least, long most) {
        return integer(name, defaultValue, least, most, System.getProperty(name), Vanadium.LOGGER::warn);
    }

    static long integer(String name, long defaultValue, long least, long most, @Nullable String text,
                        Consumer<String> warn) {
        if (text == null) {
            return defaultValue;
        }

        try {
            long value = Long.parseLong(text.strip());
            if (value >= least && value <= most) {
                return value;
            }
        } catch (NumberFormatException _) {
            // The warning below says so.
        }
        warn.accept("Ignoring -D" + name + "=" + text + ": expected an integer from " + least + " to " + most
                + "; using the default " + defaultValue);
        return defaultValue;
    }
}
