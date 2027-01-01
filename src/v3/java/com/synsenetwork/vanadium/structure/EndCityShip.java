package com.synsenetwork.vanadium.structure;

/**
 * Whether one attempt at an End city has got its only ship. Vanilla has this in a field that all cities of the server
 * share. Here it lasts as long as the attempt, which the thread is in the middle of, and ends with it if it fails. An
 * attempt inside another has a ship of its own. One thread at a time.
 */
public final class EndCityShip {
    private static final ScopedValue<EndCityShip> CURRENT = ScopedValue.newInstance();

    private boolean isCreated;

    /** Of the innermost attempt that this thread is assembling. Fails outside of one. */
    public static EndCityShip current() {
        return CURRENT.orElseThrow(() -> new IllegalStateException("no End city is being assembled"));
    }

    /** Runs the whole attempt that this belongs to. */
    public void during(Runnable assembly) {
        ScopedValue.where(CURRENT, this).run(assembly);
    }

    public boolean isCreated() {
        return this.isCreated;
    }

    /** Vanilla also counts a ship whose bridge it gives up afterwards. */
    public void setCreated(boolean created) {
        this.isCreated = created;
    }
}
