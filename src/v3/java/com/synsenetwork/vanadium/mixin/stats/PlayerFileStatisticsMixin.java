package com.synsenetwork.vanadium.mixin.stats;

import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFiles.LoadedText;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.minecraft.stats.ServerStatsCounter;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Vanilla writes a player's statistics while everybody waits, and reads and parses them during the join. Here
 * {@link PlayerFiles} does both, and has what isn't written yet.
 */
@Mixin(ServerStatsCounter.class)
public abstract class PlayerFileStatisticsMixin {
    @Shadow
    @Final
    private Path file;

    @Shadow
    protected abstract JsonElement toJson();

    @WrapMethod(method = "save")
    private void vanadium$handOver(Operation<Void> original) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files == null) {
            original.call();
        } else {
            files.saveText(this.file, this.toJson());
        }
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean vanadium$loadNewest(Path path, LinkOption[] options, Operation<Boolean> original,
            @Share("loaded") LocalRef<LoadedText> loaded) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files == null) {
            return original.call(path, options);
        }
        loaded.set(files.loadText(path));
        return loaded.get().exists();
    }

    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)"
                    + "Ljava/io/BufferedReader;"))
    private BufferedReader vanadium$openNothing(Path path, Charset charset, Operation<BufferedReader> original,
            @Share("loaded") LocalRef<LoadedText> loaded) {
        return loaded.get() == null ? original.call(path, charset) : new BufferedReader(Reader.nullReader());
    }

    /** What it throws if the file can't be read is for vanilla to report. */
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/StrictJsonParser;parse(Ljava/io/Reader;)Lcom/google/gson/JsonElement;"))
    private JsonElement vanadium$useLoaded(Reader reader, Operation<JsonElement> original,
            @Share("loaded") LocalRef<LoadedText> loaded) throws IOException {
        return loaded.get() == null ? original.call(reader) : loaded.get().content();
    }
}
