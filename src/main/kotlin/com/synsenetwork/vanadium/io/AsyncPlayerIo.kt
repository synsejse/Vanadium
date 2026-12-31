package com.synsenetwork.vanadium.io

import com.google.gson.Gson
import com.google.gson.JsonElement
import com.synsenetwork.vanadium.Vanadium
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.Optional
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtIo
import net.minecraft.server.MinecraftServer
import net.minecraft.server.players.NameAndId
import net.minecraft.util.FileUtil
import net.minecraft.util.Util
import net.minecraft.world.level.storage.LevelResource

/**
 * Asynchronous player data, advancements and stats I/O (`asyncPlayerIo`).
 *
 * Writes are chained per normalized [Path] so repeated saves for one player always hit disk in strict
 * FIFO order, reads wait on any pending write for that path, and [drainAndShutdown] flushes all queued
 * writes before server exit. During login configuration (`PrepareSpawnTask`), `.dat`, `stats/<uuid>.json`
 * and `advancements/<uuid>.json` are read ahead off-thread, on Minecraft's I/O pool: a read may wait for a
 * write, which must not need the same threads.
 */
object AsyncPlayerIo {
    private const val POOL_THREADS = 2
    private const val KEEP_ALIVE_SECONDS = 60L
    private const val DRAIN_WAIT_SECONDS = 30L

    /**
     * A file read ahead for a joining player; [content] is null while it is being read, and empty if there is no file. It
     * is gone as soon as the file is saved: two logins of one account can overlap, and nobody may join with what they had
     * before the other one left.
     */
    private class Preloaded<T : Any>(val content: Optional<T>?)

    @Volatile
    private var executor: ThreadPoolExecutor? = null

    private val threadIds = AtomicInteger()

    /** Tail write future per normalized file path, preserving FIFO write order and read-after-write visibility. */
    private val pendingWrites = ConcurrentHashMap<Path, CompletableFuture<Void>>()

    /** Players' `.dat` files, awaiting `PrepareSpawnTask.start` / `Ready.spawn`. */
    private val preloadedData = ConcurrentHashMap<UUID, Preloaded<CompoundTag>>()

    /** JSON files, keyed by normalized path. */
    private val preloadedText = ConcurrentHashMap<Path, Preloaded<String>>()

    private val userCacheQueued = AtomicBoolean()

    @JvmStatic
    fun isEnabled(): Boolean = Vanadium.config().enabled && Vanadium.config().asyncPlayerIo && executor != null

    /** Number of files with an in-flight async write (diagnostics and tests). */
    @JvmStatic
    fun pendingWriteCount(): Int = pendingWrites.size

    fun start() {
        drainAndShutdown()
        val pool = ThreadPoolExecutor(
            POOL_THREADS,
            POOL_THREADS,
            KEEP_ALIVE_SECONDS,
            TimeUnit.SECONDS,
            LinkedBlockingQueue(),
        ) { task -> Thread(task, "Vanadium-PlayerIO-${threadIds.incrementAndGet()}").apply { isDaemon = true } }
        pool.allowCoreThreadTimeOut(true)
        executor = pool
    }

