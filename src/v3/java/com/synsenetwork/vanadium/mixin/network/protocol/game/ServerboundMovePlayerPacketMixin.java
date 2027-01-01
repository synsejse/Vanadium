package com.synsenetwork.vanadium.mixin.network.protocol.game;

import com.synsenetwork.vanadium.player.PlayerMove;
import com.synsenetwork.vanadium.player.PlayerMoveAccess;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/** Carries what a worker finds out about this very move through vanilla's packet queue. */
@Mixin(ServerboundMovePlayerPacket.class)
public abstract class ServerboundMovePlayerPacketMixin implements PlayerMoveAccess {
    @Unique
    private @Nullable PlayerMove vanadium$move;

    @Override
    public @Nullable PlayerMove vanadium$move() {
        return this.vanadium$move;
    }

    @Override
    public void vanadium$setMove(PlayerMove move) {
        this.vanadium$move = move;
    }
}
