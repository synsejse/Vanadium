package com.synsenetwork.vanadium.playerfile;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.players.NameAndId;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.LevelStorageSource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * On real files, which Minecraft's own {@link PlayerDataStorage} reads back. That the server uses them is for the live
 * suite.
 */
@Timeout(60)
final class PlayerFilesTest {
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Longer than any test. */
    private static final long NO_RETRY_NANOS = TimeUnit.MINUTES.toNanos(5);

    private static final NameAndId STALLED = NameAndId.createOffline("Stalled");
    private static final NameAndId OTHER = NameAndId.createOffline("Other");

    /** A read that has begun and waits to be let go. */
    private record HeldRead(CountDownLatch entered, CountDownLatch released) {
    }

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TempDir
    private Path folder;

    private final ExecutorService threads = Executors.newCachedThreadPool(Thread.ofPlatform().daemon().factory());
    private final TestGate gate = new TestGate();
    private final Map<UUID, HeldRead> heldReads = new ConcurrentHashMap<>();
    private LevelStorageSource.LevelStorageAccess world;
    private PlayerDataStorage storage;
    private Path dataFolder;
    private Path statisticsFolder;
    private Path advancementsFolder;
    private PlayerFiles files;

    @BeforeEach
    void open() throws IOException {
        this.world = LevelStorageSource.createDefault(this.folder).createAccess("world");
        this.storage = this.world.createPlayerStorage();
        this.dataFolder = this.world.getLevelPath(LevelResource.PLAYER_DATA_DIR);
        this.statisticsFolder = this.world.getLevelPath(LevelResource.PLAYER_STATS_DIR);
        this.advancementsFolder = this.world.getLevelPath(LevelResource.PLAYER_ADVANCEMENTS_DIR);
        this.files = this.files(NO_RETRY_NANOS);
    }

    @AfterEach
    void close() throws IOException {
        this.gate.release();
        this.gate.fail(null);
        this.heldReads.values().forEach(held -> held.released.countDown());
        this.files.close();
        this.world.close();
        this.threads.shutdownNow();
    }

    private PlayerFiles files(long firstRetryNanos) {
        PlayerFiles created = new PlayerFiles(this.dataFolder, this.statisticsFolder, this.advancementsFolder,
                this::load, this.threads, firstRetryNanos);
        created.setGate(this.gate);
        return created;
    }

    /** What Minecraft's storage does with the mixin. */
    private Optional<CompoundTag> load(NameAndId player) {
        return this.files.loadData(this.dataFolder, player.id(), () -> {
            HeldRead held = this.heldReads.get(player.id());
            if (held != null) {
                held.entered.countDown();
                Threads.await(held.released, "the held read was not released");
            }
            return this.storage.load(player);
        });
    }

    private static CompoundTag data(int value) {
        CompoundTag data = NbtUtils.addCurrentDataVersion(new CompoundTag());
        data.putInt("value", value);
        return data;
    }

    private static JsonElement text(int value) {
        JsonObject text = new JsonObject();
        text.addProperty("value", value);
        return text;
    }

    private Path dataFile(NameAndId player) {
        return this.dataFolder.resolve(player.id() + ".dat");
    }

    private Path statisticsFile(NameAndId player) {
        return this.statisticsFolder.resolve(player.id() + ".json");
    }

    private Path advancementsFile(NameAndId player) {
        return this.advancementsFolder.resolve(player.id() + ".json");
    }

    /** All three files, as in {@code PlayerList.save}. */
    private void save(NameAndId player, int value) {
        this.files.saveData(this.dataFolder, player.id(), data(value));
        this.files.saveText(this.statisticsFile(player), text(value));
        this.files.saveText(this.advancementsFile(player), text(value));
    }

    private PlayerLogin login(NameAndId player) {
        PlayerLogin login = this.files.openLogin(player);
        Threads.await(login::isReady, () -> player.name() + "'s files were not read");
        return login;
    }

