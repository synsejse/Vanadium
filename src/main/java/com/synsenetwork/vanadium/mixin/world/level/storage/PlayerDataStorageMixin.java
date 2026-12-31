package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.storage.PlayerDataStorage;
import net.minecraft.world.level.storage.TagValueOutput;
import org.slf4j.Logger;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.io.File;
import java.util.Optional;

/** Reads and writes players' {@code .dat} files in the background ({@link AsyncPlayerIo}). */
@Mixin(PlayerDataStorage.class)
public abstract class PlayerDataStorageMixin {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    @Final
    private File playerDir;

    @WrapMethod(method = "save")
    private void vanadium$saveAsync(Player player, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null) {
            original.call(player);
            return;
        }

        AsyncPlayerIo playerIo = vanadium.asyncPlayerIo();
        if (!playerIo.isEnabled()) {
            playerIo.savePlayerDataNow(this.playerDir.toPath(), player.getUUID(), () -> original.call(player));
            return;
        }

        CompoundTag tag;
        try (ProblemReporter.ScopedCollector collector = new ProblemReporter.ScopedCollector(player.problemPath(),
                LOGGER)) {
            TagValueOutput output = TagValueOutput.createWithContext(collector, player.registryAccess());
            player.saveWithoutId(output);
            tag = output.buildResult();
        } catch (Exception e) {
            // As in vanilla: a mod's data that cannot be saved must not keep everybody else's from it.
            LOGGER.warn("Failed to save player data for {}", player.getPlainTextName(), e);
            return;
        }
        playerIo.savePlayerData(this.playerDir.toPath(), player.getUUID(), tag);
    }

    @WrapMethod(method = "load(Lnet/minecraft/server/players/NameAndId;Ljava/lang/String;)Ljava/util/Optional;")
    private Optional<CompoundTag> vanadium$awaitPendingBeforeLoad(NameAndId nameAndId, String suffix,
                                                                  Operation<Optional<CompoundTag>> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium != null) {
            vanadium.asyncPlayerIo().awaitPending(this.playerDir.toPath().resolve(nameAndId.id() + ".dat"));
        }
        return original.call(nameAndId, suffix);
    }
}
