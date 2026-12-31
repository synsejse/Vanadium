package com.synsenetwork.vanadium;

import com.synsenetwork.vanadium.commands.VanadiumCommand;
import com.synsenetwork.vanadium.config.ConfigFile;
import com.synsenetwork.vanadium.config.DeveloperProperties;
import com.synsenetwork.vanadium.entity.CrowdGrid;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;

import java.util.function.Consumer;

/** The mod's entry point: loads the settings and gives every server that starts its {@link VanadiumServer}. */
public final class VanadiumMod implements ModInitializer {
    @Override
    public void onInitialize() {
        Vanadium.LOGGER.info("Initializing Vanadium...");
        DeveloperProperties.warnRetired();
        Vanadium.setConfig(ConfigFile.loadAtStartup());
        // Crowded-section grids are bypassed and rebuilt after an entity write ran without its owner's lock.
        CrowdGrid.unprotectedWrites = () -> {
            VanadiumServer vanadium = VanadiumServer.instance();
            return vanadium != null ? vanadium.interactions().unprotectedWrites() : 0;
        };

        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) -> VanadiumCommand.INSTANCE.register(dispatcher));
        ServerLifecycleEvents.SERVER_STARTING.register(VanadiumServer::start);
        ServerTickEvents.START_SERVER_TICK.register(_ -> withServer(VanadiumServer::beginTick));
        ServerTickEvents.END_SERVER_TICK.register(_ -> withServer(VanadiumServer::endTick));
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> withServer(VanadiumServer::stopBackgroundWork));
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> VanadiumServer.stop());
        Vanadium.LOGGER.info("Vanadium Initialized");
    }

    /** A server that failed to start has none, and still says that it stops. */
    private static void withServer(Consumer<VanadiumServer> action) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            action.accept(vanadium);
        }
    }
}
