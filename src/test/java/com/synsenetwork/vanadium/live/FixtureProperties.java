package com.synsenetwork.vanadium.live;

import java.util.Objects;

/**
 * The settings of a live run. The build resolves and checks them before the launch ({@code LiveLaunch}) and sets every
 * one, so there are no defaults here: a missing one is the build's mistake.
 */
public final class FixtureProperties {
    private FixtureProperties() {
    }

    public static String text(String name) {
        return Objects.requireNonNull(System.getProperty(name), () -> "the build did not set " + name);
    }

    public static int integer(String name) {
        return Integer.parseInt(text(name));
    }

    public static boolean flag(String name) {
        String value = text(name);
        return switch (value) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(name + " must be true or false, not '" + value + "'");
        };
    }
}