    private void assertLoads(NameAndId player, int value) throws IOException {
        assertEquals(Optional.of(data(value)), this.load(player));
        assertEquals(text(value), this.files.loadText(this.statisticsFile(player)).content());
        assertEquals(text(value), this.files.loadText(this.advancementsFile(player)).content());
    }

    /** With nothing of Vanadium's. */
    private void assertOnDisk(NameAndId player, int value) throws IOException {
        assertEquals(Optional.of(data(value)), this.storage.load(player));
        assertEquals(text(value), PlayerFileFormat.readJson(this.statisticsFile(player)));
        assertEquals(text(value), PlayerFileFormat.readJson(this.advancementsFile(player)));
    }

    private static Set<String> names(Path folder) throws IOException {
        try (Stream<Path> files = Files.list(folder)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toSet());
        }
    }

    /** Both left at the same time, and one of them has a disk that doesn't answer. */
    @Test
    void playersRejoinWhileOnesWritesAreHeld() throws IOException {
        this.gate.hold(STALLED.id());
        this.save(STALLED, 1);
        Threads.await(this.gate::isHolding, "the write did not begin");
        this.save(STALLED, 2);
        this.save(OTHER, 3);

        PlayerLogin stalled = this.files.openLogin(STALLED);
        PlayerLogin other = this.files.openLogin(OTHER);
        Threads.await(() -> stalled.isReady() && other.isReady(), "a login waited for a write");
        this.assertLoads(STALLED, 2);
        this.assertLoads(OTHER, 3);
        other.close();
        Threads.await(() -> this.gate.count(this.dataFile(OTHER)) == 1
                && Files.isRegularFile(this.advancementsFile(OTHER))
                && Files.isRegularFile(this.statisticsFile(OTHER)), "the other player's files were not written");
        assertTrue(this.gate.isHolding());

        stalled.close();
        this.gate.release();
        assertTrue(this.files.flush());
        this.assertOnDisk(STALLED, 2);
        this.assertOnDisk(OTHER, 3);
        assertTrue(this.files.isEmpty(), "written files stayed in memory");
    }

    /** What nobody can read any more isn't written. The names are Minecraft's, and nothing else is left. */
    @Test
    void onlyTheNewestWaitsBehindAWrite() throws IOException {
        this.gate.hold(STALLED.id());
        this.save(STALLED, 0);
        Threads.await(() -> this.gate.count(this.dataFile(STALLED)) == 1
                && this.gate.count(this.statisticsFile(STALLED)) == 1, "the writes did not begin");
        for (int i = 1; i <= 50; i++) {
            this.save(STALLED, i);
        }
        this.gate.release();
        assertTrue(this.files.flush());

        assertEquals(2, this.gate.count(this.dataFile(STALLED)));
        assertEquals(2, this.gate.count(this.statisticsFile(STALLED)));
        this.assertOnDisk(STALLED, 50);
        String id = STALLED.id().toString();
        assertEquals(Set.of(id + ".dat", id + ".dat_old"), names(this.dataFolder));
        assertEquals(Set.of(id + ".json"), names(this.statisticsFolder));
        assertEquals(Set.of(id + ".json"), names(this.advancementsFolder));
        assertEquals(data(0), NbtIo.readCompressed(this.dataFolder.resolve(id + ".dat_old"),
                NbtAccounter.unlimitedHeap()));
    }

    @Test
    void failedWritesStayAndOnlyFailTheirOwn() throws IOException {
        this.save(STALLED, 1);
        assertTrue(this.files.flush());

        this.gate.fail(STALLED.id());
        this.save(STALLED, 2);
        this.save(OTHER, 3);
        assertFalse(this.files.flush(), "a failed write was not reported");
        this.assertOnDisk(STALLED, 1);
        this.assertOnDisk(OTHER, 3);
        try (PlayerLogin _ = this.login(STALLED)) {
            this.assertLoads(STALLED, 2);
        }
        this.assertLoads(STALLED, 2);
        assertFalse(this.files.flush(), "the failure was forgotten");

        this.gate.fail(null);
        assertTrue(this.files.flush());
        this.assertOnDisk(STALLED, 2);
        assertTrue(this.files.isEmpty());
    }

    /** Nobody saves or flushes. */
    @Test
    void failedWritesAreTriedAgainAfterAWhile() throws IOException {
        this.files.close();
        this.files = this.files(TimeUnit.MILLISECONDS.toNanos(1));
        this.gate.fail(STALLED.id());
        this.save(STALLED, 1);
        Threads.await(() -> this.gate.count(this.dataFile(STALLED)) >= 3, "the write was not tried again");

        this.gate.fail(null);
        Threads.await(this.files::isEmpty, "the files were not written");
        this.assertOnDisk(STALLED, 1);
    }

    /** Another session of the same account came and went since the files were read. */
    @Test
    void aLoginGetsWhatIsSavedAfterItsRead() throws IOException {
        this.save(STALLED, 1);
        assertTrue(this.files.flush());
        try (PlayerLogin _ = this.login(STALLED)) {
            this.assertLoads(STALLED, 1);
            this.save(STALLED, 2);
            assertTrue(this.files.flush());
            this.assertLoads(STALLED, 2);
            assertNotSame(this.load(STALLED).orElseThrow(), this.load(STALLED).orElseThrow(),
                    "the player may change what they get");
        }
        assertTrue(this.files.isEmpty(), "the login's files stayed in memory");
    }

    /** The file isn't replaced under who reads it, and the reader gets the newer content. */
    @Test
    void aSaveWaitsForTheReadOfItsFile() throws IOException {
        this.save(STALLED, 1);
        assertTrue(this.files.flush());
        HeldRead held = new HeldRead(new CountDownLatch(1), new CountDownLatch(1));
        this.heldReads.put(STALLED.id(), held);

        try (PlayerLogin login = this.files.openLogin(STALLED)) {
            Threads.await(held.entered, "the read did not begin");
            this.files.saveData(this.dataFolder, STALLED.id(), data(2));
            try (PlayerLogin _ = this.login(OTHER)) {
                assertEquals(Optional.empty(), this.load(OTHER));
            }
            assertFalse(login.isReady());
            assertEquals(1, this.gate.count(this.dataFile(STALLED)));

            held.released.countDown();
            Threads.await(login::isReady, "the read did not end");
            assertEquals(Optional.of(data(2)), this.load(STALLED));
        }
        assertTrue(this.files.flush());
        assertEquals(Optional.of(data(2)), this.storage.load(STALLED));
    }

    /** Each thread is one player who leaves and comes back all the time. */
    @Test
    void playersAlwaysComeBackWithTheirLastSave() {
        Threads.runTogether(4, LIMIT, index -> {
            NameAndId player = NameAndId.createOffline("Player" + index);
            for (int i = 0; i < 100; i++) {
                this.save(player, i);
                try (PlayerLogin _ = this.login(player)) {
                    this.assertLoads(player, i);
                }
            }
        });
        assertTrue(this.files.flush());
        assertTrue(this.files.isEmpty());
    }

    @Test
    void replacesOnlyThePlayersJsonAndLeavesNoTemporaryFile() throws IOException {
        Path file = this.statisticsFolder.resolve(STALLED.id() + ".json");
        Path other = file.resolveSibling(file.getFileName() + ".tmp");
        Files.createDirectories(this.statisticsFolder);
        Files.writeString(other, "unrelated");

        PlayerFileFormat.writeJson(file, text(1));
        PlayerFileFormat.writeJson(file, text(2));
        assertEquals(text(2), PlayerFileFormat.readJson(file));
        assertEquals("unrelated", Files.readString(other));
        try (Stream<Path> files = Files.list(this.statisticsFolder)) {
            assertEquals(Set.of(other, file), files.collect(Collectors.toSet()));
        }
    }

    @Test
    void statisticsFromBeforePlayersHadAnIdAreRenamed() throws IOException {
        // Minecraft only looks for names that are file names everywhere, without capitals.
        NameAndId player = NameAndId.createOffline("veteran");
        Path old = this.statisticsFolder.resolve("veteran.json");
        PlayerFileFormat.writeJson(old, text(1));
        assertNull(this.files.knownStatistics(player.id()));

        try (PlayerLogin _ = this.login(player)) {
            Path known = this.files.knownStatistics(player.id());
            assertEquals(this.statisticsFile(player).toAbsolutePath().normalize(), known);
            assertEquals(text(1), this.files.loadText(known).content());
        }
        assertFalse(Files.exists(old));
    }

    /** A damaged file must not look like a player without one. */
    @Test
    void aDamagedFileIsReported() throws IOException {
        Files.createDirectories(this.advancementsFolder);
        Files.writeString(this.advancementsFile(STALLED), "{");
        try (PlayerLogin _ = this.login(STALLED)) {
            PlayerFiles.LoadedText damaged = this.files.loadText(this.advancementsFile(STALLED));
            assertTrue(damaged.exists());
            assertThrows(IOException.class, damaged::content);
            assertFalse(this.files.loadText(this.statisticsFile(STALLED)).exists());
        }
    }

    /** What couldn't even be encoded fails one flush. */
    @Test
    void anUnsavedPlayerFailsTheNextFlush() {
        this.files.noteUnsaved();
        assertFalse(this.files.flush());
        assertTrue(this.files.flush());
    }

    /** A flush that nobody waits for ends with the last write, and not before. */
    @Test
    void aStartedFlushEndsWithTheHeldWrite() throws IOException {
        this.gate.hold(STALLED.id());
        this.save(STALLED, 1);
        this.save(OTHER, 2);
        CompletableFuture<Void> flush = this.files.startFlush();
        Threads.await(() -> this.gate.isHolding() && Files.isRegularFile(this.dataFile(OTHER)),
                "the other player's file was not written");
        assertFalse(flush.isDone(), "the flush ended before the held write");

        this.gate.release();
        Threads.await(flush::isDone, "the flush did not end");
        flush.join();
        this.assertOnDisk(STALLED, 1);
        this.assertOnDisk(OTHER, 2);
    }

    @Test
    void aStartedFlushFailsWithAWriteOrAnUnsavedPlayer() throws IOException {
        this.gate.fail(STALLED.id());
        this.save(STALLED, 1);
        this.save(OTHER, 2);
        assertThrows(CompletionException.class, this.files.startFlush()::join);
        this.assertOnDisk(OTHER, 2);

        this.gate.fail(null);
        this.files.noteUnsaved();
        assertThrows(CompletionException.class, this.files.startFlush()::join);
        this.assertOnDisk(STALLED, 1);
        this.files.startFlush().join();
    }

    @Test
    void closingWritesWhatIsHeldAndFailed() throws IOException {
        this.gate.fail(OTHER.id());
        this.save(OTHER, 1);
        assertFalse(this.files.flush());
        this.gate.fail(null);
        this.gate.hold(STALLED.id());
        this.save(STALLED, 2);
        Threads.await(this.gate::isHolding, "the write did not begin");

        Thread closing = Thread.ofPlatform().daemon().start(this.files::close);
        Threads.await(() -> this.files.isClosed() && Files.isRegularFile(this.dataFile(OTHER)),
                "the other player's file was not written");
        assertTrue(closing.isAlive(), "nobody waited for the held write");
        this.gate.release();
        Threads.join(closing, LIMIT);
        this.assertOnDisk(STALLED, 2);
        this.assertOnDisk(OTHER, 1);
    }

    /** Players who leave can't fill the memory: nobody new comes in, and nothing is dropped. */
    @Test
    void nobodyNewJoinsWhileTooManyFilesWait() {
        this.gate.holdAll();
        int count = 0;
        while (this.files.hasRoom(0)) {
            this.files.saveText(this.statisticsFolder.resolve(new UUID(0, count) + ".json"), text(count));
            count++;
            assertTrue(count <= 1000, "the files have no limit");
        }
        assertTrue(this.files.hasRoom(1), "the files of who is online count");

        this.gate.release();
        assertTrue(this.files.flush());
        assertTrue(this.files.hasRoom(0));
    }
}
