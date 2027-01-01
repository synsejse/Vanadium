package com.synsenetwork.vanadium.integration;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.playerfile.PlayerFileGate;
import com.synsenetwork.vanadium.playerfile.PlayerFiles;
import com.synsenetwork.vanadium.playerfile.PlayerFilesAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.UUIDUtil;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.CachedUserNameToIdResolver;
import net.minecraft.server.players.NameAndId;
import net.minecraft.server.players.UserNameToIdResolver;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A player joins while {@code usercache.json} can't be written, and the server goes on ticking. All changes meanwhile
 * take one more write, which no server thread does. A change while the server stops is in the file afterwards.
 */
final class UserCacheChecks {
    private static final String JOINING_NAME = "CachedJoiner";
    private static final UUID RENAMED = new UUID(0x5643L, 0x4348L);
    private static final String OLD_NAME = "CachedBefore";
    private static final String NEW_NAME = "CachedAfter";
    private static final String STOPPED_NAME = "CachedAtStop";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** More than the steps take that run meanwhile. */
    private static final long MAX_HOLD_SECONDS = 60;

    /** Holds the writes of the user cache until they are released. All others pass. */
    private static final class HeldWrites implements PlayerFileGate {
        private final Path file;
        private final CountDownLatch released = new CountDownLatch(1);
        private final AtomicInteger begun = new AtomicInteger();
        private final Set<Thread> writers = ConcurrentHashMap.newKeySet();

        private HeldWrites(Path file) {
            this.file = file;
        }

        @Override
        public void beforeWrite(Path written) throws IOException {
            if (!written.equals(this.file)) {
                return;
            }

            this.writers.add(Thread.currentThread());
            this.begun.incrementAndGet();
            try {
                if (!this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS)) {
                    throw new IOException("the held write was not released");
                }
            } catch (InterruptedException e) {
                throw new IOException("the held write was interrupted", e);
            }
        }
    }

    private final MinecraftServer server;
    private final UserNameToIdResolver userCache;
    private final Path file;
    private final HeldWrites gate;
    private TestClient client;
    private CompletableFuture<Void> flush;
    private boolean finished;

    UserCacheChecks(MinecraftServer server) {
        this.server = server;
        this.userCache = server.services().nameToIdCache();
        File file = Reflection.get(Reflection.field(CachedUserNameToIdResolver.class, "file"), this.userCache);
        this.file = file.toPath().toAbsolutePath().normalize();
        this.gate = new HeldWrites(this.file);

        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    /** Needs room for one player. */
    void schedule(TickedChecks checks) {
        checks.then("user cache: flush the earlier changes", () -> this.flush = this.files().startFlush());
        checks.await("user cache: the earlier writes finish", LIMIT, () -> this.flush.isDone());
        checks.then("user cache: change a name while the file is held", () -> {
            this.flush.getNow(null);
            this.files().setGate(this.gate);
            this.userCache.add(new NameAndId(RENAMED, OLD_NAME));
        });
        checks.await("user cache: the write is held", LIMIT, () -> this.gate.begun.get() == 1);
        checks.then("user cache: connect a player", () -> {
            this.userCache.add(new NameAndId(RENAMED, NEW_NAME));
            this.client = TestClient.connect(JOINING_NAME, this.server.getPort(), this.server.registryAccess());
        });
        checks.await("user cache: the player is in the game", LIMIT, () -> {
            this.client.view().checkConnected();
            return this.client.view().status() == ClientView.Status.READY;
        });

        checks.then("user cache: let the file go", () -> {
            check(this.gate.begun.get() == 1, "more than one write has begun while the file was held");
            check(this.nameOnDisk(RENAMED) == null, "the held write has changed the file");
            this.gate.released.countDown();
        });
        checks.await("user cache: both changes are on the disk", LIMIT, () -> this.gate.begun.get() == 2
                && NEW_NAME.equals(this.nameOnDisk(RENAMED))
                && JOINING_NAME.equals(this.nameOnDisk(UUIDUtil.createOfflinePlayerUUID(JOINING_NAME))));
        checks.then("user cache: disconnect the player", () -> {
            check(!this.gate.writers.contains(Thread.currentThread()), "the server thread wrote the user cache");
            this.checkNoTemporaryFiles();
            this.files().setGate(PlayerFileGate.OPEN);
            this.client.close();
        });
        checks.await("user cache: the player is gone", LIMIT, () -> this.server.getPlayerList()
                .getPlayer(UUIDUtil.createOfflinePlayerUUID(JOINING_NAME)) == null);
        checks.then("user cache: leave the rest to the stop", () -> this.finished = true);
    }

    private PlayerFiles files() {
        return Objects.requireNonNull(PlayerFilesAccess.current(), "the server has no player files");
    }

    /** The held write may not keep the server from stopping after a failure. */
    private void beginStop() {
        this.gate.released.countDown();
        if (this.finished) {
            this.userCache.add(new NameAndId(RENAMED, STOPPED_NAME));
        }
    }

    private void checkStopped() {
        if (this.finished) {
            check(STOPPED_NAME.equals(this.nameOnDisk(RENAMED)), "the stopped server has not written the user cache");
            this.checkNoTemporaryFiles();
        }
    }

    /** Looks at the file itself. Null if it doesn't have the player. */
    private @Nullable String nameOnDisk(UUID player) {
        if (!Files.exists(this.file)) {
            return null;
        }
        try {
            for (JsonElement entry : JsonParser.parseString(Files.readString(this.file)).getAsJsonArray()) {
                JsonObject profile = entry.getAsJsonObject();
                if (profile.get("uuid").getAsString().equals(player.toString())) {
                    return profile.get("name").getAsString();
                }
            }
            return null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void checkNoTemporaryFiles() {
        String name = this.file.getFileName().toString();
        try (Stream<Path> files = Files.list(this.file.getParent())) {
            files.forEach(file -> check(file.equals(this.file) || !file.getFileName().toString().startsWith(name),
                    () -> "there is a file " + file));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
