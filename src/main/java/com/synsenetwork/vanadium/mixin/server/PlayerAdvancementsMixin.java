package com.synsenetwork.vanadium.mixin.server;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.serialization.Codec;
import com.mojang.serialization.JsonOps;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import com.synsenetwork.vanadium.tick.CurrentWave;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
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

/**
 * Reads and writes a player's advancements in the background ({@link AsyncPlayerIo}), and gives their rewards after the
 * wave.
 */
@Mixin(PlayerAdvancements.class)
public abstract class PlayerAdvancementsMixin {
    @Shadow
    @Final
    private static Gson GSON;

    @Shadow
    @Final
    private Path playerSavePath;

    @Shadow
    @Final
    private Codec<PlayerAdvancements.Data> codec;

    @Shadow
    private PlayerAdvancements.Data asData() {
        throw new AssertionError();
    }

    /** Experience and items change the player, whom another tick may own: their arrow has just killed something. */
    @WrapOperation(method = "award", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/advancements/AdvancementRewards;grant("
                    + "Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void vanadium$rewardAfterWave(AdvancementRewards rewards, ServerPlayer player, Operation<Void> original) {
        CurrentWave.runAfterParallelWave(() -> original.call(rewards, player));
    }

    @WrapMethod(method = "save")
    private void vanadium$saveAsync(Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            original.call();
            return;
        }

        AsyncPlayerIo playerIo = vanadium.asyncPlayerIo();
        if (!playerIo.isEnabled()) {
            playerIo.saveNow(this.playerSavePath, original::call);
            return;
        }

        JsonElement json = this.codec.encodeStart(JsonOps.INSTANCE, this.asData()).getOrThrow();
        playerIo.saveJson(this.playerSavePath, "advancements", GSON, json);
    }

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;isRegularFile(Ljava/nio/file/Path;[Ljava/nio/file/LinkOption;)Z"))
    private boolean vanadium$usePreloadedExists(Path path, LinkOption[] options, Operation<Boolean> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        Optional<String> preloaded = vanadium == null ? null : vanadium.asyncPlayerIo().peekPreloadedText(path);
        return preloaded == null ? original.call(path, options) : preloaded.isPresent();
    }

    @WrapOperation(method = "load", at = @At(value = "INVOKE",
            target = "Ljava/nio/file/Files;newBufferedReader(Ljava/nio/file/Path;Ljava/nio/charset/Charset;)"
                    + "Ljava/io/BufferedReader;"))
    private BufferedReader vanadium$usePreloadedReader(Path path, Charset charset, Operation<BufferedReader> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        String preloaded = vanadium == null ? null : vanadium.asyncPlayerIo().takePreloadedText(path);
        return preloaded == null ? original.call(path, charset) : new BufferedReader(new StringReader(preloaded));
    }
}
