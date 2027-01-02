package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.commands.DirectCommand;
import com.synsenetwork.vanadium.mixin.world.level.biome.ClimateAccessors;
import com.synsenetwork.vanadium.mixin.world.level.biome.MultiNoiseBiomeSourceInvoker;
import com.synsenetwork.vanadium.structure.StructureStartsAccess;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiType;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeSource;
import net.minecraft.world.level.biome.MultiNoiseBiomeSource;
import net.minecraft.world.level.biome.TheEndBiomeSource;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.levelgen.structure.Structure;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * The {@code /locate} commands of one server that are under way. Workers look for a biome and for the places of a
 * structure. Points of interest are read from disk in the background and looked at here, in a short visit before each
 * tick, and so are the chunks at which a structure could be. No search waits for another one, and the sender hears of
 * the result once, at the end.
 *
 * <p>Takes only what a player or the console enters as {@code /locate} itself ({@link DirectCommand}).
 *
 * <p>Server thread.
 */
public final class LocateRequests implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    private static final String COMMAND = "locate";

    /** Chosen, not measured. */
    static final int MAX_REQUESTS = 16;

    /** After this much time no other search has its visit before the next tick. Chosen, not measured. */
    private static final long VISITS_NANOS = TimeUnit.MILLISECONDS.toNanos(1);

    private record Request(LocateSearch search, LocateHost host) {
    }

    private final List<Request> requests = new ArrayList<>();

    /** The index of the one whose turn it is, or the size of {@link #requests}. */
    private int next;
    private LocateGate gate = LocateGate.OPEN;
    private boolean closed;

    /**
     * Takes a search for a biome that vanilla has checked and is about to begin.
     *
     * @return false if vanilla has to do it now: its result is wanted at once, it takes no time, or only the biome
     * source of another mod knows how
     */
    public boolean takeBiome(CommandSourceStack source, ResourceOrTagArgument.Result<Biome> target) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (this.closed || vanadium == null || !DirectCommand.of(source.getServer()).take(source, COMMAND)) {
            return false;
        }

        ServerLevel level = source.getLevel();
        BiomeSource biomes = level.getChunkSource().getGenerator().getBiomeSource();
        if (biomes.getClass() != MultiNoiseBiomeSource.class && biomes.getClass() != TheEndBiomeSource.class) {
            return false;
        }
        // Here, because a reload changes the tags that the target asks.
        Set<Holder<Biome>> wanted = biomes.possibleBiomes().stream().filter(target)
                .collect(Collectors.toUnmodifiableSet());
        if (wanted.isEmpty()) {
            return false;
        }

        BlockPos origin = BlockPos.containing(source.getPosition());
        this.submit(new LiveLocateHost(LiveLocateHost.Kind.BIOME, source, target, origin), () -> {
            BiomeScan scan = new BiomeScan(biomes.createCachingResolver(level.getChunkSource().randomState()), wanted,
                    origin, level.getMinY(), level.getMaxY(), BiomeScan.RADIUS);
            return BiomeSearch.start(vanadium.turns(), scan, hintsOf(biomes), this.gate);
        });
        return true;
    }

    /** Null for a source without a lookup by climate, such as the End's. */
    private static @Nullable BiomeHintAccess hintsOf(BiomeSource biomes) {
        if (!(biomes instanceof MultiNoiseBiomeSource)) {
            return null;
        }
        Object list = ((MultiNoiseBiomeSourceInvoker) biomes).vanadium$parameters();
        Object tree = ((ClimateAccessors.ListAccessor) list).vanadium$tree();
        return (BiomeHintAccess) tree;
    }

    /**
     * {@link #takeBiome} for a structure. Only a chunk generator of a mod, which may have a search of its own, and a
     * level that can't have the structure are left to vanilla.
     *
     * @param wanted what the level's registry has for the target
     */
    public boolean takeStructure(CommandSourceStack source, ResourceOrTagKeyArgument.Result<Structure> target,
                                 HolderSet<Structure> wanted) {
        VanadiumServer vanadium = VanadiumServer.instance();
        if (this.closed || vanadium == null || !DirectCommand.of(source.getServer()).take(source, COMMAND)) {
            return false;
        }

        ServerLevel level = source.getLevel();
        ServerChunkCache chunks = level.getChunkSource();
        // Its answer is no for a generator that Vanadium doesn't know, and for a level without structures.
        boolean isKnown = ((StructureStartsAccess) chunks.chunkMap).vanadium$structureStarts()
                .areReferencesForWorker();
        if (!isKnown || SharedConstants.DEBUG_DISABLE_FEATURES
                || !source.getServer().getWorldGenSettings().options().generateStructures()) {
            return false;
        }
        // Here, because a reload changes the tags that the target names.
        ChunkGeneratorStructureState structures = chunks.getGeneratorState();
        List<StructureWalk.Group> groups = StructureWalk.group(wanted, structures::getPlacementsForStructure);
        if (groups.isEmpty()) {
            return false;
        }

        BlockPos origin = BlockPos.containing(source.getPosition());
        this.submit(new LiveLocateHost(LiveLocateHost.Kind.STRUCTURE, source, target, origin),
                () -> new StructureScan(new LiveStructureChunks(level, vanadium.generation(),
                        hintsOf(chunks.getGenerator().getBiomeSource())), origin, groups,
                        structures.getLevelSeed()));
        return true;
    }

    /** {@link #takeBiome} for a point of interest. */
    public boolean takePoi(CommandSourceStack source, ResourceOrTagArgument.Result<PoiType> target) {
        if (this.closed || !DirectCommand.of(source.getServer()).take(source, COMMAND)) {
            return false;
        }

        BlockPos origin = BlockPos.containing(source.getPosition());
        this.submit(new LiveLocateHost(LiveLocateHost.Kind.POI, source, target, origin),
                () -> new PoiScan(new LivePoiRecords(source.getLevel().getPoiManager(), target), origin));
        return true;
    }

    /** @param start begins the search, or returns null if the pool is full. Not called if too many are under way */
    void submit(LocateHost host, Supplier<? extends @Nullable LocateSearch> start) {
        LocateSearch search = this.requests.size() < MAX_REQUESTS ? start.get() : null;
        if (search == null) {
            host.reportCancelled("too many searches are already in progress");
            return;
        }
        this.requests.add(new Request(search, host));
    }

    /** How many are under way. Only for tests. */
    public int size() {
        return this.requests.size();
    }

    /** Only for tests: every search for a biome that begins from now on passes this gate. */
    public void setGate(LocateGate gate) {
        this.gate = gate;
    }

    /** Before each tick, also of a server that is behind, frozen or paused because it is empty. */
    public void visitAll() {
        long start = System.nanoTime();
        int count = this.requests.size();
        for (int visited = 0; visited < count; visited++) {
            if (visited > 0 && System.nanoTime() - start >= VISITS_NANOS) {
                return;
            }
            if (this.next >= this.requests.size()) {
                this.next = 0;
            }
            if (visit(this.requests.get(this.next))) {
                this.requests.remove(this.next);
            } else {
                this.next++;
            }
        }
    }

    /**
     * Returns whether the request has ended. As in vanilla, a search that fails ends its command and not the server.
     */
    private static boolean visit(Request request) {
        LocateSearch search = request.search;
        LocateHost host = request.host;
        if (host.hasLeft()) {
            search.close();
            return true;
        }
        String staleReason = host.staleReason();
        if (staleReason != null) {
            search.close();
            host.reportCancelled(staleReason);
            return true;
        }

        Pair<BlockPos, ? extends Holder<?>> found;
        try {
            if (!search.advance()) {
                return false;
            }
            found = search.found();
        } catch (Exception e) {
            LOGGER.error("A /locate failed", e);
            search.close();
            host.reportFailed();
            return true;
        }

        search.close();
        if (found == null) {
            host.reportMissing();
        } else {
            host.reportFound(found);
        }
        return true;
    }

    /**
     * When the server begins to stop. Ends all searches, because nothing depends on their results. Calling it again
     * does nothing.
     */
    @Override
    public void close() {
        this.closed = true;
        for (Request request : this.requests) {
            request.search.close();
            if (!request.host.hasLeft()) {
                request.host.reportCancelled("the server is stopping");
            }
        }
        this.requests.clear();
    }
}
