package com.synsenetwork.vanadium.mixin.server.players;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

import java.net.SocketAddress;
import java.nio.file.Path;
import java.util.List;

/**
 * Keeps joins off the disk, where vanilla looks for the statistics. Nobody new may join while {@link PlayerFiles}
 * keeps too many files that the disk doesn't take.
 */
@Mixin(PlayerList.class)
public abstract class PlayerFileListMixin {
    @Shadow
    @Final
    private List<ServerPlayer> players;

    @WrapMethod(method = "locateStatsFile")
    private Path vanadium$useKnownStatistics(GameProfile profile, Operation<Path> original) {
        PlayerFiles files = PlayerFilesAccess.current();
        Path known = files == null ? null : files.knownStatistics(profile.id());
        return known == null ? original.call(profile) : known;
    }

    @WrapMethod(method = "canPlayerLogin")
    private @Nullable Component vanadium$refuseWithoutRoom(SocketAddress address, NameAndId player,
            Operation<@Nullable Component> original) {
        Component refusal = original.call(address, player);
        PlayerFiles files = PlayerFilesAccess.current();
        if (refusal != null || files == null || files.hasRoom(this.players.size())) {
            return refusal;
        }
        return Component.literal("The server can't save its players at the moment. Please try again later.");
    }
}
