package com.synsenetwork.vanadium.integration;

import com.google.common.net.HostAndPort;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.save.WorldSaves;
import com.synsenetwork.vanadium.save.WorldSavesAccess;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.jsonrpc.ManagementServer;
import net.minecraft.server.jsonrpc.internalapi.MinecraftApi;
import net.minecraft.server.jsonrpc.security.AuthenticationHandler;
import net.minecraft.server.jsonrpc.security.SecurityConfig;
import net.minecraft.server.rcon.thread.RconClient;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What clients of RCON and of the management server hear of flushed saves, over TCP. Two RCON commands that run
 * together each get their own answer. Two saves at once end in one that is refused and one that is answered at its end,
 * and the other client can go on meanwhile. Management clients that save at once all get a save, one after the other,
 * and the thread of their connections stays free. Only so many saves can wait. Both kinds of clients hear of a save
 * that fails. A server that stops ends the requested saves. It refuses what clients ask for from then on, and they
 * don't wait for it.
 */
final class SaveClientsChecks {
    private static final String COMMAND = "save-all flush";
    private static final String SAVING = Component.translatable("commands.save.saving").getString();
    private static final String SAVED = Component.translatable("commands.save.success").getString();
    private static final String FAILED = Component.translatable("commands.save.failed").getString();

    /** Their answers stay the same and differ from each other. */
    private static final List<String> CONTROLS = List.of("seed", "difficulty");

    private static final String SAVE_METHOD = "minecraft:server/save";
    private static final String OTHER_METHOD = "minecraft:serversettings/difficulty";

    /** For servers that only listen on this machine, and only during the checks. */
    private static final String PASSWORD = "vanadium-checks";

    /** Nobody loads it. In another region than what the other checks save. */
    private static final ChunkPos HELD = new ChunkPos(700, 700);

    /** Far more saves than may wait. */
    private static final int TOO_MANY_SAVES = 1000;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** A client of Minecraft's RCON thread. Its commands run one after the other on a thread of its own. */
    private static final class RconPeer implements AutoCloseable {
        private static final int AUTHENTICATE = 3;
        private static final int EXECUTE = 2;

        private final Socket socket;
        private final ExecutorService thread =
                Executors.newSingleThreadExecutor(Thread.ofPlatform().daemon().name("RCON peer").factory());

        /** Of the newest request. Only the peer's thread has it. */
        private int id;

