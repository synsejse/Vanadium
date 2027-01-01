package com.synsenetwork.vanadium.mixin.network;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.network.HeldInput;
import com.synsenetwork.vanadium.network.JoiningConnectionAccess;
import com.synsenetwork.vanadium.network.PlayerConnectionAccess;
import net.minecraft.network.PacketListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.configuration.ServerboundFinishConfigurationPacket;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

/**
 * Packets of a player whose chunks are still loading wait for them; see {@link HeldInput}. The last packet of a
 * client's configuration spawns the player, which waits for what it needs as well; see {@link JoiningConnectionAccess}.
 */
@Mixin(targets = "net.minecraft.network.PacketProcessor$ListenerAndPacket")
public abstract class ListenerAndPacketMixin {
    @Shadow
    @Final
    private PacketListener listener;

    @Shadow
    @Final
    private Packet<?> packet;

    @WrapMethod(method = "handle")
    private void vanadium$handleOrHold(Operation<Void> original) {
        if (this.listener instanceof PlayerConnectionAccess player) {
            HeldInput input = player.vanadium$heldInput();
            if (input.holds(this.packet)) {
                input.add(this.packet, original::call);
                return;
            }
        }
        if (this.packet instanceof ServerboundFinishConfigurationPacket
                && this.listener instanceof JoiningConnectionAccess joining && Vanadium.config().enabled) {
            joining.vanadium$joinWhenReady(original::call);
            return;
        }

        original.call();
    }
}
