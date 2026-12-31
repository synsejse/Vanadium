package com.synsenetwork.vanadium.mixin.stats;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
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
        if (!AsyncPlayerIo.isEnabled()) {
            AsyncPlayerIo.saveNow(this.file, original::call);
            return;
        }

        AsyncPlayerIo.saveJson(this.file, "stats", GSON, this.toJson());
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean vanadium$usePreloadedExists(Path path, LinkOption[] options, Operation<Boolean> original) {
        Optional<String> preloaded = AsyncPlayerIo.peekPreloadedText(path);
        if (preloaded != null) {
            return preloaded.isPresent();
        }

        AsyncPlayerIo.awaitPending(path);
        return original.call(path, options);
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)"
                    + "Ljava/io/BufferedReader;"))
    private BufferedReader vanadium$usePreloadedReader(Path path, Charset charset, Operation<BufferedReader> original) {
        Optional<String> preloaded = AsyncPlayerIo.consumePreloadedText(path);
        if (preloaded != null && preloaded.isPresent()) {
            return new BufferedReader(new StringReader(preloaded.get()));
        }
        return original.call(path, charset);
    }
}
