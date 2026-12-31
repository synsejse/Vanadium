package com.synsenetwork.vanadium.chunk

import com.synsenetwork.vanadium.Vanadium
import com.synsenetwork.vanadium.VanadiumServer
import com.synsenetwork.vanadium.diagnostics.ArrivalEvent
import com.synsenetwork.vanadium.tick.Attempt
import com.synsenetwork.vanadium.tick.NotThere
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.function.Consumer
import java.util.function.Supplier
import net.minecraft.core.BlockPos
import net.minecraft.server.MinecraftServer
import net.minecraft.server.level.ChunkLevel
import net.minecraft.server.level.ChunkResult
import net.minecraft.server.level.PlayerSpawnFinder
import net.minecraft.server.level.ServerChunkCache
import net.minecraft.server.level.ServerLevel
import net.minecraft.server.level.Ticket
import net.minecraft.server.level.TicketType
import net.minecraft.world.level.ChunkPos
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.phys.Vec3

/**
 * Finds the place where someone arrives (`asyncPortals`): behind a portal, or after death. Its chunks may not be loaded, or
 * not even exist. Vanilla reads the blocks there and waits for each missing chunk, and the whole server waits with it. Here the
 * search is an [Attempt] that starts over once the missing chunk has come, so only who travels waits.
 *
 * Server thread only, outside waves. Searches take turns in the server's spare time, so that many who arrive together do not
 * make one long tick.
 */
object Arrivals {
    /** Ends a search that only prepares: everything it needs is there. */
    private class Prepared : RuntimeException(null, null, false, false)

    /** The chunks within [radius] of a place, which must have reached [status]. */
    class Area(val radius: Int, val status: ChunkStatus)

    /** The search whose step is running. */
    private var current: Search<*>? = null

    /** Whether the running [Attempt] is a search. */
    @JvmStatic
    fun isSearching(): Boolean = current?.isSearching == true

    private fun isEnabled() = Vanadium.config().enabled && Vanadium.config().asyncPortals

    /**
     * Calls [find] until everything it needs is there, then [arrive] with what it returned. [fail] gets what either throws, or
     * why a chunk cannot be loaded.
     */
    @JvmStatic
    fun <T> search(server: MinecraftServer, find: Supplier<T>, arrive: Consumer<T>, fail: Consumer<RuntimeException>) {
        if (isEnabled()) {
            Search(server, find, arrive, fail).enqueue()
            return
        }
        try {
            arrive.accept(find.get())
        } catch (e: RuntimeException) {
            fail.accept(e)
        }
    }

    /**
     * Loads what [find] needs, for a [search] that will probably follow. It ends before it would change a block, and when
     * something fails, which is for the search to report.
     */
    @JvmStatic
    fun prepare(server: MinecraftServer, find: Supplier<*>) {
        if (isEnabled()) Search(server, find, null) {}.enqueue()
    }

    /** A search that changes something must not start over: from here on it waits for chunks as vanilla does. */
    @JvmStatic
    fun beforeChange() {
        val search = current
        if (search == null || !search.isSearching) return
        if (search.arrive == null) throw Prepared()
        search.commit()
    }

    /** Ends the running search unless all of [areas] around [center] are there. What is missing is loaded at the same time. */
    @JvmStatic
    fun require(level: ServerLevel, center: ChunkPos, vararg areas: Area) {
        if (!isSearching() || areas.all { isThere(level.chunkSource, center, it) }) return
        throw Attempt.end { CompletableFuture.allOf(*areas.map { load(level.chunkSource, center, it) }.toTypedArray()) }
    }

    private fun isThere(chunks: ServerChunkCache, center: ChunkPos, area: Area): Boolean {
        for (x in center.x() - area.radius..center.x() + area.radius) {
            for (z in center.z() - area.radius..center.z() + area.radius) {
                if (chunks.getChunk(x, z, area.status, false) == null) return false
            }
        }
        return true
    }

