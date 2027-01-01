package com.synsenetwork.vanadium.mixin.network;

import io.netty.channel.Channel;
import net.minecraft.network.Connection;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/** The channel, whose event loop has the order of what vanilla sends. Set before the connection's first packet. */
@Mixin(Connection.class)
public interface ConnectionChannelAccessor {
    @Accessor("channel")
    Channel vanadium$channel();
}
