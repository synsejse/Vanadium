package com.synsenetwork.vanadium.mixin.stats;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.io.BufferedReader;
import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Optional;

/** Reads and writes a player's statistics in the background ({@link AsyncPlayerIo}). */
@Mixin(ServerStatsCounter.class)
public abstract class ServerStatsCounterMixin {
    @Shadow
    @Final
    private static Gson GSON;

    @Shadow
    @Final
    private Path file;

    @Shadow
    protected abstract JsonElement toJson();

    @WrapMethod(method = "save")
    private void vanadium$saveAsync(Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            original.call();
            return;
        }

        AsyncPlayerIo playerIo = vanadium.asyncPlayerIo();
        if (!playerIo.isEnabled()) {
            playerIo.saveNow(this.file, original::call);
            return;
        }

        playerIo.saveJson(this.file, "stats", GSON, this.toJson());
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean vanadium$usePreloadedExists(Path path, LinkOption[] options, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        Optional<String> preloaded = vanadium == null ? null : vanadium.asyncPlayerIo().peekPreloadedText(path);
        return preloaded == null ? original.call(path, options) : preloaded.isPresent();
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)"
                    + "Ljava/io/BufferedReader;"))
    private BufferedReader vanadium$usePreloadedReader(Path path, Charset charset, Operation<BufferedReader> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        String preloaded = vanadium == null ? null : vanadium.asyncPlayerIo().takePreloadedText(path);
        return preloaded == null ? original.call(path, charset) : new BufferedReader(new StringReader(preloaded));
    }
}
