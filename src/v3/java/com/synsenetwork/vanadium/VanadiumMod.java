package com.synsenetwork.vanadium;

import com.synsenetwork.vanadium.commands.VanadiumCommand;
import com.synsenetwork.vanadium.travel.DragonArena;
import com.synsenetwork.vanadium.travel.PlayerRespawn;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.api.DedicatedServerModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.fabric.api.event.Event;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.resources.Identifier;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;

import java.util.function.Consumer;

/**
 * The mod's entry point, on dedicated servers only: gives every server that starts its {@link VanadiumServer}.
 *
 * <p>What the turns work on hooks into the same events, on the server thread:
 * <ol>
 * <li>{@code SERVER_STARTING}: the {@link VanadiumServer} is there, before any level. Generation can run.
 * <li>{@code SERVER_STARTED}: systems admit their owners. {@link VanadiumServer#requireRunning} still refuses.
 * <li>The first {@code START_SERVER_TICK}: the simulation starts, and every owner gets a signal.
 * <li>{@code SERVER_STOPPING}, phase {@link #STOP_TURNS}: no turn runs after it. What needs turns to finish its work
 * registers in a phase that it orders before this one.
 * <li>{@code SERVER_STOPPING}, default phase: the published state is final, and can be handed to vanilla.
 * <li>Vanilla saves and closes the levels.
 * <li>{@code SERVER_STOPPED}: the {@link VanadiumServer} is gone.
 * </ol>
 * A server that fails to start goes through the last four, too, and may have no levels then.
 */
public final class VanadiumMod implements DedicatedServerModInitializer {
    /** The phase of {@code SERVER_STOPPING} that ends the turns, before the default one. */
    public static final Identifier STOP_TURNS = Identifier.fromNamespaceAndPath("vanadium", "stop_turns");

    static final Logger LOGGER = LogManager.getLogger("Vanadium");

    @Override
    public void onInitializeServer() {
        LOGGER.warn("This development alpha of Vanadium 3 can lose or damage world data. "
                + "Use it only with disposable worlds");

        CommandRegistrationCallback.EVENT.register((dispatcher, _, _) -> new VanadiumCommand().register(dispatcher));
        ServerLifecycleEvents.SERVER_STARTING.register(VanadiumServer::start);
        ServerLevelEvents.LOAD.register((_, level) -> withServer(vanadium -> vanadium.worlds().start(level)));
        ServerLevelEvents.UNLOAD.register((_, level) -> withServer(vanadium -> vanadium.worlds().close(level)));
        ServerEntityEvents.ENTITY_UNLOAD.register((entity, level) -> {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                simulation.entityUnloaded(entity);
            }
        });
        ServerTickEvents.START_SERVER_TICK.register(_ -> withServer(VanadiumServer::syncPolicy));
        ServerTickEvents.END_LEVEL_TICK.register(level -> {
            WorldSimulation simulation = WorldSimulation.of(level);
            if (simulation != null) {
                simulation.machines().endTick();
                simulation.furnaces().endTick();
                simulation.due().endTick();
                simulation.blasts().endTick();
                simulation.probes().tick();
                simulation.travel().endTick();
            }
        });
        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(STOP_TURNS, Event.DEFAULT_PHASE);
        ServerLifecycleEvents.SERVER_STOPPING.register(STOP_TURNS, _ -> withServer(VanadiumServer::stopTurns));
        ServerLifecycleEvents.SERVER_STOPPING.register(PlayerRespawn::closeAll);
        ServerLifecycleEvents.SERVER_STOPPING.register(DragonArena::finishAll);
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> withServer(vanadium -> vanadium.worlds().close()));
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> VanadiumServer.stop());
    }

    /** A server that fails to start can still send shutdown events. */
    private static void withServer(Consumer<VanadiumServer> action) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            action.accept(vanadium);
        }
    }
}
