package com.synsenetwork.vanadium.locate;

import com.mojang.datafixers.DataFixer;
import com.synsenetwork.vanadium.generation.GenerationTurns;
import com.synsenetwork.vanadium.locate.StructureWalk.Candidate;
import com.synsenetwork.vanadium.mixin.server.level.WorldgenDispatcherAccessor;
import com.synsenetwork.vanadium.structure.RingPositionsAccess;
import com.synsenetwork.vanadium.structure.StructureStarts;
import com.synsenetwork.vanadium.structure.StructureStartsAccess;
import com.synsenetwork.vanadium.travel.ChunkLoad;
import com.synsenetwork.vanadium.travel.LiveChunkLoad;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.visitors.CollectFields;
import net.minecraft.nbt.visitors.FieldSelector;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTaskDispatcher;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Climate;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ChunkGeneratorStructureState;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.ChunkScanAccess;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.placement.ConcentricRingsStructurePlacement;
import net.minecraft.world.level.levelgen.structure.placement.RandomSpreadStructurePlacement;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

/**
 * Does vanilla's {@code StructureCheck} for one search in the background. The chunk's file is read first, as it can
 * have structures of another version or seed. For a chunk without any a job tries to place the structure, with what
 * also creates the starts of new chunks: on a worker, or on Minecraft's own thread for new chunks if a mod has a part
 * in it ({@link StructureStarts}).
 *
 * <p>Vanilla's check belongs to the server thread and remembers every chunk, and this remembers none. A chunk in
 * memory that isn't saved yet gives the same answer through its seed, and then its own starts count.
 */
final class LiveStructureChunks implements StructureChunks {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Their chance for a chunk is a pure function. Those of mods may extend them, and stay on Minecraft's thread. */
    private static final Set<Class<?>> KNOWN_PLACEMENTS =
            Set.of(ConcentricRingsStructurePlacement.class, RandomSpreadStructurePlacement.class);

    /** @param end done once the fields are read. The file's thread writes them until then */
    private record Scan(Candidate candidate, CollectFields fields, CompletableFuture<Void> end) {
    }

    /**
     * One batch on its way. It is always with one thread, which hands it to the next: Minecraft's background threads
     * ask the files, bring what they say up to date and begin each step, a worker tries to place structures, and
     * Minecraft's thread for new chunks does the same for those of mods. Only the placing is the worker's, because the
     * rest can write to the log or to a queue of Minecraft's.
     */
    private final class Look {
        private final List<Candidate> candidates;
        private final List<Scan> scans;

        /** In the order of the candidates. Null for what nobody can say yet. */
        private final @Nullable Sighting[] sightings;
        private final CompletableFuture<Sighting[]> result = new CompletableFuture<>();

        private Look(List<Candidate> candidates) {
            this.candidates = candidates;
            this.scans = new ArrayList<>(candidates.size());
            this.sightings = new Sighting[candidates.size()];
        }

        private void begin() {
            this.then(CompletableFuture.completedFuture(null), this::askFiles);
        }

        /**
         * Goes on in the background, and never on the thread that has ended the step before. If a step fails or the
         * search is over, so is this. Minecraft's background threads end after the server, which ends its searches
         * first. So one that is refused there has nobody waiting for it.
         */
        private void then(CompletableFuture<Void> step, Runnable next) {
            step.whenCompleteAsync((_, failure) -> {
                if (failure != null) {
                    this.result.completeExceptionally(failure);
                    return;
                }
                try {
                    LiveStructureChunks.this.requireOpen();
                    next.run();
                } catch (Throwable t) {
                    this.result.completeExceptionally(t);
                }
            }, LiveStructureChunks.this.background);
        }

        /** They answer later, on threads of their own. */
        private void askFiles() {
            CompletableFuture<?>[] ends = new CompletableFuture<?>[this.candidates.size()];
            for (int i = 0; i < ends.length; i++) {
                Candidate candidate = this.candidates.get(i);
                CollectFields fields = new CollectFields(new FieldSelector(IntTag.TYPE, "DataVersion"),
                        new FieldSelector("Level", "Structures", CompoundTag.TYPE, "Starts"),
                        new FieldSelector("structures", CompoundTag.TYPE, "starts"));
                Scan scan = new Scan(candidate, fields,
                        LiveStructureChunks.this.files.scanChunk(candidate.chunk(), fields));
                this.scans.add(scan);
                ends[i] = scan.end;
            }
            // One that has failed only says something about its own chunk.
            this.then(CompletableFuture.allOf(ends).handle((_, _) -> null), this::noteStored);
        }

