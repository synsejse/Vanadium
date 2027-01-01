package com.synsenetwork.vanadium.save;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.netty.channel.Channel;
import net.minecraft.resources.Identifier;
import net.minecraft.server.jsonrpc.JsonRPCErrors;
import net.minecraft.util.GsonHelper;
import org.jspecify.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.Iterator;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;

/**
 * The saves that one client of the management server asks for. The response follows once the save has ended, and
 * neither the server nor the connection's event loop waits for that. As in vanilla, the client's requests are handled
 * one after the other, in a batch too, so those behind a save wait for its end. Other clients don't.
 *
 * <p>The connection's event loop.
 */
public final class ManagementSaves {
    private static final Identifier SAVE = Identifier.withDefaultNamespace("server/save");

    /** A message with a save in it, and how far it has been handled. */
    private static final class Message {
        private final Iterator<JsonElement> requests;

        /** Null if the request came alone. */
        private final @Nullable JsonArray batchResponses;

        private Message(JsonElement message) {
            boolean isBatch = message.isJsonArray();
            this.requests = isBatch ? message.getAsJsonArray().iterator() : List.of(message).iterator();
            this.batchResponses = isBatch ? new JsonArray() : null;
        }
    }

    private final Channel channel;
    private final ManagementConnectionAccess connection;

    /** What has arrived behind {@link #current}. */
    private final Queue<JsonElement> held = new ArrayDeque<>();

    /** Null if no save is under way. */
    private @Nullable Message current;

    /** Null except while the connection handles a request of {@link #current}. */
    private @Nullable SaveCall call;

    public ManagementSaves(Channel channel, ManagementConnectionAccess connection) {
        this.channel = channel;
        this.connection = connection;
    }

    /** Returns false if the message has nothing to do with a save, and the connection has to handle it. */
    public boolean take(JsonElement message) {
        if (this.current != null) {
            this.held.add(message);
            // The rest stays with the client. Only what was read together with this one can still follow.
            this.channel.config().setAutoRead(false);
            return true;
        }
        if (!hasSave(message)) {
            return false;
        }

        Message taken = new Message(message);
        this.current = taken;
        this.handleRest(taken);
        return true;
    }

    private static boolean hasSave(JsonElement message) {
        if (!message.isJsonArray()) {
            return isSave(message);
        }
        for (JsonElement request : message.getAsJsonArray()) {
            if (isSave(request)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isSave(JsonElement request) {
        if (!request.isJsonObject()) {
            return false;
        }
        JsonElement method = request.getAsJsonObject().get("method");
        return method != null && GsonHelper.isStringValue(method)
                && SAVE.equals(Identifier.tryParse(method.getAsString()));
    }

    /** The request that is being handled, if it can wait for a save. */
    public @Nullable SaveCall call() {
        return this.call;
    }

    /** Up to the next save, or the end of the message. */
    private void handleRest(Message message) {
        while (message.requests.hasNext()) {
            JsonObject request = message.requests.next().getAsJsonObject();
            SaveCall started = new SaveCall();
            this.call = started;
            JsonObject response;
            try {
                response = this.connection.vanadium$handle(request);
            } finally {
                this.call = null;
            }

            CompletableFuture<Boolean> saved = started.saved();
            if (saved != null) {
                saved.whenCompleteAsync((hasSaved, failure) -> this.endSave(message, response, hasSaved, failure),
                        this.channel.eventLoop());
                return;
            }
            this.respond(message, response);
        }

        if (message.batchResponses != null) {
            this.channel.writeAndFlush(message.batchResponses);
        }
        this.current = null;
    }

    /**
     * @param response what Minecraft answers to a save that has succeeded, or null if the client wants no response
     * @param hasSaved null if there is a failure
     */
    private void endSave(Message message, @Nullable JsonObject response, @Nullable Boolean hasSaved,
            @Nullable Throwable failure) {
        try {
            JsonObject actual = response;
            if (response != null && failure != null) {
                actual = JsonRPCErrors.INTERNAL_ERROR.createWithoutData(response.get("id"));
            } else if (response != null) {
                response.addProperty("result", hasSaved);
            }
            this.respond(message, actual);
            this.handleRest(message);
            this.receiveHeld();
        } catch (RuntimeException e) {
            this.fail(e);
        }
    }

    private void respond(Message message, @Nullable JsonObject response) {
        if (response == null) {
            return;
        }
        if (message.batchResponses != null) {
            message.batchResponses.add(response);
        } else {
            this.channel.writeAndFlush(response);
        }
    }

    /** Up to the next save. */
    private void receiveHeld() {
        while (this.current == null && !this.held.isEmpty()) {
            this.connection.vanadium$receive(this.held.remove());
        }
        if (this.current == null) {
            this.channel.config().setAutoRead(true);
        }
    }

    private void fail(RuntimeException failure) {
        try {
            this.connection.vanadium$fail(failure);
        } catch (Exception e) {
            e.addSuppressed(failure);
            this.channel.pipeline().fireExceptionCaught(e);
        }
    }
}