    /**
     * Waits for every queued player save to finish writing to disk, then stops the I/O pool.
     * Called on `SERVER_STOPPED` (after `PlayerList.saveAll()` has submitted final player saves).
     */
    fun drainAndShutdown() {
        val pool = executor ?: run {
            preloadedData.clear()
            preloadedText.clear()
            return
        }
        executor = null
        drainPendingWrites()
        pool.shutdown()
        try {
            if (!pool.awaitTermination(DRAIN_WAIT_SECONDS, TimeUnit.SECONDS)) {
                Vanadium.LOGGER.warn("Async player I/O pool did not drain within {}s", DRAIN_WAIT_SECONDS)
                pool.shutdownNow()
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            pool.shutdownNow()
        }
        pendingWrites.clear()
        preloadedData.clear()
        preloadedText.clear()
    }

    /** Blocks until every currently queued async write finishes: on shutdown, and for `/save-all flush`. */
    @JvmStatic
    fun drainPendingWrites() {
        val snapshot = pendingWrites.values.toTypedArray()
        if (snapshot.isEmpty()) return
        try {
            CompletableFuture.allOf(*snapshot).join()
        } catch (e: Exception) {
            Vanadium.LOGGER.warn("Error while draining pending async player writes", e)
        }
    }

    /** Waits for any pending async write targeting [path] so a subsequent read never sees stale bytes. */
    @JvmStatic
    fun awaitPending(path: Path) {
        val pending = pendingWrites[normalize(path)] ?: return
        try {
            pending.join()
        } catch (e: Exception) {
            Vanadium.LOGGER.warn("Pending async player write for {} failed", path, e)
        }
    }

    /** Queues a serialized player `.dat` write using vanilla's temp-file + `safeReplaceFile` backup flow. */
    @JvmStatic
    fun savePlayerData(playerDir: Path, uuid: UUID, tag: CompoundTag) {
        val dat = playerDir.resolve("$uuid.dat")
        val datOld = playerDir.resolve("$uuid.dat_old")
        enqueueWrite(dat, "player $uuid") {
            val temp = Files.createTempFile(playerDir, "$uuid-", ".dat")
            try {
                NbtIo.writeCompressed(tag, temp)
                Util.safeReplaceFile(dat, temp, datOld)
            } catch (e: Throwable) {
                Files.deleteIfExists(temp)
                throw e
            }
        }
        // After the write was queued, which a read that begins now waits for.
        preloadedData.remove(uuid)
    }

    /** Queues a serialized JSON file write (advancements or stats) with atomic temp-file replacement. */
    @JvmStatic
    fun saveJson(path: Path, kind: String, gson: Gson, json: JsonElement) {
        enqueueWrite(path, "$kind ${path.fileName}") {
            val parent = path.parent
            if (parent != null) FileUtil.createDirectoriesSafe(parent)
            val temp = Files.createTempFile(parent, path.fileName.toString(), ".tmp")
            try {
                Files.newBufferedWriter(temp, StandardCharsets.UTF_8).use { writer ->
                    gson.toJson(json, gson.newJsonWriter(writer))
                }
                moveReplacing(temp, path)
            } catch (e: Throwable) {
                Files.deleteIfExists(temp)
                throw e
            }
        }
        preloadedText.remove(normalize(path))
    }

    /** While this is turned off: runs vanilla's [save], which writes [path] now, after what is still queued. */
    @JvmStatic
    fun saveNow(path: Path, save: Runnable) {
        awaitPending(path)
        save.run()
        preloadedText.remove(normalize(path))
    }

    /** [saveNow] for a player's `.dat`. */
    @JvmStatic
    fun savePlayerDataNow(playerDir: Path, uuid: UUID, save: Runnable) {
        saveNow(playerDir.resolve("$uuid.dat"), save)
        preloadedData.remove(uuid)
    }

    /** Queues [save], which writes the whole user cache to [path]. One that has not started yet covers later calls. */
    @JvmStatic
    fun saveUserCache(path: Path, save: Runnable) {
        if (!userCacheQueued.compareAndSet(false, true)) return
        enqueueWrite(path, "user cache") {
            userCacheQueued.set(false)
            save.run()
        }
    }

    /**
     * Preloads a joining player's `.dat`, `stats/<uuid>.json`, and `advancements/<uuid>.json` off the server
     * thread during `PrepareSpawnTask`. Returns a future that completes once all three are cached in memory;
     * setting [cancelled] prevents late writes into the cache if the client disconnects mid-read.
     */
    @JvmStatic
    fun preloadPlayer(server: MinecraftServer, nameAndId: NameAndId, cancelled: AtomicBoolean): CompletableFuture<Void> {
        val uuid = nameAndId.id()
        val statsPath = statsPathIfStandard(server, nameAndId)
        val advancementsPath = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve("$uuid.json")
        return CompletableFuture.runAsync({
            val start = System.nanoTime()
            try {
                if (cancelled.get()) return@runAsync
                preload(preloadedData, uuid) { server.playerList.loadPlayerData(nameAndId) }
                if (statsPath != null && !cancelled.get()) preloadTextFile(statsPath)
                if (!cancelled.get()) preloadTextFile(advancementsPath)
                if (cancelled.get()) {
                    evictPreloaded(server, uuid)
                    return@runAsync
                }
                val elapsedMs = "%.1f".format(Locale.ROOT, (System.nanoTime() - start) / 1e6)
                Vanadium.LOGGER.debug("Async player load ({}) took {} ms on {}", nameAndId.name(), elapsedMs, Thread.currentThread().name)
            } catch (t: Throwable) {
                Vanadium.LOGGER.warn("Async player preload failed for {}; falling back to synchronous load", nameAndId.name(), t)
                evictPreloaded(server, uuid)
            }
        }, Util.ioPool())
    }

    /** Reads a file ahead. What is saved or given up meanwhile is not kept. */
    private fun <K : Any, T : Any> preload(files: ConcurrentHashMap<K, Preloaded<T>>, key: K, read: () -> Optional<T>) {
        val reading = Preloaded<T>(null)
        files[key] = reading
        files.replace(key, reading, Preloaded(read()))
    }

    /** The preloaded `.dat` of [uuid], or null when it has to be read. */
    @JvmStatic
    fun getPreloadedPlayerData(uuid: UUID): Optional<CompoundTag>? = preloadedData[uuid]?.content

    /** Peeks a preloaded JSON text entry for [path]; removes empty (file-absent) markers on hit. */
    @JvmStatic
    fun peekPreloadedText(path: Path): Optional<String>? {
        val key = normalize(path)
        val content = preloadedText[key]?.content ?: return null
        if (content.isEmpty) preloadedText.remove(key)
        return content
    }

    /** Consumes and removes a preloaded JSON text entry for [path]. */
    @JvmStatic
    fun consumePreloadedText(path: Path): Optional<String>? = preloadedText.remove(normalize(path))?.content

    /** Clears any remaining preload cache entries for [uuid] after spawn completes or configuration aborts. */
    @JvmStatic
    fun evictPreloaded(server: MinecraftServer, uuid: UUID) {
        preloadedData.remove(uuid)
        val statsDir = server.getWorldPath(LevelResource.PLAYER_STATS_DIR)
        val advDir = server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR)
        preloadedText.remove(normalize(statsDir.resolve("$uuid.json")))
        preloadedText.remove(normalize(advDir.resolve("$uuid.json")))
    }

