package com.synsenetwork.vanadium.mixin.server.jsonrpc.internalapi;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.SaveCall;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.jsonrpc.internalapi.MinecraftServerStateServiceImpl;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Vanilla holds the server until a flushed save for a management client is on the disk. Here the save only begins, if
 * the client's connection can answer later. Anybody else still gets a save that has ended.
 */
@Mixin(MinecraftServerStateServiceImpl.class)
public abstract class ManagementSaveMixin {
    @WrapOperation(method = "saveEverything", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/dedicated/DedicatedServer;saveEverything(ZZZ)Z"))
    private boolean vanadium$requestSave(DedicatedServer server, boolean silent, boolean flush, boolean force,
            Operation<Boolean> original) {
        SaveCall call = SaveCall.current();
        if (call == null) {
            return original.call(server, silent, flush, force);
        }
        call.answerWith(WorldSavesAccess.of(server).request(flush));
        // The connection puts the result in its place.
        return true;
    }
}
