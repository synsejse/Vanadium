package com.synsenetwork.vanadium.io;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.synsenetwork.vanadium.Vanadium;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.players.NameAndId;
import net.minecraft.util.FileUtil;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelResource;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.Writer;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Reads and writes players' files in the background ({@code asyncPlayerIo}): {@code .dat}, advancements, statistics,
 * and the user cache.
 *
 * <p>Saves of one file are written in their order ({@link FileWrites}), and reading it waits for them. While a player
 * logs in ({@code PrepareSpawnTask}), their files are read ahead. That happens on Minecraft's own threads for files: it
 * may wait for a save, which must not need the same threads.
 */
public final class AsyncPlayerIo implements AutoCloseable {
    /**
     * A file read ahead. It is gone as soon as the file is saved: two logins of one account can overlap, and nobody may
     * join with what they had before the other one left. That is why one login's is not equal to another's, as a
     * record's would be.
     */
    private static final class Preloaded<T> {
        /** Null while the file is being read, and empty if there is none. */
        private final @Nullable Optional<T> content;

        private Preloaded(@Nullable Optional<T> content) {
            this.content = content;
        }
    }

    private final MinecraftServer server;

    /** Looked up once, on the server thread: the server notes its folders in a map that is only for that one. */
    private final Path statsDir;
    private final Path advancementsDir;

    private final FileWrites writes = new FileWrites();

    /** Whether a write of the user cache is queued that has not begun. */
    private final AtomicBoolean userCacheQueued = new AtomicBoolean();

    /** Players' {@code .dat} files, for {@code PrepareSpawnTask.start} and {@code Ready.spawn}. */
    private final ConcurrentHashMap<UUID, Preloaded<CompoundTag>> preloadedData = new ConcurrentHashMap<>();

    /** Their advancements and statistics, by normalized path. */
    private final ConcurrentHashMap<Path, Preloaded<String>> preloadedText = new ConcurrentHashMap<>();

