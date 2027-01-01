package com.synsenetwork.vanadium.playerfile;

import com.google.common.util.concurrent.Uninterruptibles;
import com.google.gson.JsonElement;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.FileUtil;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.PlayerDataStorage;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * The players' data, statistics and advancements of one server. A save hands over a copy and returns, and a login has
 * its files read before the server thread asks for them. What is saved and not written yet is what every later reader
 * gets. Each file is on its own ({@link PendingFiles}), so a slow one delays neither others nor its own player. The
 * server's user cache is written in the same way.
 *
 * <p>The server owns it. Any thread, but the saves of one player come from one at a time. Only {@link #flush} and
 * {@link #close} wait for the disk, and a load does for a file that no login has asked for.
 */
public final class PlayerFiles implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Files that are written at a time, and logins that read at a time. Chosen, not measured. */
    private static final int LANE_LIMIT = 16;

    private static final long FIRST_RETRY_NANOS = TimeUnit.SECONDS.toNanos(5);

    private static final int FILES_PER_PLAYER = 3;

    /** Players who have left and whose files may wait in memory before nobody new gets in. Chosen, not measured. */
    private static final int MAX_DEPARTED = 256;

    /** Between two messages about what the server waits for. */
    private static final long REPORT_SECONDS = 10;

    /** All of them absolute, like every key of {@link #data} and {@link #texts}. */
    private final Path dataFolder;
    private final Path statisticsFolder;
    private final Path advancementsFolder;

    private final Consumer<NameAndId> dataLoader;
    private final DiskLane reads;
    private final PendingFiles<CompoundTag> data;

    /** Statistics and advancements. */
    private final PendingFiles<JsonElement> texts;

    /**
     * The user cache. Its content is what copies the profiles, which the write does when it begins. Any thread changes
     * them, and copies from several threads could arrive in the wrong order.
     */
    private final PendingFiles<Supplier<List<CachedProfile>>> userCache;

    private volatile PlayerFileGate gate = PlayerFileGate.OPEN;

    /** Whether something could not even be turned into a file's content since the last flush. */
    private final AtomicBoolean unsaved = new AtomicBoolean();

    private volatile boolean closed;

    /** Server thread, because the server notes its folders in a map that is only for that one. */
    public PlayerFiles(MinecraftServer server, PlayerDataStorage storage) {
        this(server.getWorldPath(LevelResource.PLAYER_DATA_DIR), server.getWorldPath(LevelResource.PLAYER_STATS_DIR),
                server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR),
                storage::load, Util.ioPool(), FIRST_RETRY_NANOS);
    }

    /**
     * @param dataLoader Minecraft's way to load a player's data, which calls {@link #loadData}
     * @param threads    must not run a task in the thread that hands it over
     */
    PlayerFiles(Path dataFolder, Path statisticsFolder, Path advancementsFolder, Consumer<NameAndId> dataLoader,
            Executor threads, long firstRetryNanos) {
        this.dataFolder = normalize(dataFolder);
        this.statisticsFolder = normalize(statisticsFolder);
        this.advancementsFolder = normalize(advancementsFolder);
        this.dataLoader = dataLoader;
        this.reads = new DiskLane(LANE_LIMIT, threads);

        DiskLane writes = new DiskLane(LANE_LIMIT, threads);
        this.data = new PendingFiles<>((file, content) -> {
            this.gate.beforeWrite(file);
            PlayerFileFormat.writeData(file, content);
        }, writes, firstRetryNanos);
        this.texts = new PendingFiles<>((file, content) -> {
            this.gate.beforeWrite(file);
            PlayerFileFormat.writeJson(file, content);
        }, writes, firstRetryNanos);
        this.userCache = new PendingFiles<>((file, profiles) -> {
            this.gate.beforeWrite(file);
            UserCacheFormat.write(file, profiles.get());
        }, writes, firstRetryNanos);
    }

    /** For tests, which hold or fail writes with it. */
    public void setGate(PlayerFileGate gate) {
        this.gate = gate;
    }

    /**
     * Hands over what {@code PlayerDataStorage} would write to its folder.
     *
     * @param content nobody may change it any more
     */
    public void saveData(Path folder, UUID player, CompoundTag content) {
        this.data.save(dataFile(normalize(folder), player), content);
    }

    /**
     * Hands over a player's statistics or advancements.
     *
     * @param content nobody may change it any more
     */
    public void saveText(Path file, JsonElement content) {
        this.texts.save(normalize(file), content);
    }

    /**
     * Has the user cache written after a change to it. Never waits, and may come from several threads at a time. What
     * changes after {@link #close} is still written while the threads for it run.
     *
     * @param profiles copies all of them, on a thread that writes. Has every change made before this call
     */
    public void saveUserCache(Path file, Supplier<List<CachedProfile>> profiles) {
        try {
            this.userCache.save(normalize(file), profiles);
        } catch (RejectedExecutionException e) {
            // The management server can still look players up then.
            LOGGER.warn("The server has stopped, and the last changes to {} are not written", file, e);
        }
    }

    /** After a save that failed before there was anything to hand over. The next flush has failed, then. */
    public void noteUnsaved() {
        this.unsaved.set(true);
    }

    /**
     * The newest data of a player, which then belongs to the caller. Empty if there is none.
     *
     * @param source reads the file as Minecraft does. It is only asked if the content isn't in memory, in this thread
     */
    public Optional<CompoundTag> loadData(Path folder, UUID player, Supplier<Optional<CompoundTag>> source) {
        Path file = dataFile(normalize(folder), player);
        try {
            return this.data.load(file, () -> source.get().orElse(null)).get().map(CompoundTag::copy);
        } catch (IOException e) {
            throw new IllegalStateException("The player data in " + file + " can't be used", e);
        }
    }

    /** The newest statistics or advancements in a file, which then belong to the caller. */
    public LoadedText loadText(Path file) {
        Path key = normalize(file);
        return new LoadedText(this.texts.load(key, () -> PlayerFileFormat.readJson(key)));
    }

    /** What a file with statistics or advancements has. */
    public static final class LoadedText {
        private final PendingFiles.Known<JsonElement> known;

        private LoadedText(PendingFiles.Known<JsonElement> known) {
            this.known = known;
        }

        /** Also true if there is a file that can't be read. */
        public boolean exists() {
            return this.known.content() != null || this.known.failure() != null;
        }

        /** @throws IOException if there is a file that can't be read, or none */
        public JsonElement content() throws IOException {
            return this.known.get().orElseThrow(() -> new IOException("There is no such file")).deepCopy();
        }
    }

    /** The player's statistics file if its content is in memory. Otherwise null, and Minecraft has to look for it. */
    public @Nullable Path knownStatistics(UUID player) {
        Path file = textFile(this.statisticsFolder, player);
        PendingFiles.Known<JsonElement> known = this.texts.known(file);
        return known == null || known.failure() != null ? null : file;
    }

    /** Reads the files of a player who is about to join, in the background. */
    public PlayerLogin openLogin(NameAndId player) {
        UUID id = player.id();
        this.data.hold(dataFile(this.dataFolder, id));
        this.texts.hold(textFile(this.statisticsFolder, id));
        this.texts.hold(textFile(this.advancementsFolder, id));

        PlayerLogin login = new PlayerLogin(this, id);
        this.reads.execute(() -> this.readAhead(player, login));
        return login;
    }

    /** For {@link PlayerLogin#close}. */
    void release(UUID player) {
        this.data.release(dataFile(this.dataFolder, player));
        this.texts.release(textFile(this.statisticsFolder, player));
        this.texts.release(textFile(this.advancementsFolder, player));
    }

    private void readAhead(NameAndId player, PlayerLogin login) {
        try {
            if (login.isClosed()) {
                return;
            }
            Path statistics = textFile(this.statisticsFolder, player.id());
            this.texts.load(statistics, () -> this.readStatistics(player, statistics));
            this.loadText(textFile(this.advancementsFolder, player.id()));
            this.dataLoader.accept(player);
        } catch (RuntimeException e) {
            // The server thread gets the same answer and then refuses the login.
            LOGGER.warn("The files of {} could not be read for the login", player.name(), e);
        } finally {
            login.setReady();
        }
    }

    /**
     * As in {@code PlayerList.locateStatsFile}, a file from before players had an id is renamed first. If that fails,
     * Minecraft uses the old one.
     */
    private @Nullable JsonElement readStatistics(NameAndId player, Path file) throws IOException {
        String oldName = player.name() + ".json";
        if (!Files.exists(file) && FileUtil.isValidPathSegment(oldName)) {
            Path old = this.statisticsFolder.resolve(oldName);
            if (Files.isRegularFile(old)) {
                Files.move(old, file);
            }
        }
        return PlayerFileFormat.readJson(file);
    }

    /**
     * Whether one more player may join. Players who leave while the disk doesn't take their files leave them in
     * memory, which must neither lose them nor grow without end.
     *
     * @param online how many players there are, whose files don't count
     */
    public boolean hasRoom(int online) {
        int waiting = this.data.unwritten().size() + this.texts.unwritten().size();
        return waiting < FILES_PER_PLAYER * (online + MAX_DEPARTED);
    }

    /**
     * Waits until everything that was saved before is on the disk. Files that failed earlier are tried again.
     *
     * @return false if something isn't. The log says what. It stays in memory
     */
    public boolean flush() {
        boolean written = this.writeAll();
        return !this.unsaved.getAndSet(false) && written;
    }

    /**
     * Like {@link #flush}, but nobody waits.
     *
     * @return done once everything that was saved before is on the disk. Fails if something isn't
     */
    public CompletableFuture<Void> startFlush() {
        boolean wasUnsaved = this.unsaved.getAndSet(false);
        return this.startWrites().thenRun(() -> {
            if (wasUnsaved) {
                throw new IllegalStateException("A player could not be saved. An earlier message has the reason");
            }
        });
    }

    /**
     * Writes everything that was saved, however long that takes, and then leaves the files to Minecraft. Called by the
     * stopping server after its last save and before it gives up the world. Calling it again does nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.data.endRetries();
        this.texts.endRetries();
        this.userCache.endRetries();

        // What fails gets one more try, because nobody else tries it later.
        if (!this.writeAll() && !this.writeAll()) {
            for (Path file : this.unwritten()) {
                LOGGER.error("The server stops and {} could not be written. Its newest content is lost", file);
            }
        }
    }

    public boolean isClosed() {
        return this.closed;
    }

    /** Whether nothing is in memory, for tests. */
    boolean isEmpty() {
        return this.data.isEmpty() && this.texts.isEmpty() && this.userCache.isEmpty();
    }

    private CompletableFuture<Void> startWrites() {
        List<CompletableFuture<Void>> results = new ArrayList<>();
        this.data.writeAll(results);
        this.texts.writeAll(results);
        this.userCache.writeAll(results);
        return CompletableFuture.allOf(results.toArray(CompletableFuture<?>[]::new));
    }

    private boolean writeAll() {
        CompletableFuture<Void> all = this.startWrites();
        while (true) {
            try {
                Uninterruptibles.getUninterruptibly(all, REPORT_SECONDS, TimeUnit.SECONDS);
                return true;
            } catch (ExecutionException e) {
                // All have ended, and each failure is in the log already.
                return false;
            } catch (TimeoutException e) {
                List<Path> waiting = this.unwritten();
                LOGGER.warn("The server waits for {} player files to be written: {}", waiting.size(),
                        waiting.subList(0, Math.min(waiting.size(), FILES_PER_PLAYER)));
            }
        }
    }

    private List<Path> unwritten() {
        List<Path> files = this.data.unwritten();
        files.addAll(this.texts.unwritten());
        files.addAll(this.userCache.unwritten());
        return files;
    }

    private static Path dataFile(Path folder, UUID player) {
        return folder.resolve(player + PlayerFileFormat.DATA_SUFFIX);
    }

    private static Path textFile(Path folder, UUID player) {
        return folder.resolve(player + ".json");
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
