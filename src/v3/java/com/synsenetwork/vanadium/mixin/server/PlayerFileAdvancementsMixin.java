package com.synsenetwork.vanadium.mixin.server;

import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Cancellable;
import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalRef;
import com.mojang.serialization.DataResult;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFiles.LoadedText;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.minecraft.server.PlayerAdvancements;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.Reader;
import java.nio.charset.Charset;
import java.nio.file.LinkOption;
import java.nio.file.Path;

/**
 * Vanilla writes a player's advancements while everybody waits, and reads and parses them during the join. Here
 * {@link PlayerFiles} does both, and has what isn't written yet.
 */
@Mixin(PlayerAdvancements.class)
public abstract class PlayerFileAdvancementsMixin {
    @Shadow
    @Final
    private Path playerSavePath;

    /** What can't be encoded throws here as it does in vanilla, before anything is handed over. */
    @ModifyExpressionValue(method = "save", at = @At(value = "INVOKE",
            target = "Lcom/mojang/serialization/Codec;encodeStart(Lcom/mojang/serialization/DynamicOps;"
                    + "Ljava/lang/Object;)Lcom/mojang/serialization/DataResult;"))
    private DataResult<JsonElement> vanadium$handOver(DataResult<JsonElement> encoded,
            @Cancellable CallbackInfo ci) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files != null) {
            files.saveText(this.playerSavePath, encoded.getOrThrow());
            ci.cancel();
        }
        return encoded;
    }

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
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

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)"
                    + "Ljava/io/BufferedReader;"))
    private BufferedReader vanadium$openNothing(Path path, Charset charset, Operation<BufferedReader> original,
            @Share("loaded") LocalRef<LoadedText> loaded) {
        return loaded.get() == null ? original.call(path, charset) : new BufferedReader(Reader.nullReader());
    }

    /** What it throws if the file can't be read is for vanilla to report. */
    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/util/StrictJsonParser;parse(Ljava/io/Reader;)Lcom/google/gson/JsonElement;"))
    private JsonElement vanadium$useLoaded(Reader reader, Operation<JsonElement> original,
            @Share("loaded") LocalRef<LoadedText> loaded) throws IOException {
        return loaded.get() == null ? original.call(reader) : loaded.get().content();
    }
}
