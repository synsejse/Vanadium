package com.synsenetwork.vanadium.playerfile;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonParser;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.players.CachedUserNameToIdResolver;
import net.minecraft.server.players.NameAndId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The user cache on a real file, which Minecraft's own {@link CachedUserNameToIdResolver} reads back. That a server's
 * cache is saved like this is for the live suite.
 */
@Timeout(60)
final class UserCacheTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);
    private static final String FILE_NAME = "usercache.json";

    /** Longer than any test. */
    private static final long NO_RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);

    /** In whole seconds, which is all that the file has. */
    private static final long EXPIRES_AT_MILLIS = TimeUnit.DAYS.toMillis(30_000);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TempDir
    private Path folder;

    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
    private final TestGate gate = new TestGate();

    /** What Minecraft has in memory, by the player's ID. */
    private final Map<UUID, CachedProfile> profiles = new ConcurrentHashMap<>();
    private final AtomicLong lastAccess = new AtomicLong();
    private Path serverFolder;
    private Path file;
    private PlayerFiles files;

    @BeforeEach
    void open() throws IOException {
        this.serverFolder = Files.createDirectory(this.folder.resolve("server"));
        this.file = this.serverFolder.resolve(FILE_NAME);
        this.files = this.files(NO_RETRY_NANOS);
    }

    @AfterEach
    void close() {
        this.gate.release();
        this.gate.fail(null);
        this.files.close();
        this.threads.shutdownNow();
    }

    private PlayerFiles files(long firstRetryNanos) {
        PlayerFiles created = new PlayerFiles(this.folder.resolve("data"), this.folder.resolve("stats"),
                this.folder.resolve("advancements"), _ -> {
                }, this.threads, firstRetryNanos);
        created.setGate(this.gate);
        return created;
    }

    /** As in Minecraft, the profile is in memory before the save. */
    private void add(NameAndId player) {
        this.profiles.put(player.id(),
                new CachedProfile(player, EXPIRES_AT_MILLIS, this.lastAccess.incrementAndGet()));
        this.save();
    }

    private void save() {
        this.files.saveUserCache(this.file, () -> List.copyOf(this.profiles.values()));
    }

    private static NameAndId player(int index) {
        return NameAndId.createOffline("Player" + index);
    }

    private static List<String> namesIn(Path file) throws IOException {
        JsonArray entries = JsonParser.parseString(Files.readString(file)).getAsJsonArray();
        List<String> names = new ArrayList<>();
        for (JsonElement entry : entries) {
            names.add(entry.getAsJsonObject().get("name").getAsString());
        }
        return names;
    }

    private Set<String> filesOnDisk() throws IOException {
        try (Stream<Path> files = Files.list(this.serverFolder)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toSet());
        }
    }

    private static CachedUserNameToIdResolver vanilla(Path file) {
        // No test looks up a name that isn't in the file, which would ask the repository.
        return new CachedUserNameToIdResolver(null, file.toFile());
    }

    /** Minecraft reads the file and writes the very same one. */
    @Test
    void writesWhatMinecraftWrites() throws IOException {
        for (int i = 0; i < 20; i++) {
            this.add(player(i));
        }
        NameAndId accented = new NameAndId(new UUID(1, 2), "Zoë'玩家");
        this.add(accented);
        assertTrue(this.files.flush());

        String written = Files.readString(this.file);
        CachedUserNameToIdResolver vanilla = vanilla(this.file);
        Files.delete(this.file);
        vanilla.save();
        assertEquals(Files.readString(this.file), written);
        assertEquals(Optional.of(accented), vanilla.get(accented.id()));
        assertEquals(Set.of(FILE_NAME), this.filesOnDisk());
    }

    @Test
    void keepsTheMostRecentProfilesInTheirOrder() throws IOException {
        int count = UserCacheFormat.MAX_PROFILES + 5;
        List<CachedProfile> shuffled = new ArrayList<>();
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            shuffled.add(new CachedProfile(player(i), EXPIRES_AT_MILLIS, i));
            expected.add(player(count - 1 - i).name());
        }
        Collections.shuffle(shuffled, new Random(1));

        UserCacheFormat.write(this.file, shuffled);
        assertEquals(expected.subList(0, UserCacheFormat.MAX_PROFILES), namesIn(this.file));
    }

    @Test
    void writesToAFolderWithAnyName() throws IOException {
        String name = "sërver-世界";
        String encoding = System.getProperty("sun.jnu.encoding");
        assumeTrue(Charset.forName(encoding).newEncoder().canEncode(name), "file names are in " + encoding);
        this.file = Files.createDirectory(this.serverFolder.resolve(name)).resolve(FILE_NAME);
        this.add(player(1));
        assertTrue(this.files.flush());
        assertEquals(Optional.of(player(1)), vanilla(this.file).get(player(1).id()));
    }

    /** Servers can share a cache through a link, which has to stay. Its file may not exist yet. */
    @Test
    void writesThroughALink() throws IOException {
        Path shared = this.folder.resolve("shared.json");
        Path link = this.folder.resolve("link.json");
        try {
            Files.createSymbolicLink(link, shared.getFileName());
            Files.createSymbolicLink(this.file, link);
        } catch (UnsupportedOperationException | IOException e) {
            assumeTrue(false, "this system has no links: " + e);
        }

        for (int i = 1; i <= 2; i++) {
            this.add(player(i));
            assertTrue(this.files.flush());
            assertTrue(Files.isSymbolicLink(this.file), "the link was replaced");
            assertTrue(Files.isSymbolicLink(link), "the intermediate link was replaced");
            assertEquals(i, namesIn(shared).size());
        }
    }

    /** Joins need neither the file nor the thread that writes it, and only one more write waits. */
    @Test
    void joinsGoOnWhileAWriteIsHeld() throws IOException {
        this.gate.holdFiles(FILE_NAME);
        this.add(player(0));
        Threads.await(this.gate::isHolding, "the write did not begin");
        for (int i = 1; i <= 50; i++) {
            this.add(player(i));
            try (PlayerLogin login = this.files.openLogin(player(i))) {
                Threads.await(login::isReady, "a login waited for the user cache");
            }
        }
        // The cache doesn't count as a player who has left.
        assertTrue(this.files.hasRoom(0));
        assertEquals(1, this.gate.count(this.file));
        assertFalse(Files.exists(this.file));
        CompletableFuture<Void> flush = this.files.startFlush();
        assertFalse(flush.isDone(), "the flush ended before the held write");

        this.gate.release();
        Threads.await(flush::isDone, "the flush did not end");
        flush.join();
        assertEquals(2, this.gate.count(this.file));
        List<String> names = namesIn(this.file);
        assertEquals(51, names.size());
        assertEquals(player(50).name(), names.getFirst());
        assertTrue(this.files.isEmpty(), "the written cache stayed in memory");
    }

    /** A player keeps their ID. The write that was held has the newer name, or the next one does. */
    @Test
    void aNewNameReplacesTheOldOne() throws IOException {
        UUID id = new UUID(1, 2);
        this.gate.holdFiles(FILE_NAME);
        this.add(new NameAndId(id, "Before"));
        Threads.await(this.gate::isHolding, "the write did not begin");
        this.add(new NameAndId(id, "After"));
        this.gate.release();
        assertTrue(this.files.flush());
        assertEquals(List.of("After"), namesIn(this.file));
    }

    /** No thread's older copy may end up in the file after another one's newer copy. */
    @Test
    void changesFromManyThreadsAreAllWritten() throws IOException {
        int threadCount = 4;
        int perThread = 100;
        Threads.runTogether(threadCount, LIMIT, index -> {
            for (int i = 0; i < perThread; i++) {
                this.add(player(index * perThread + i));
            }
        });
        assertTrue(this.files.flush());
        Set<String> expected = this.profiles.values().stream().map(profile -> profile.player().name())
                .collect(Collectors.toSet());
        assertEquals(threadCount * perThread, expected.size());
        assertEquals(expected, Set.copyOf(namesIn(this.file)));
        assertEquals(Set.of(FILE_NAME), this.filesOnDisk());
    }

    @Test
    void aFailedWriteLeavesTheOldFileAndIsMadeUpFor() throws IOException {
        this.add(player(1));
        assertTrue(this.files.flush());

        this.gate.failFiles(FILE_NAME);
        this.add(player(2));
        assertFalse(this.files.flush(), "a failed write was not reported");
        assertEquals(List.of(player(1).name()), namesIn(this.file));
        try (PlayerLogin login = this.files.openLogin(player(3))) {
            Threads.await(login::isReady, "a login waited for the user cache");
        }

        this.gate.fail(null);
        assertTrue(this.files.flush());
        assertEquals(List.of(player(2).name(), player(1).name()), namesIn(this.file));
    }

    /** Nobody saves or flushes again. A folder is in the file's place, so the last step of the write fails. */
    @Test
    void aFailedReplacementIsTriedAgainAfterAWhile() throws IOException {
        this.files.close();
        this.files = this.files(TimeUnit.MILLISECONDS.toNanos(1));
        Path obstacle = Files.createDirectories(this.file.resolve("obstacle"));
        this.add(player(1));
        Threads.await(() -> this.gate.count(this.file) >= 3, "the write was not tried again");

        // No write may put its file there between the two deletions, or see only one of them.
        this.gate.holdFiles(FILE_NAME);
        Threads.await(this.gate::isHolding, "the write was not tried again");
        assertEquals(Set.of(FILE_NAME), this.filesOnDisk(), "a failed write left its temporary file");
        Files.delete(obstacle);
        Files.delete(this.file);
        this.gate.release();
        Threads.await(this.files::isEmpty, "the user cache was not written");
        assertEquals(List.of(player(1).name()), namesIn(this.file));
        assertEquals(Set.of(FILE_NAME), this.filesOnDisk());
    }

    @Test
    void closingWaitsForTheNewestChange() throws IOException {
        this.gate.holdFiles(FILE_NAME);
        this.add(player(1));
        Threads.await(this.gate::isHolding, "the write did not begin");
        this.add(player(2));

        Thread closing = Thread.ofPlatform().daemon().start(this.files::close);
        Threads.await(this.files::isClosed, "the files did not begin to close");
        assertTrue(closing.isAlive(), "nobody waited for the held write");
        this.gate.release();
        Threads.join(closing, LIMIT);
        assertEquals(List.of(player(2).name(), player(1).name()), namesIn(this.file));
        assertEquals(Set.of(FILE_NAME), this.filesOnDisk());
    }

    @Test
    void closingTriesAFailedWriteAgain() throws IOException {
        this.gate.failFiles(FILE_NAME);
        this.add(player(1));
        assertFalse(this.files.flush());
        this.gate.fail(null);
        this.files.close();
        assertEquals(List.of(player(1).name()), namesIn(this.file));
    }

    /** The management server still answers then. Once there are no threads, a lookup must not fail for that. */
    @Test
    void aLateChangeIsWrittenOrGivenUp() throws IOException {
        this.files.close();
        this.add(player(1));
        Threads.await(this.files::isEmpty, "the late change was not written");
        assertEquals(List.of(player(1).name()), namesIn(this.file));

        PlayerFiles withoutThreads = new PlayerFiles(this.folder, this.folder, this.folder, _ -> {
        }, _ -> {
            throw new RejectedExecutionException("the test has no threads");
        }, NO_RETRY_NANOS);
        withoutThreads.saveUserCache(this.file, () -> List.copyOf(this.profiles.values()));
        withoutThreads.saveUserCache(this.file, () -> List.copyOf(this.profiles.values()));
    }
}
