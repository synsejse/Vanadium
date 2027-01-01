package com.synsenetwork.vanadium.mixin.server.jsonrpc;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.synsenetwork.vanadium.save.ClientCallsAccess;
import com.synsenetwork.vanadium.save.ManagementConnectionAccess;
import com.synsenetwork.vanadium.save.ManagementSaves;
import com.synsenetwork.vanadium.save.SaveCall;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.jsonrpc.Connection;
import net.minecraft.server.jsonrpc.internalapi.MinecraftApi;
import net.minecraft.server.jsonrpc.methods.InvalidRequestJsonRpcException;
import org.jspecify.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Vanilla answers a request before it returns. {@link ManagementSaves} answers those for a save at its end. The event
 * loop waits for the server thread in all others, and a server that stops refuses them.
 */
@Mixin(Connection.class)
public abstract class ManagementConnectionMixin implements ManagementConnectionAccess {
    @Shadow
    @Final
    private Channel channel;

    @Unique
    private ManagementSaves vanadium$saves;

    /** Of this handler. Null before the first message. */
    @Unique
    private ChannelHandlerContext vanadium$context;

    @Shadow
    protected abstract void channelRead0(ChannelHandlerContext context, JsonElement message);

    @Shadow
    abstract @Nullable JsonObject handleJsonObject(JsonObject request);

    @Shadow
    public abstract void exceptionCaught(ChannelHandlerContext context, Throwable cause) throws Exception;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void vanadium$createSaves(CallbackInfo ci) {
        this.vanadium$saves = new ManagementSaves(this.channel, this);
    }

    @WrapMethod(method = "channelRead0(Lio/netty/channel/ChannelHandlerContext;Lcom/google/gson/JsonElement;)V")
    private void vanadium$takeSaves(ChannelHandlerContext context, JsonElement message, Operation<Void> original) {
        this.vanadium$context = context;
        if (!this.vanadium$saves.take(message)) {
            original.call(context, message);
        }
    }

    @WrapOperation(method = "dispatchIncomingRequest", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/jsonrpc/internalapi/MinecraftApi;submit(Ljava/util/function/Supplier;)"
                    + "Ljava/util/concurrent/CompletableFuture;"))
    private CompletableFuture<JsonElement> vanadium$submitCall(MinecraftApi api, Supplier<JsonElement> method,
            Operation<CompletableFuture<JsonElement>> original) {
        // Minecraft has refused the request by now if there is no server yet.
        DedicatedServer server = Objects.requireNonNull(api.notificationManager().server());
        SaveCall call = this.vanadium$saves.call();
        Supplier<JsonElement> actual = call == null ? method : () -> call.run(method);
        return ClientCallsAccess.of(server).submit(actual, () -> {
            throw new InvalidRequestJsonRpcException("The server is stopping. The request was not run");
        });
    }

    @Override
    public void vanadium$receive(JsonElement message) {
        this.channelRead0(this.vanadium$context, message);
    }

    @Override
    public @Nullable JsonObject vanadium$handle(JsonObject request) {
        return this.handleJsonObject(request);
    }

    @Override
    public void vanadium$fail(RuntimeException failure) throws Exception {
        this.exceptionCaught(this.vanadium$context, failure);
    }
}
