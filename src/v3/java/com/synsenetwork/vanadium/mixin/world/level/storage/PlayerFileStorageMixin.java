package com.synsenetwork.vanadium.mixin.world.level.storage;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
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

/**
 * Vanilla compresses, writes and replaces a player's {@code .dat} while everybody waits. Here the server thread only
 * copies the player, and {@link PlayerFiles} does the rest.
 */
@Mixin(PlayerDataStorage.class)
public abstract class PlayerFileStorageMixin {
    @Shadow
    @Final
    private static Logger LOGGER;

    @Shadow
    @Final
    private File playerDir;

    @WrapMethod(method = "save")
    private void vanadium$handOver(Player player, Operation<Void> original) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files == null) {
            original.call(player);
            return;
        }

        CompoundTag content;
        try (ProblemReporter.ScopedCollector reporter =
                new ProblemReporter.ScopedCollector(player.problemPath(), LOGGER)) {
            TagValueOutput output = TagValueOutput.createWithContext(reporter, player.registryAccess());
            player.saveWithoutId(output);
            content = output.buildResult();
        } catch (Exception e) {
            // As in vanilla, one player who can't be saved doesn't keep the others from it.
            LOGGER.error("Failed to save player data for {}", player.getPlainTextName(), e);
            files.noteUnsaved();
            return;
        }
        files.saveData(this.playerDir.toPath(), player.getUUID(), content);
    }

    @WrapMethod(method = "load(Lnet/minecraft/server/players/NameAndId;)Ljava/util/Optional;")
    private Optional<CompoundTag> vanadium$loadNewest(NameAndId player, Operation<Optional<CompoundTag>> original) {
        PlayerFiles files = PlayerFilesAccess.current();
        if (files == null) {
            return original.call(player);
        }
        return files.loadData(this.playerDir.toPath(), player.id(), () -> original.call(player));
    }
}
