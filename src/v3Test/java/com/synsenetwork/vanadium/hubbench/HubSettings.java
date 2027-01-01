package com.synsenetwork.vanadium.hubbench;

import java.util.Objects;

/**
 * The build's {@code hub.*} properties. It checks their limits and sets every one, so a missing one is its mistake.
 *
 * @param players          everyone who connects, the explorer among them
 * @param stallMillis      how long a turn is held, 0 for never
 * @param stallEveryMillis from the start of one stall to the next, which comes later if the first isn't over
 * @param explore          whether the last player explores the Nether instead of joining the others
 */
record HubSettings(int players, int mobs, int warmupSeconds, int seconds, int stallMillis, int stallEveryMillis,
                   boolean explore) {
    static HubSettings ofRun() {
        return new HubSettings(integer("players"), integer("mobs"), integer("warmupSeconds"), integer("seconds"),
                integer("stallMillis"), integer("stallEveryMillis"), Boolean.parseBoolean(text("explore")));
    }

    private static int integer(String name) {
        return Integer.parseInt(text(name));
    }

    private static String text(String name) {
        String property = "vanadium.hub." + name;
        return Objects.requireNonNull(System.getProperty(property), () -> "the build did not set " + property);
    }

    /** Those in the square. */
    int hubPlayers() {
        return this.explore ? this.players - 1 : this.players;
    }
}