        private RconPeer(DedicatedServer server) {
            InetAddress loopback = InetAddress.getLoopbackAddress();
            try (ServerSocket listener = new ServerSocket(0, 1, loopback)) {
                this.socket = new Socket(loopback, listener.getLocalPort());
                new RconClient(server, PASSWORD, listener.accept()).start();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.send(AUTHENTICATE, PASSWORD);
        }

        private CompletableFuture<String> run(String command) {
            return this.send(EXECUTE, command);
        }

        private CompletableFuture<String> send(int type, String text) {
            return CompletableFuture.supplyAsync(() -> {
                try {
                    return this.exchange(type, text);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }, this.thread);
        }

        private String exchange(int type, String text) throws IOException {
            this.id++;
            byte[] content = text.getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream request = new ByteArrayOutputStream();
            DataOutputStream fields = new DataOutputStream(request);
            // Two integers in front, and two zeros at the end.
            fields.writeInt(Integer.reverseBytes(content.length + 10));
            fields.writeInt(Integer.reverseBytes(this.id));
            fields.writeInt(Integer.reverseBytes(type));
            fields.write(content);
            fields.writeShort(0);
            // In one piece, because Minecraft takes what it reads at once for the whole packet.
            this.socket.getOutputStream().write(request.toByteArray());

            DataInputStream input = new DataInputStream(this.socket.getInputStream());
            int length = Integer.reverseBytes(input.readInt());
            int answered = Integer.reverseBytes(input.readInt());
            check(answered == this.id, () -> "RCON answered request " + answered + " instead of " + this.id);
            input.readInt();
            byte[] answer = input.readNBytes(length - 10);
            input.readShort();
            return new String(answer, StandardCharsets.UTF_8);
        }

        @Override
        public void close() {
            try {
                this.socket.close();
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            this.thread.shutdownNow();
        }
    }

    /** A client of a management server. */
    private static final class ManagementPeer implements WebSocket.Listener {
        /** In the order of their arrival. */
        private final List<JsonObject> responses = new CopyOnWriteArrayList<>();
        private final StringBuilder partial = new StringBuilder();
        private final CompletableFuture<WebSocket> socket;

        /** Done once the newest request is sent. Only one may be under way. */
        private CompletableFuture<WebSocket> sent;

        private ManagementPeer(HttpClient http, int port, String key) {
            this.socket = http.newWebSocketBuilder().header("Authorization", AuthenticationHandler.BEARER_PREFIX + key)
                    .buildAsync(URI.create("ws://127.0.0.1:" + port + "/"), this);
            this.sent = this.socket;
        }

        @Override
        public @Nullable CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            this.partial.append(data);
            if (last) {
                this.responses.add(JsonParser.parseString(this.partial.toString()).getAsJsonObject());
                this.partial.setLength(0);
            }
            webSocket.request(1);
            return null;
        }

        private void send(String request) {
            this.sent = this.sent.thenCompose(open -> open.sendText(request, true));
        }

        private boolean hasResponses(int count) {
            check(this.responses.size() <= count, () -> "a management client got too much: " + this.responses);
            return this.responses.size() == count;
        }

        private void checkResult(int index, int id, String result) {
            JsonObject response = this.responses.get(index);
            check(response.get("id").getAsInt() == id && response.has("result")
                            && response.get("result").toString().equals(result),
                    () -> "the management client got " + response + " instead of " + result + " for request " + id);
        }
    }

    private final DedicatedServer server;
    private final WorldSaves saves;
    private CountDownLatch released = new CountDownLatch(0);

    private @Nullable RconPeer first;
    private @Nullable RconPeer second;

    /** Of {@link #CONTROLS}, by a client that is alone. */
    private List<CompletableFuture<String>> controls = List.of();

    /** Of the two clients, in their order. */
    private List<CompletableFuture<String>> answers = List.of();

    /** To the same commands, during a save. */
    private List<CompletableFuture<String>> answersMeanwhile = List.of();

    private final HttpClient http = HttpClient.newHttpClient();
    private @Nullable EventLoopGroup managementThread;
    private @Nullable ManagementPeer saver;
    private @Nullable ManagementPeer other;

    /** Wait behind the save of {@link #other}. */
    private final List<CompletableFuture<Boolean>> waitingSaves = new ArrayList<>();

    private boolean finished;
    private @Nullable CompletableFuture<Boolean> lastSave;

    /** Needs to be created after {@link SaveFlushChecks}, whose own save has to come first when the server stops. */
    SaveClientsChecks(MinecraftServer server) {
        this.server = (DedicatedServer) server;
        this.saves = WorldSavesAccess.of(server);
        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    void schedule(TickedChecks checks) {
        this.scheduleAnswers(checks);
        this.scheduleRconSaves(checks);
        this.scheduleManagement(checks);
        // The clients stay connected for the stop.
        checks.then("save clients: done", () -> this.finished = true);
    }

    private void scheduleAnswers(TickedChecks checks) {
        checks.then("save clients: connect to RCON", () -> {
            RconPeer peer = new RconPeer(this.server);
            this.first = peer;
            this.second = new RconPeer(this.server);
            this.controls = CONTROLS.stream().map(peer::run).toList();
        });
        checks.await("save clients: RCON answers a client that is alone", LIMIT, () -> allDone(this.controls));
        checks.then("save clients: two commands that wait together get their own answers", () -> {
            check(!this.control(0).isEmpty() && !this.control(1).isEmpty()
                    && !this.control(0).equals(this.control(1)), "the control commands can't be told apart");
            this.answers = this.runTogether();
        });
        checks.await("save clients: both are answered", LIMIT, () -> allDone(this.answers));
        checks.then("save clients: the answers are not mixed", () -> this.checkControls(this.answers));
    }

    /**
     * Runs both controls in one go after this step. The server thread is busy here, so it waits until both commands
     * have got as far as they can without it.
     */
    private List<CompletableFuture<String>> runTogether() {
        List<CompletableFuture<String>> running = List.of(new CompletableFuture<>(), new CompletableFuture<>());
        for (int i = 0; i < running.size(); i++) {
            CompletableFuture<String> answer = running.get(i);
            String command = CONTROLS.get(i);
            Thread client = Thread.ofPlatform().daemon().start(() -> this.complete(answer, command));
            Threads.await(() -> client.getState() == Thread.State.WAITING || answer.isDone(),
                    "a command did not get to the server thread");
            check(!answer.isDone(), "a command did not wait for the server thread");
        }
        return running;
    }

    private void complete(CompletableFuture<String> answer, String command) {
        try {
            answer.complete(this.server.runCommand(command));
        } catch (Throwable t) {
            answer.completeExceptionally(t);
        }
    }

    private void scheduleRconSaves(TickedChecks checks) {
        checks.then("save clients: two RCON clients save while a region file is held", () -> {
            this.hold();
            this.answers = List.of(this.first().run(COMMAND), this.second().run(COMMAND));
        });
        // The one that is refused needs the other one's save to have begun, and that can't end yet.
        checks.await("save clients: one of them is refused", LIMIT,
                () -> this.answers.stream().anyMatch(CompletableFuture::isDone));
        checks.then("save clients: the refused one goes on", () -> {
            String refusal = this.answers.get(this.refused()).join();
            check(refusal.contains("still running") && !refusal.contains(SAVING) && !refusal.contains(SAVED),
                    () -> "the refused client got " + refusal);
            check(!this.answers.get(1 - this.refused()).isDone(), "RCON got an answer before the held file");
            RconPeer peer = this.refused() == 0 ? this.first() : this.second();
            this.answersMeanwhile = CONTROLS.stream().map(peer::run).toList();
        });
        checks.await("save clients: it is answered during the save", LIMIT, () -> allDone(this.answersMeanwhile));
        checks.then("save clients: let the file go", () -> {
            this.checkControls(this.answersMeanwhile);
            check(this.answers.stream().filter(CompletableFuture::isDone).count() == 1,
                    "RCON got an answer before the held file");
            this.released.countDown();
        });
        checks.await("save clients: the other one hears of the end", LIMIT, () -> allDone(this.answers));
        checks.then("save clients: the end comes once and to nobody else", () -> {
            check(this.answers.stream().filter(answer -> answer.join().equals(SAVING + SAVED)).count() == 1,
                    () -> "RCON got " + this.answers.stream().map(CompletableFuture::join).toList());
            this.answers = List.of(this.first().run(CONTROLS.get(0)), this.second().run(CONTROLS.get(1)));
        });
        checks.await("save clients: both clients go on", LIMIT, () -> allDone(this.answers));
        checks.then("save clients: nothing of the save is left over", () -> {
            this.checkControls(this.answers);
            this.failNextSave();
            this.answers = List.of(this.first().run(COMMAND));
        });
        checks.await("save clients: RCON hears of the failure", LIMIT, () -> allDone(this.answers));
        checks.then("save clients: the failure names the part", () -> {
            String answer = this.answers.getFirst().join();
            check(answer.startsWith(SAVING + FAILED) && answer.contains("the chunks of minecraft:overworld")
                    && !answer.contains(SAVED), () -> "RCON got " + answer);
        });
    }

    /** The index of the client whose save was refused. Only while the other one waits. */
    private int refused() {
        return this.answers.getFirst().isDone() ? 0 : 1;
    }

    private void scheduleManagement(TickedChecks checks) {
        checks.then("save clients: connect to a management server", this::connectToManagement);
        checks.await("save clients: both management clients are connected", LIMIT,
                () -> allDone(List.of(this.saver().socket, this.other().socket)));
        checks.then("save clients: a management client saves while a region file is held", () -> {
            this.hold();
            this.saver().send(saveRequest(1, true));
            this.saver().send(request(2, OTHER_METHOD, ""));
        });
        checks.await("save clients: its save has begun", LIMIT, () -> !this.isIdle());
        checks.then("save clients: another management client asks for something else", () -> {
            this.other().send(request(1, OTHER_METHOD, ""));
            this.other().send(saveRequest(2, true));
        });
        // Both connections share a thread, and the server answers between ticks.
        checks.await("save clients: it is answered during the save", LIMIT, () -> this.other().hasResponses(1));
        checks.then("save clients: nobody hears of an end before the held file", () -> {
            check(this.saver().hasResponses(0), "a management client got an answer before the held file");
            check(this.other().hasResponses(1), "a waiting save was answered before the held file");
            this.fillRequests();
            this.released.countDown();
        });
        checks.await("save clients: both hear of the end of their saves", LIMIT,
                () -> this.saver().hasResponses(2) && this.other().hasResponses(2));
        checks.then("save clients: the results are in order", () -> {
            String difficulty = this.other().responses.getFirst().get("result").toString();
            this.other().checkResult(0, 1, difficulty);
            this.other().checkResult(1, 2, "true");
            this.saver().checkResult(0, 1, "true");
            this.saver().checkResult(1, 2, difficulty);
            check(this.waitingSaves.stream().allMatch(save -> save.isDone() && save.join()),
                    "a save that could wait has not ended");

            this.failNextSave();
            this.saver().send(saveRequest(3, true));
        });
        checks.await("save clients: the management client hears of the failure", LIMIT,
                () -> this.saver().hasResponses(3));
        checks.then("save clients: the failure is no success", () -> {
            this.saver().checkResult(2, 3, "false");
            this.saver().send(saveRequest(4, false));
            this.saver().send(saveRequest(5, true));
            this.saver().send(request(6, SAVE_METHOD, "\"wrong\""));
        });
        checks.await("save clients: the next requests are answered", LIMIT, () -> this.saver().hasResponses(6));
        checks.then("save clients: the next saves succeed, and a wrong one does not begin", () -> {
            this.saver().checkResult(3, 4, "true");
            this.saver().checkResult(4, 5, "true");
            JsonObject wrong = this.saver().responses.get(5);
            check(wrong.get("id").getAsInt() == 6 && wrong.has("error"), () -> "a wrong request got " + wrong);
        });
    }

    /** As clients do that leave without the answer and come back. Ends with the first save that may not wait. */
    private void fillRequests() {
        CompletableFuture<Boolean> save = this.saves.request(false);
        while (!save.isDone()) {
            this.waitingSaves.add(save);
            check(this.waitingSaves.size() < TOO_MANY_SAVES, "any number of saves can wait");
            save = this.saves.request(false);
        }
        check(!save.join(), "a save ended before the held file");
        check(!this.waitingSaves.isEmpty(), "no save could wait behind another one");
    }

    private void connectToManagement() {
        EventLoopGroup thread = new MultiThreadIoEventLoopGroup(1, Thread.ofPlatform().daemon().factory(),
                NioIoHandler.newFactory());
        this.managementThread = thread;
        String key = SecurityConfig.generateSecretKey();
        ManagementServer started = new ManagementServer(HostAndPort.fromParts("127.0.0.1", 0),
                new AuthenticationHandler(new SecurityConfig(key), ""), thread);
        started.startWithoutTls(MinecraftApi.of(this.server.notificationManager()));
        this.saver = new ManagementPeer(this.http, started.getPort(), key);
        this.other = new ManagementPeer(this.http, started.getPort(), key);
    }

    private static String saveRequest(int id, boolean flush) {
        return request(id, SAVE_METHOD, Boolean.toString(flush));
    }

    /** @param parameter as JSON, or empty if there is none */
    private static String request(int id, String method, String parameter) {
        return "{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"method\":\"" + method + "\",\"params\":[" + parameter + "]}";
    }

    private boolean isIdle() {
        try {
            this.saves.requireIdle();
            return true;
        } catch (CommandSyntaxException e) {
            return false;
        }
    }

    private static boolean allDone(List<? extends CompletableFuture<?>> futures) {
        return futures.stream().allMatch(CompletableFuture::isDone);
    }

    private String control(int index) {
        return this.controls.get(index).join();
    }

    private void checkControls(List<CompletableFuture<String>> actual) {
        for (int i = 0; i < CONTROLS.size(); i++) {
            String answer = actual.get(i).join();
            String expected = this.control(i);
            check(answer.equals(expected), () -> "RCON got '" + answer + "' instead of '" + expected + "'");
        }
    }

    private RconPeer first() {
        return Objects.requireNonNull(this.first);
    }

    private RconPeer second() {
        return Objects.requireNonNull(this.second);
    }

    private ManagementPeer saver() {
        return Objects.requireNonNull(this.saver);
    }

    private ManagementPeer other() {
        return Objects.requireNonNull(this.other);
    }

    /** The region file of {@link #HELD} can't be finished until the release, and nothing is put into it. */
    private void hold() {
        CountDownLatch release = new CountDownLatch(1);
        this.released = release;
        this.server.overworld().getChunkSource().chunkMap.write(HELD, () -> {
            try {
                check(release.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held file was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held file was interrupted", e);
            }
            return null;
        });
    }

    private void failNextSave() {
        this.server.overworld().getChunkSource().chunkMap.write(HELD, () -> {
            throw new IllegalStateException("the checks fail this chunk");
        });
    }

    private void disconnect() {
        if (this.first != null) {
            this.first.close();
        }
        if (this.second != null) {
            this.second.close();
        }
        this.http.shutdownNow();
        if (this.managementThread != null) {
            // Also closes the management server. Its thread may wait for this one, so this one can't wait for it.
            this.managementThread.shutdownGracefully(0, 1, TimeUnit.SECONDS);
        }
    }

    /** What the checks hold may not keep the server from stopping after a failure. */
    private void beginStop() {
        this.released.countDown();
        try {
            if (this.finished) {
                this.checkStopping();
            }
        } finally {
            // The threads of RCON's clients would keep the process alive.
            this.disconnect();
        }
    }

    private void checkStopping() {
        this.lastSave = this.saves.request(true);
        // Nobody would end a save that begins later, and this thread runs no command while it waits for the clients.
        CompletableFuture<String> late = new CompletableFuture<>();
        CompletableFuture<Boolean> lateRequest = new CompletableFuture<>();
        Thread client = Thread.ofPlatform().daemon().start(() -> {
            this.complete(late, COMMAND);
            lateRequest.complete(this.saves.request(true).join());
        });
        Threads.join(client, LIMIT);
        check(late.join().contains("The server is stopping"), () -> "a late client got " + late.join());
        check(!lateRequest.join(), "a late save was started");

        this.checkConnected();
    }

    /** The threads that serve them have to come back, because the server waits for those at its end. */
    private void checkConnected() {
        CompletableFuture<String> answer = this.first().run(CONTROLS.getFirst());
        this.other().send(request(3, OTHER_METHOD, ""));
        this.other().send(saveRequest(4, true));
        Threads.await(() -> answer.isDone() && this.other().hasResponses(4), "a connected client got no answer");

        check(answer.join().contains("The server is stopping"), () -> "a connected client got " + answer.join());
        for (int i = 0; i < 2; i++) {
            JsonObject response = this.other().responses.get(i + 2);
            check(response.get("id").getAsInt() == i + 3 && response.has("error")
                            && response.get("error").toString().contains("The server is stopping"),
                    () -> "a connected management client got " + response);
        }
    }

    private void checkStopped() {
        if (this.finished) {
            CompletableFuture<Boolean> save = Objects.requireNonNull(this.lastSave);
            check(save.isDone() && save.join(), "the stopped server has not ended the requested save");
        }
    }
}
