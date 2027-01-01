package com.synsenetwork.vanadium.mixin.server.dedicated;

import com.synsenetwork.vanadium.save.ClientCallsAccess;
import com.synsenetwork.vanadium.save.WorldSaves;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.rcon.RconConsoleSource;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/**
 * RCON answers with what the command said before it returned, and backup scripts go by the end of
 * {@code /save-all flush}. So the client's own thread waits for that, and nobody else does.
 */
@Mixin(DedicatedServer.class)
public abstract class RconFlushMixin {
    @Unique
    private static final String VANADIUM$STOPPING = "The server is stopping. The command was not run";

    /**
     * @author Vanadium
     * @reason Vanilla collects the answers to all clients in one buffer, which each command empties. A client could get
     * what another one's command said, and the end of a save comes late enough to meet other commands.
     */
    @Overwrite
    public String runCommand(String command) {
        DedicatedServer server = (DedicatedServer) (Object) this;
        WorldSaves saves = WorldSavesAccess.of(server);
        RconConsoleSource source = new RconConsoleSource(server);
        AtomicReference<CompletableFuture<String>> started = new AtomicReference<>();
        boolean hasRun = ClientCallsAccess.of(server).submit(() -> {
            CompletableFuture<String> before = saves.newestReport();
            server.getCommands().performPrefixedCommand(source.createCommandSourceStack(), command);
            CompletableFuture<String> after = saves.newestReport();
            if (after != before) {
                started.set(after);
            }
            return true;
        }, () -> false).join();
        if (!hasRun) {
            return VANADIUM$STOPPING;
        }

        CompletableFuture<String> report = started.get();
        // The server thread has to end the save, and can't wait for that here.
        if (report != null && !server.isSameThread()) {
            // The source has been told by then, if the command lets it hear anything.
            report.join();
        }
        return source.getCommandResponse();
    }

    /** Before the server waits for the threads of RCON's clients. */
    @Inject(method = "onServerExit", at = @At("HEAD"))
    private void vanadium$abandonSaves(CallbackInfo ci) {
        WorldSavesAccess.of((DedicatedServer) (Object) this).abandon();
    }
}
