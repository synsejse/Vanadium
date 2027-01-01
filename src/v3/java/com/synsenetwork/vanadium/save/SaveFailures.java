package com.synsenetwork.vanadium.save;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/**
 * Whether Minecraft's own saves of the whole server have failed anywhere. Vanilla ends such a save with the first part
 * that fails, and a server that stops doesn't even close its files then. Here the other parts and levels go on, and
 * whoever asked for the save hears of it at the end. {@link WorldFlush} does the same for a flushed save that doesn't
 * wait.
 *
 * <p>The server owns it. Server thread.
 */
public final class SaveFailures {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Since {@link #takeFailed}. */
    private boolean hasFailed;

    /**
     * Saves or closes one part. If that fails, the log gets the reason.
     *
     * @param part for admins, as in "the chunks of"
     */
    public void attempt(String part, Runnable save) {
        try {
            save.run();
        } catch (Exception e) {
            // Also an IOException: Minecraft's close methods throw it, and a mixin's operation doesn't declare it.
            this.hasFailed = true;
            LOGGER.error("Not everything could be saved: {}", part, e);
        }
    }

    /** Whether a part has failed since the last call. */
    public boolean takeFailed() {
        boolean reported = this.hasFailed;
        this.hasFailed = false;
        return reported;
    }
}