    private fun statsPathIfStandard(server: MinecraftServer, nameAndId: NameAndId): Path? {
        val statsDir = server.getWorldPath(LevelResource.PLAYER_STATS_DIR)
        val uuidFile = statsDir.resolve("${nameAndId.id()}.json")
        if (Files.exists(uuidFile)) return uuidFile
        // Legacy name-based stats migration renames <name>.json -> <uuid>.json; leave that rare case to vanilla.
        val legacyName = "${nameAndId.name()}.json"
        if (FileUtil.isValidPathSegment(legacyName) && Files.isRegularFile(statsDir.resolve(legacyName))) {
            return null
        }
        return uuidFile
    }

    private fun preloadTextFile(path: Path) {
        preload(preloadedText, normalize(path)) {
            awaitPending(path)
            if (Files.isRegularFile(path)) Optional.of(Files.readString(path, StandardCharsets.UTF_8)) else Optional.empty()
        }
    }

    private fun enqueueWrite(path: Path, label: String, action: () -> Unit) {
        val pool = executor
        if (pool == null) {
            try {
                action()
            } catch (t: Throwable) {
                Vanadium.LOGGER.warn("Synchronous fallback player save ({}) failed", label, t)
            }
            return
        }
        enqueueSerialized(pool, pendingWrites, normalize(path), label, action) { error ->
            Vanadium.LOGGER.warn("Async player save ({}) failed", label, error)
        }
    }

    /** Seam for unit-testing per-path FIFO serialization, read-after-write waits, and error recovery without MC. */
    internal fun enqueueSerialized(
        pool: ExecutorService,
        pending: ConcurrentHashMap<Path, CompletableFuture<Void>>,
        key: Path,
        label: String,
        action: () -> Unit,
        onError: (Throwable) -> Unit,
    ): CompletableFuture<Void> {
        val ref = AtomicReference<CompletableFuture<Void>>()
        val task = Runnable {
            val start = System.nanoTime()
            try {
                action()
                val elapsedMs = "%.1f".format(Locale.ROOT, (System.nanoTime() - start) / 1e6)
                Vanadium.LOGGER.debug("Async player save ({}) took {} ms on {}", label, elapsedMs, Thread.currentThread().name)
            } catch (t: Throwable) {
                onError(t)
            }
        }
        pending.compute(key) { _, existing ->
            val next = if (existing == null || existing.isDone) {
                CompletableFuture.runAsync(task, pool)
            } else {
                existing.thenRunAsync(task, pool)
            }
            ref.set(next)
            next
        }
        val scheduled = ref.get()
        scheduled.whenComplete { _, _ -> pending.remove(key, scheduled) }
        return scheduled
    }

    private fun moveReplacing(source: Path, target: Path) {
        try {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun normalize(path: Path): Path = path.toAbsolutePath().normalize()
}
