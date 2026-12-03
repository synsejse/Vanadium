package com.synsenetwork.vanadium.mixin.server.players;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.io.AsyncPlayerIo;
import java.util.Optional;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.PlayerList;
import org.spongepowered.asm.mixin.Mixin;

@Mixin(PlayerList.class)
public abstract class PlayerListMixin {
    @WrapMethod(method = "loadPlayerData")
    private Optional<CompoundTag> vanadium$usePreloadedPlayerData(NameAndId nameAndId,
            Operation<Optional<CompoundTag>> original) {
        Optional<CompoundTag> cached = AsyncPlayerIo.getPreloadedPlayerData(nameAndId.id());
        if (cached != null) return cached;
        return original.call(nameAndId);
    }
}