    public AsyncPlayerIo(MinecraftServer server) {
        this.server = server;
        this.statsDir = server.getWorldPath(LevelResource.PLAYER_STATS_DIR);
        this.advancementsDir = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR);
    }

    public boolean isEnabled() {
        return Vanadium.config().enabled && Vanadium.config().asyncPlayerIo && !this.writes.isClosed();
    }

    /** Queues a player's {@code .dat}. As in vanilla the file that it replaces becomes {@code .dat_old}. */
    public void savePlayerData(Path playerDir, UUID uuid, CompoundTag tag) {
        Path dat = playerDir.resolve(uuid + ".dat");
        this.enqueue(dat, "player " + uuid, () -> {
            Path temp = Files.createTempFile(playerDir, uuid + "-", ".dat");
            try {
                NbtIo.writeCompressed(tag, temp);
                Util.safeReplaceFile(dat, temp, playerDir.resolve(uuid + ".dat_old"));
            } catch (Throwable failure) {
                // Not in a finally block: where vanilla cannot replace the file, it reports that and leaves this one.
                Files.deleteIfExists(temp);
                throw failure;
            }
        });
        // After the write was queued, which a read that begins now waits for.
        this.preloadedData.remove(uuid);
    }

    /** Queues a file of advancements or statistics, which replaces the old one at once. */
    public void saveJson(Path path, String kind, Gson gson, JsonElement json) {
        this.enqueue(path, kind + " " + path.getFileName(), () -> {
            Path folder = Objects.requireNonNull(path.getParent(), "a player's file has a folder");
            FileUtil.createDirectoriesSafe(folder);
            Path temp = Files.createTempFile(folder, path.getFileName().toString(), ".tmp");
            try {
                try (Writer writer = Files.newBufferedWriter(temp)) {
                    gson.toJson(json, gson.newJsonWriter(writer));
                }
                moveReplacing(temp, path);
            } finally {
                Files.deleteIfExists(temp);
            }
        });
        this.preloadedText.remove(normalize(path));
    }

    /**
     * Queues {@code save}, which writes the whole user cache to {@code path}. One that has not begun covers later ones.
     */
    public void saveUserCache(Path path, Runnable save) {
        if (!this.userCacheQueued.compareAndSet(false, true)) {
            return;
        }

        this.enqueue(path, "user cache", () -> {
            this.userCacheQueued.set(false);
            save.run();
        });
    }

    /**
     * While this is turned off: runs vanilla's {@code save}, which writes {@code path} now, after what is still queued.
     */
    public void saveNow(Path path, Runnable save) {
        this.awaitPending(path);
        save.run();
        this.preloadedText.remove(normalize(path));
    }

    /** {@link #saveNow} for a player's {@code .dat}. */
    public void savePlayerDataNow(Path playerDir, UUID uuid, Runnable save) {
        this.saveNow(playerDir.resolve(uuid + ".dat"), save);
        this.preloadedData.remove(uuid);
    }

    /** Waits for the queued saves of {@code path}, so that whoever reads it next finds the last one. */
    public void awaitPending(Path path) {
        this.writes.await(normalize(path));
    }

    /** Waits for all queued saves: {@code /save-all flush} reports that everything is on the disk. */
    public void drain() {
        this.writes.drain();
    }

    /**
     * Reads the files of a {@code player} who joins ahead. The future ends once they are there, or have to be read as
     * in vanilla because that failed. Cancelling it gives them up.
     */
    public CompletableFuture<Void> preload(NameAndId player) {
        CompletableFuture<Void> preload = new CompletableFuture<>();
        Util.ioPool().execute(() -> {
            try {
                this.readFiles(player, preload);
            } catch (Throwable failure) {
                Vanadium.LOGGER.warn("Async player preload failed for {}; falling back to synchronous load",
                        player.name(), failure);
                this.evictPreloaded(player.id());
            } finally {
                preload.complete(null);
            }
        });
        return preload;
    }

    /** The {@code .dat} read ahead for {@code uuid}: empty if there is none, null if it has to be read now. */
    public @Nullable Optional<CompoundTag> preloadedPlayerData(UUID uuid) {
        Preloaded<CompoundTag> preloaded = this.preloadedData.get(uuid);
        return preloaded == null ? null : preloaded.content;
    }

    /**
     * What was read ahead of {@code path}: empty if there is no such file, null if it has to be read now, for which its
     * saves have been waited for.
     */
    public @Nullable Optional<String> peekPreloadedText(Path path) {
        Preloaded<String> preloaded = this.preloadedText.get(normalize(path));
        if (preloaded == null || preloaded.content == null) {
            this.awaitPending(path);
            return null;
        }

        if (preloaded.content.isEmpty()) {
            // Nobody takes it.
            this.preloadedText.remove(normalize(path));
        }
        return preloaded.content;
    }

    /** The text read ahead of {@code path}, which is given out once; null if there is none. */
    public @Nullable String takePreloadedText(Path path) {
        Preloaded<String> preloaded = this.preloadedText.remove(normalize(path));
        return preloaded == null || preloaded.content == null ? null : preloaded.content.orElse(null);
    }

    /** Drops what is left of the files read ahead for {@code uuid}, who has joined by now or has given up. */
    public void evictPreloaded(UUID uuid) {
        this.preloadedData.remove(uuid);
        this.preloadedText.remove(normalize(jsonFile(this.statsDir, uuid)));
        this.preloadedText.remove(normalize(jsonFile(this.advancementsDir, uuid)));
    }

    /** Writes what is still queued. The server has stopped by then, which saves every player once more. */
    @Override
    public void close() {
        this.writes.close();
    }

    private void enqueue(Path path, String label, FileWrites.Write write) {
        this.writes.enqueue(normalize(path), label, write,
                failure -> Vanadium.LOGGER.warn("Async player save ({}) failed", label, failure));
    }

    private void readFiles(NameAndId player, CompletableFuture<Void> preload) throws Exception {
        if (preload.isCancelled()) {
            return;
        }

        long start = System.nanoTime();
        UUID uuid = player.id();
        readAhead(this.preloadedData, uuid, () -> this.server.getPlayerList().loadPlayerData(player));
        if (!preload.isCancelled() && !this.hasLegacyStats(player)) {
            this.readTextAhead(jsonFile(this.statsDir, uuid));
        }
        if (!preload.isCancelled()) {
            this.readTextAhead(jsonFile(this.advancementsDir, uuid));
        }
        if (preload.isCancelled()) {
            this.evictPreloaded(uuid);
            return;
        }

        Vanadium.LOGGER.debug("Async player load ({}) took {} ms on {}", player.name(),
                String.format(Locale.ROOT, "%.1f", (System.nanoTime() - start) / 1e6),
                Thread.currentThread().getName());
    }

    private void readTextAhead(Path path) throws Exception {
        readAhead(this.preloadedText, normalize(path), () -> {
            this.awaitPending(path);
            return Files.isRegularFile(path) ? Optional.of(Files.readString(path)) : Optional.empty();
        });
    }

    /** Reads a file ahead. What is saved or given up meanwhile is not kept. */
    private static <K, T> void readAhead(ConcurrentHashMap<K, Preloaded<T>> files, K key, Callable<Optional<T>> read)
            throws Exception {
        Preloaded<T> reading = new Preloaded<>(null);
        files.put(key, reading);
        files.replace(key, reading, new Preloaded<>(read.call()));
    }

    /**
     * Whether the statistics of {@code player} are still in a file with their name, from before players had an id.
     * Vanilla renames it when it reads them.
     */
    private boolean hasLegacyStats(NameAndId player) {
        if (Files.exists(jsonFile(this.statsDir, player.id()))) {
            return false;
        }

        String legacy = player.name() + ".json";
        return FileUtil.isValidPathSegment(legacy) && Files.isRegularFile(this.statsDir.resolve(legacy));
    }

    private static Path jsonFile(Path folder, UUID uuid) {
        return folder.resolve(uuid + ".json");
    }

    private static void moveReplacing(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException _) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static Path normalize(Path path) {
        return path.toAbsolutePath().normalize();
    }
}
