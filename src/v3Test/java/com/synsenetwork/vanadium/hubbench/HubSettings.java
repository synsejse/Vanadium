package com.synsenetwork.vanadium.hubbench;

import java.util.Objects;

/**
 * The build's {@code hub.*} properties. It checks their limits and sets every one, so a missing one is its mistake.
 *
 * @param players          everyone who connects, the explorers and the {@link Visitor} among them
 * @param stallMillis      how long a turn is held, 0 for never
 * @param stallEveryMillis from the start of one stall to the next, which comes later if the first isn't over
 * @param explorers        how many players explore the Nether instead of joining the others
 * @param survival         whether {@link Survival} goes on around the square
 */
record HubSettings(int players, int mobs, int warmupSeconds, int seconds, int stallMillis, int stallEveryMillis,
                   int explorers, boolean survival) {
    static HubSettings ofRun() {
        return new HubSettings(integer("players"), integer("mobs"), integer("warmupSeconds"), integer("seconds"),
                integer("stallMillis"), integer("stallEveryMillis"), flag("explore") ? integer("explorers") : 0,
                flag("survival"));
    }

    private static int integer(String name) {
        return Integer.parseInt(text(name));
    }

    private static boolean flag(String name) {
        return Boolean.parseBoolean(text(name));
    }

    private static String text(String name) {
        String property = "vanadium.hub." + name;
        return Objects.requireNonNull(System.getProperty(property), () -> "the build did not set " + property);
    }

    /** Those in the square. */
    int hubPlayers() {
        return this.players - this.explorers - (this.survival ? 1 : 0);
    }

    boolean explore() {
        return this.explorers > 0;
    }

    /** Whether the result has the progress of each explorer, without which the run fails. */
    boolean measuresEachExplorer() {
        return this.explore() && (this.survival || this.explorers > 1);
    }
}