        private void noteStored() {
            for (int i = 0; i < this.sightings.length; i++) {
                LiveStructureChunks.this.requireOpen();
                this.sightings[i] = LiveStructureChunks.this.findStored(this.scans.get(i));
            }
            if (this.firstOpen() < 0) {
                this.result.complete(this.sightings);
                return;
            }

            // As part of the structures of new chunks, with which it shares the code and the lanes.
            this.then(LiveStructureChunks.this.generation.run(GenerationTurns.Step.STRUCTURES, this::placeOnWorker,
                    LiveStructureChunks.this.background), this::handOverRest);
        }

        /** Leaves what has to be tried on Minecraft's thread. */
        private void placeOnWorker() {
            LiveStructureChunks.this.requireOpen();
            Climate.Sampler climate = LiveStructureChunks.this.createSampler();
            for (int i = 0; i < this.sightings.length; i++) {
                if (this.sightings[i] != null) {
                    continue;
                }

                LiveStructureChunks.this.requireOpen();
                Candidate candidate = this.candidates.get(i);
                if (KNOWN_PLACEMENTS.contains(candidate.group().placement().getClass())
                        && !LiveStructureChunks.this.isChosen(candidate)) {
                    this.sightings[i] = Sighting.ABSENT;
                } else if (LiveStructureChunks.this.starts.areForWorker(candidate.chunk())) {
                    this.sightings[i] = LiveStructureChunks.this.tryToPlace(candidate, climate);
                }
            }
        }

        private void handOverRest() {
            int first = this.firstOpen();
            if (first < 0) {
                this.result.complete(this.sightings);
                return;
            }

            // Behind all chunks that somebody needs.
            LiveStructureChunks.this.newChunks.submit(this::placeRest, this.candidates.get(first).chunk().pack(),
                    () -> ChunkLevel.MAX_LEVEL);
        }

        /** On Minecraft's thread for new chunks, which takes no more of them if this throws. */
        private void placeRest() {
            try {
                LiveStructureChunks.this.requireOpen();
                Climate.Sampler climate = LiveStructureChunks.this.createSampler();
                for (int i = 0; i < this.sightings.length; i++) {
                    LiveStructureChunks.this.requireOpen();
                    if (this.sightings[i] == null) {
                        this.sightings[i] = LiveStructureChunks.this.tryToPlace(this.candidates.get(i), climate);
                    }
                }
                this.result.complete(this.sightings);
            } catch (Throwable t) {
                this.result.completeExceptionally(t);
            }
        }

        /** The index of the first place that nobody has said anything about, or -1. */
        private int firstOpen() {
            return Arrays.asList(this.sightings).indexOf(null);
        }
    }

    private final ServerChunkCache source;
    private final GenerationTurns generation;
    private final ChunkScanAccess files;
    private final ChunkTaskDispatcher newChunks;
    private final ChunkGenerator generator;
    private final ChunkGeneratorStructureState state;
    private final StructureStarts starts;
    private final RegistryAccess registries;
    private final StructureTemplateManager templates;
    private final DataFixer fixer;
    private final ResourceKey<Level> dimension;

    /** Apart from the level, which no worker may ask. */
    private final LevelHeightAccessor heights;

    /** Null for a level whose biomes don't depend on a hint. */
    private final @Nullable BiomeHintAccess hints;

    /** Minecraft's threads, which may write to the log. */
    private final Executor background = Util.backgroundExecutor().forName("locateStructure");
    private volatile boolean closed;

    LiveStructureChunks(ServerLevel level, GenerationTurns generation, @Nullable BiomeHintAccess hints) {
        this.source = level.getChunkSource();
        this.generation = generation;
        this.files = this.source.chunkScanner();
        this.newChunks = ((WorldgenDispatcherAccessor) this.source.chunkMap).vanadium$worldgenDispatcher();
        this.generator = this.source.getGenerator();
        this.state = this.source.getGeneratorState();
        this.starts = ((StructureStartsAccess) this.source.chunkMap).vanadium$structureStarts();
        this.registries = level.registryAccess();
        this.templates = level.getServer().getStructureTemplateManager();
        this.fixer = level.getServer().getFixerUpper();
        this.dimension = level.dimension();
        this.heights = LevelHeightAccessor.create(level.getMinY(), level.getHeight());
        this.hints = hints;
    }

    @Override
    public boolean areRingsKnown() {
        return ((RingPositionsAccess) this.state).vanadium$ringPositions().areKnown();
    }

    @Override
    public @Nullable List<ChunkPos> ringPositions(ConcentricRingsStructurePlacement placement) {
        return this.state.getRingPositionsFor(placement);
    }

