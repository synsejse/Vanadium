package com.synsenetwork.vanadium.save;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import io.netty.channel.embedded.EmbeddedChannel;
import net.minecraft.server.jsonrpc.JsonRPCErrors;
import net.minecraft.server.jsonrpc.JsonRPCUtils;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** When a management client is answered, and in which order, with saves that end when a test says so. */
@Timeout(60)
final class ManagementSavesTest {
    private static final String SAVE = "minecraft:server/save";
    private static final String OTHER = "minecraft:server/status";

    /** Stands in for Minecraft's connection. */
    private static final class TestConnection implements ManagementConnectionAccess {
        private final EmbeddedChannel channel = new EmbeddedChannel();
        private final ManagementSaves saves = new ManagementSaves(this.channel, this);

        /** The IDs of all requests so far, as JSON. */
        private final List<String> handled = new ArrayList<>();

        /** One for each save that has started. */
        private final List<CompletableFuture<Boolean>> started = new ArrayList<>();
        private @Nullable RuntimeException failure;

        @Override
        public void vanadium$receive(JsonElement message) {
            if (this.saves.take(message)) {
                return;
            }
            assertNull(this.saves.call(), "a request without a save could wait for one");
            JsonObject response = this.vanadium$handle(message.getAsJsonObject());
            if (response != null) {
                this.channel.writeAndFlush(response);
            }
        }

        @Override
        public @Nullable JsonObject vanadium$handle(JsonObject request) {
            JsonElement id = request.get("id");
            this.handled.add(String.valueOf(id));
            if (request.has("params")) {
                return JsonRPCErrors.INVALID_PARAMS.createWithoutData(id);
            }

            if (!request.get("method").getAsString().equals(OTHER)) {
                CompletableFuture<Boolean> saved = new CompletableFuture<>();
                this.started.add(saved);
                Objects.requireNonNull(this.saves.call()).run(() -> {
                    Objects.requireNonNull(SaveCall.current()).answerWith(saved);
                    return true;
                });
            }
            return id == null ? null : JsonRPCUtils.createSuccessResult(id, new JsonPrimitive(true));
        }

        @Override
        public void vanadium$fail(RuntimeException failure) {
            this.failure = failure;
            this.channel.close();
        }
    }

    private final TestConnection connection = new TestConnection();
    private final EmbeddedChannel channel = this.connection.channel;

    @AfterEach
    void close() {
        this.channel.finishAndReleaseAll();
    }

