package com.synsenetwork.vanadium;

import net.fabricmc.api.DedicatedServerModInitializer;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

/** The mod's entry point, on dedicated servers only. */
public final class VanadiumMod implements DedicatedServerModInitializer {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    @Override
    public void onInitializeServer() {
        LOGGER.warn("This development build of Vanadium 3 does not simulate anything yet: vanilla ticks the server");
    }
}
