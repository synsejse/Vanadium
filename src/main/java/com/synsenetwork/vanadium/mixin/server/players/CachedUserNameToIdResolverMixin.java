package com.synsenetwork.vanadium.mixin.server.players;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import net.minecraft.server.players.CachedUserNameToIdResolver;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.io.File;
import java.util.List;
import java.util.stream.Stream;

/** Vanilla writes the names of the last 1,000 players on the server thread whenever one joins. */
@Mixin(CachedUserNameToIdResolver.class)
public abstract class CachedUserNameToIdResolverMixin {
    @Unique
    private static final int VANADIUM$SAVED = 1000;

    /** Whom the next save writes. Sorted before it is queued: every lookup changes what they are sorted by. */
    @Unique
    private volatile List<?> vanadium$latest = List.of();

    @Shadow
    @Final
    private File file;

    @Shadow
    private Stream<?> getTopMRUProfiles(int limit) {
        throw new AssertionError();
    }

    @WrapMethod(method = "save")
    private void vanadium$saveInBackground(Operation<Void> original) {
        this.vanadium$latest = this.getTopMRUProfiles(VANADIUM$SAVED).toList();
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            original.call();
            return;
        }

        AsyncPlayerIo playerIo = vanadium.asyncPlayerIo();
        if (playerIo.isEnabled()) {
            playerIo.saveUserCache(this.file.toPath(), original::call);
        } else {
            playerIo.saveNow(this.file.toPath(), original::call);
        }
    }

    @WrapOperation(method = "save", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/CachedUserNameToIdResolver;getTopMRUProfiles(I)"
                    + "Ljava/util/stream/Stream;"))
    private Stream<?> vanadium$writeLatest(CachedUserNameToIdResolver self, int limit, Operation<Stream<?>> original) {
        return this.vanadium$latest.stream();
    }
}