    private static String request(int id, String method) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\"}";
    }

    private static String notification(String method) {
        return "{\"jsonrpc\":\"2.0\",\"method\":\"" + method + "\"}";
    }

    private void receive(String message) {
        this.connection.vanadium$receive(JsonParser.parseString(message));
    }

    private void endSave(int index, boolean hasSaved) {
        this.connection.started.get(index).complete(hasSaved);
        this.channel.runPendingTasks();
    }

    private void assertResponse(int id, boolean result) {
        JsonObject response = assertInstanceOf(JsonObject.class, this.channel.readOutbound());
        assertEquals(JsonRPCUtils.createSuccessResult(new JsonPrimitive(id), new JsonPrimitive(result)).toString(),
                response.toString());
    }

    private void assertSilent() {
        assertNull(this.channel.readOutbound(), "the client got an answer too early or twice");
    }

    @Test
    void theResponseWaitsForTheEndAndHasItsResult() {
        this.receive(request(1, SAVE));
        this.channel.runPendingTasks();
        this.assertSilent();
        this.endSave(0, true);
        this.assertResponse(1, true);

        this.receive(request(2, SAVE));
        this.assertSilent();
        this.endSave(1, false);
        this.assertResponse(2, false);
        this.assertSilent();
    }

    /** Minecraft takes a method without a namespace, too. */
    @Test
    void aSaveIsKnownByBothOfItsNames() {
        this.receive(request(1, "server/save"));
        this.assertSilent();
        this.endSave(0, true);
        this.assertResponse(1, true);
    }

    @Test
    void laterRequestsOfTheClientKeepTheirOrder() {
        this.receive(request(1, SAVE));
        assertTrue(this.channel.config().isAutoRead());
        this.receive(request(2, OTHER));
        this.receive(request(3, SAVE));
        this.receive(request(4, OTHER));
        assertEquals(List.of("1"), this.connection.handled);
        assertFalse(this.channel.config().isAutoRead(), "a client could fill the memory during a save");

        this.endSave(0, true);
        assertEquals(List.of("1", "2", "3"), this.connection.handled);
        this.assertResponse(1, true);
        this.assertResponse(2, true);
        this.assertSilent();
        assertFalse(this.channel.config().isAutoRead());

        this.endSave(1, true);
        assertEquals(List.of("1", "2", "3", "4"), this.connection.handled);
        this.assertResponse(3, true);
        this.assertResponse(4, true);
        assertTrue(this.channel.config().isAutoRead(), "the client is not read any more");
    }

    @Test
    void oneClientDoesNotWaitForAnother() {
        this.receive(request(1, SAVE));
        TestConnection other = new TestConnection();
        other.vanadium$receive(JsonParser.parseString(request(1, OTHER)));
        assertInstanceOf(JsonObject.class, other.channel.readOutbound());
        this.assertSilent();
        other.channel.finishAndReleaseAll();
    }

    @Test
    void aBatchIsAnsweredAtOnceAfterItsLastSave() {
        this.receive("[" + request(1, OTHER) + "," + request(2, SAVE) + "," + notification(SAVE) + ","
                + request(3, OTHER) + "]");
        assertEquals(List.of("1", "2"), this.connection.handled);
        this.endSave(0, false);
        assertEquals(List.of("1", "2", "null"), this.connection.handled);
        this.assertSilent();

        this.endSave(1, true);
        JsonArray responses = assertInstanceOf(JsonArray.class, this.channel.readOutbound());
        assertEquals(3, responses.size(), "the notification was answered, or a request was not");
        for (int i = 0; i < responses.size(); i++) {
            JsonObject response = responses.get(i).getAsJsonObject();
            assertEquals(i + 1, response.get("id").getAsInt());
            assertEquals(i != 1, response.get("result").getAsBoolean());
        }
        this.assertSilent();
    }

    @Test
    void aNotificationHoldsTheNextRequestAndGetsNoResponse() {
        this.receive(notification(SAVE));
        this.receive(request(1, OTHER));
        this.assertSilent();
        this.endSave(0, true);
        this.assertResponse(1, true);
        this.assertSilent();
    }

    @Test
    void aSaveThatCannotStartIsAnError() {
        this.receive(request(1, SAVE));
        this.receive(request(2, OTHER));
        this.connection.started.getFirst().completeExceptionally(new IOException("the test fails the save"));
        this.channel.runPendingTasks();

        JsonObject response = assertInstanceOf(JsonObject.class, this.channel.readOutbound());
        assertEquals(JsonRPCErrors.INTERNAL_ERROR.createWithoutData(new JsonPrimitive(1)).toString(),
                response.toString());
        this.assertResponse(2, true);
    }

    @Test
    void aWrongRequestIsAnsweredAtOnce() {
        this.receive("{\"id\":1,\"method\":\"" + SAVE + "\",\"params\":[7]}");
        JsonObject response = assertInstanceOf(JsonObject.class, this.channel.readOutbound());
        assertTrue(response.has("error"));
        this.receive(request(2, OTHER));
        this.assertResponse(2, true);
    }

    /** Minecraft closes the connection for it, and nothing behind it is handled. */
    @Test
    void whatIsWrongBehindASaveFailsTheConnection() {
        this.receive("[" + request(1, SAVE) + ",7," + request(2, OTHER) + "]");
        this.endSave(0, true);
        assertInstanceOf(IllegalStateException.class, this.connection.failure);
        assertEquals(List.of("1"), this.connection.handled);
        assertFalse(this.channel.isOpen());
    }

    @Test
    void aClientMayLeaveDuringItsSave() {
        this.receive(request(1, SAVE));
        this.receive(request(2, OTHER));
        this.channel.close();
        this.endSave(0, true);
        assertNull(this.connection.failure);
        assertEquals(List.of("1", "2"), this.connection.handled, "what the client had sent before was dropped");
    }
}