    /**
     * Loads [area] around [center] with tickets of [type]. It fails when one of the chunks cannot be loaded. The tickets outlive
     * whoever needs the chunks now, so that the next to look finds them.
     */
    internal fun load(chunks: ServerChunkCache, center: ChunkPos, area: Area, type: TicketType = TicketType.PORTAL): CompletableFuture<*> {
        if (area.status === ChunkStatus.FULL) {
            return chunks.addTicketAndLoadWithRadius(type, center, area.radius).thenAccept { checkLoaded(it, center) }
        }
        val positions = ChunkPos.rangeClosed(center, area.radius).toList()
        for (pos in positions) chunks.addTicket(Ticket(type, ChunkLevel.byStatus(area.status)), pos)
        return CompletableFuture.allOf(*positions.map { pos ->
            chunks.getChunkFutureMainThread(pos.x(), pos.z(), area.status, true).thenAccept { checkLoaded(it, pos) }
        }.toTypedArray())
    }

    /** The chunk system reports a chunk that failed to load as one that was unloaded again. */
    private fun checkLoaded(result: Any?, pos: ChunkPos) =
        check((result as ChunkResult<*>).isSuccess) { "the chunk at $pos, or one next to it, cannot be loaded: ${result.error}" }

    /** Asks for what is [missing] and calls [then] on the server thread once it has come, or with the reason why it never will. */
    @JvmStatic
    fun load(server: MinecraftServer, missing: NotThere, then: Consumer<Throwable?>) {
        missing.request().get().whenComplete { _, failure -> server.schedule(server.wrapRunnable { then.accept(failure) }) }
    }

    /** The running search's place for a player without a bed near [around]; null when vanilla has to find one now. */
    @JvmStatic
    fun spawnPlace(level: ServerLevel, around: BlockPos): BlockPos? = current?.spawnPlace(level, around)

    /** Only prepares without [arrive]. */
    private class Search<T>(
        private val server: MinecraftServer,
        private val find: Supplier<T>,
        val arrive: Consumer<T>?,
        private val fail: Consumer<RuntimeException>,
    ) {
        private val requests = ArrayList<NotThere>()
        private val event = ArrivalEvent().also { it.begin() }

        /** Chosen at random, so only once: a respawn looks for its place again when it happens. */
        private var spawn: CompletableFuture<Vec3>? = null
        private var spawnAround: BlockPos? = null

        /** Whether a missing chunk still ends the step that is running. */
        var isSearching = false
            private set

        fun enqueue() = inSpareTime(::step)

        private fun inSpareTime(work: () -> Unit) = VanadiumServer.instance()!!.spareTime().addUrgent {
            try {
                work()
            } catch (e: RuntimeException) {
                fail.accept(e)
            }
            false
        }

        private fun step() {
            event.attempts++
            val missing = attempt()
            if (missing == null) {
                event.isPreparation = arrive == null
                event.commit()
                return
            }
            // All of them again: the first chunk must not be gone before the last has come.
            for (earlier in requests) earlier.request().get()
            requests.add(missing)
            load(server, missing) { failure ->
                if (failure == null) enqueue() else inSpareTime { throw CompletionException(failure) }
            }
        }

        /** What was missing, or null when the search is over. */
        private fun attempt(): NotThere? {
            val outer = current
            current = this
            isSearching = true
            try {
                return Attempt.run(FIND_AND_ARRIVE, this)
            } catch (_: Prepared) {
                return null
            } finally {
                isSearching = false
                current = outer
            }
        }

        private fun findAndArrive() {
            val place = find.get()
            if (isSearching) commit()
            arrive?.accept(place)
        }

        fun commit() {
            Attempt.commit()
            isSearching = false
        }

        fun spawnPlace(level: ServerLevel, around: BlockPos): BlockPos? {
            if (isSearching && around != spawnAround) {
                spawnAround = around
                spawn = PlayerSpawnFinder.findSpawn(level, around)
            }
            val place = spawn ?: return null
            if (place.isDone) return BlockPos.containing(place.join())
            if (isSearching) throw Attempt.end { place }
            return null
        }

        private companion object {
            val FIND_AND_ARRIVE = Consumer<Search<*>> { it.findAndArrive() }
        }
    }
}
