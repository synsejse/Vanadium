package com.synsenetwork.vanadium;

import com.synsenetwork.vanadium.config.VanadiumConfig;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** What belongs to the JVM and not to one server: the log and the settings, which hooks on client levels read too. */
public final class Vanadium {
    public static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Replaced on every config load. */
    private static VanadiumConfig config = new VanadiumConfig();

    private Vanadium() {
    }

    public static VanadiumConfig config() {
        return config;
    }

    public static void setConfig(VanadiumConfig config) {
        Vanadium.config = config;
    }
}
