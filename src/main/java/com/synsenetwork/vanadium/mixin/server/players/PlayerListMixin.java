package com.synsenetwork.vanadium.mixin.server.players;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.UUID;

/** Saves players one at a time, and joins them with the data read ahead ({@link AsyncPlayerIo}). */
@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @Shadow
    public abstract @Nullable ServerPlayer getPlayer(UUID uuid);

    /** One player at a time during an autosave. Who left by then was saved on leaving. */
    @WrapOperation(method = "saveAll", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/players/PlayerList;save(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void vanadium$saveInSpareTime(PlayerList players, ServerPlayer player, Operation<Void> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (vanadium == null || !vanadium.spareTime().isAutosaving()) {
            original.call(players, player);
            return;
        }

        UUID uuid = player.getUUID();
        vanadium.spareTime().add(() -> {
            // Not the captured player: a respawn replaces it.
            ServerPlayer current = this.getPlayer(uuid);
            if (current != null) {
                original.call(players, current);
            }
            return false;
        });
    }

    @WrapMethod(method = "loadPlayerData")
    private Optional<CompoundTag> vanadium$usePreloadedPlayerData(NameAndId nameAndId,
                                                                  Operation<Optional<CompoundTag>> original) {
        VanadiumServer vanadium = VanadiumServer.instance();
        Optional<CompoundTag> preloaded = vanadium == null
                ? null : vanadium.asyncPlayerIo().preloadedPlayerData(nameAndId.id());
        return preloaded == null ? original.call(nameAndId) : preloaded;
    }
}