    @Override
    public CompletableFuture<Sighting[]> look(List<Candidate> candidates) {
        Look look = new Look(candidates);
        look.begin();
        return look.result;
    }

    /** Ends the jobs of a search that is over. Nobody asks for their results. */
    private void requireOpen() {
        if (this.closed) {
            throw new CancellationException("the search for a structure is over");
        }
    }

    /** What the chunk's file says, or null if it has nothing about structures. Not on a worker. */
    private @Nullable Sighting findStored(Scan scan) {
        ChunkPos pos = scan.candidate.chunk();
        if (scan.end.isCompletedExceptionally()) {
            LOGGER.warn("The structures in the file of the chunk {} can't be read", pos, scan.end.exceptionNow());
            return Sighting.NEEDS_CHUNK;
        }
        if (!(scan.fields.getResult() instanceof CompoundTag chunk)) {
            return null;
        }

        CompoundTag current;
        try {
            SimpleRegionStorage.injectDatafixingContext(chunk, ChunkMap.getChunkDataFixContextTag(this.dimension,
                    this.generator.getTypeNameForDataFixer()));
            current = DataFixTypes.CHUNK.updateToCurrentVersion(this.fixer, chunk, NbtUtils.getDataVersion(chunk));
        } catch (Exception e) {
            LOGGER.warn("The structures of the chunk {} can't be updated to this version", pos, e);
            return Sighting.NEEDS_CHUNK;
        }

        Optional<CompoundTag> stored = current.getCompound("structures").flatMap(tag -> tag.getCompound("starts"));
        if (stored.isEmpty()) {
            return null;
        }
        Set<Identifier> present = new HashSet<>();
        stored.get().forEach((key, tag) -> {
            Identifier id = Identifier.tryParse(key);
            Optional<CompoundTag> start = tag.asCompound();
            if (id != null && start.isPresent()
                    && !StructureStart.INVALID_START_ID.equals(start.get().getStringOr("id", ""))) {
                present.add(id);
            }
        });
        for (Holder<Structure> structure : scan.candidate.group().structures()) {
            if (present.contains(structure.unwrapKey().orElseThrow().identifier())) {
                return Sighting.present(structure);
            }
        }
        return Sighting.ABSENT;
    }

    /** Whether the placement's frequency lets the chunk have one. */
    private boolean isChosen(Candidate candidate) {
        ChunkPos pos = candidate.chunk();
        return candidate.group().placement().applyAdditionalChunkRestrictions(pos.x(), pos.z(),
                this.state.getLevelSeed());
    }

    private Sighting tryToPlace(Candidate candidate, Climate.Sampler climate) {
        if (!this.isChosen(candidate)) {
            return Sighting.ABSENT;
        }

        // The thread goes on with new chunks, which find the biomes that they would have found without the search.
        Object threadsHint = this.hints == null ? null : this.hints.vanadium$biomeHint();
        try {
            for (Holder<Structure> structure : candidate.group().structures()) {
                Structure.GenerationContext context = new Structure.GenerationContext(this.registries, this.generator,
                        this.generator.getBiomeSource(), climate, this.state.randomState(), this.templates,
                        this.state.getLevelSeed(), candidate.chunk(), this.heights,
                        structure.value().biomes()::contains);
                if (structure.value().findValidGenerationPoint(context).isPresent()) {
                    return Sighting.NEEDS_CHUNK;
                }
            }
            return Sighting.ABSENT;
        } finally {
            if (this.hints != null) {
                this.hints.vanadium$setBiomeHint(threadsHint);
            }
        }
    }

    /** It has caches, so each job needs one of its own. */
    private Climate.Sampler createSampler() {
        return this.state.randomState().createClimateSampler(SamplerContext.builder().enableCaches().build());
    }

    @Override
    public ChunkLoad load(ChunkPos chunk) {
        return new LiveChunkLoad(this.source, chunk, 0, ChunkStatus.STRUCTURE_STARTS, List.of(chunk));
    }

    @Override
    public @Nullable Holder<Structure> startIn(ChunkPos chunk, List<Holder<Structure>> structures) {
        ChunkHolder holder = this.source.chunkMap.getUpdatingChunkIfPresent(chunk.pack());
        ChunkAccess loaded = holder == null ? null : holder.getChunkIfPresent(ChunkStatus.STRUCTURE_STARTS);
        if (loaded == null) {
            throw new IllegalStateException("the chunk " + chunk + " is gone in spite of its ticket");
        }

        for (Holder<Structure> structure : structures) {
            StructureStart start = loaded.getStartForStructure(structure.value());
            if (start != null && start.isValid()) {
                return structure;
            }
        }
        return null;
    }

    @Override
    public void close() {
        this.closed = true;
    }
}
