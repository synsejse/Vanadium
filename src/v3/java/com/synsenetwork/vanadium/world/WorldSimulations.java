package com.synsenetwork.vanadium.world;

import com.synsenetwork.vanadium.VanadiumServer;
import net.minecraft.server.level.ServerLevel;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.ArrayList;
import java.util.List;

/**
 * Gives each level of a server its {@link WorldSimulation}, however many there are and whenever they load. One per
 * server, which closes it after the last turn and before vanilla saves. Server thread.
 */
public final class WorldSimulations implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private final VanadiumServer server;
    private final List<WorldSimulation> simulations = new ArrayList<>();

    /**
     * The number of the next level. None is used twice: the slots of a level that has closed stay, and one that loads
     * again under the same name must not find them.
     */
    private int nextDimension;

    public WorldSimulations(VanadiumServer server) {
        this.server = server;
    }

    /** When a level has loaded, before its first tick. Chunks may be loaded by then. */
    public void start(ServerLevel level) {
        if (level.getServer() != this.server.server()) {
            throw new IllegalArgumentException(level + " belongs to another server");
        }
        if (WorldSimulation.of(level) != null) {
            throw new IllegalStateException(level + " is simulated already");
        }

        WorldSimulation simulation = new WorldSimulation(this.server, level, this.nextDimension++);
        this.simulations.add(simulation);
        ((WorldSimulationAccess) level).vanadium$setSimulation(simulation);
    }

    /** When a level goes, before it is saved for the last time. Does nothing for one that has no simulation. */
    public void close(ServerLevel level) {
        WorldSimulation simulation = WorldSimulation.of(level);
        if (simulation != null) {
            this.simulations.remove(simulation);
            this.end(simulation);
        }
    }

    /** Closes the simulations of all levels. Calling it again does nothing. */
    @Override
    public void close() {
        for (WorldSimulation simulation : this.simulations) {
            this.end(simulation);
        }
        this.simulations.clear();
    }

    private void end(WorldSimulation simulation) {
        ServerLevel level = simulation.level();
        try {
            simulation.close();
        } catch (RuntimeException e) {
            // The other levels have to be closed as well, and vanilla has to save the players and what there is.
            LOGGER.error("Not everything that Vanadium simulated in {} could be handed to Minecraft. The save may lack "
                    + "the latest changes of its mobs", level.dimension().identifier(), e);
        } finally {
            // Not before: what the mobs change in the world at last still goes through the level's hooks.
            ((WorldSimulationAccess) level).vanadium$setSimulation(null);
        }
    }
}
