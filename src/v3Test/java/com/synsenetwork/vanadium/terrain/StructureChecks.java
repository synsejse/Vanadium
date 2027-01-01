package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.Holder;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.densityfunction.SamplerContext;
import net.minecraft.world.level.levelgen.structure.BuiltinStructures;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.levelgen.structure.structures.JungleTemplePiece;
import net.minecraft.world.level.levelgen.structure.structures.StrongholdPieces;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.atomic.AtomicInteger;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Strongholds and fortresses that are assembled at the same time have the layouts that vanilla's own classes give them
 * one after the other. Nothing is placed in the world. All of it runs on threads of its own, and the server goes on.
 */
final class StructureChecks {
    private static final int THREADS = 4;

    /** Of each kind, on both sides of zero. */
    private static final int PLACES = 8;
    private static final int PLACE_SPACING = 37;

    /** Strongholds whose first attempt has no portal room, in addition to the others. */
    private static final int RETRIED_PLACES = 2;
    private static final int MAX_SEARCHED_PLACES = 2048;

    /** More in a row than vanilla draws between two pieces, so some are in the middle of choosing one. */
    private static final int FIRST_HELD_DRAW = 12;
    private static final int LAST_HELD_DRAW = 19;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final MinecraftServer server;
    private final ClassLoader game = StructurePiece.class.getClassLoader();
    private final VanillaStructures vanilla = new VanillaStructures();
    private @Nullable CompletableFuture<Void> comparison;

    StructureChecks(MinecraftServer server) {
        this.server = server;
    }

    void schedule(TickedChecks checks) {
        checks.then("structures: a box leaves both shared selectors alone", () -> {
            PieceAssembly piece = PieceAssembly.begin(this.game, PieceAssembly.Kind.STRONGHOLD,
                    this.server.overworld().getSeed(), new ChunkPos(0, 0));
            StructurePiece.BlockSelector bricks = Reflection.get(
                    Reflection.field(StrongholdPieces.class, "SMOOTH_STONE_SELECTOR"), null);
            StructurePiece.BlockSelector moss = Reflection.get(
                    Reflection.field(JungleTemplePiece.class, "STONE_SELECTOR"), null);
            piece.chooseBlock(bricks);
            piece.chooseBlock(moss);
            check(bricks.getNext().isAir() && moss.getNext().isAir(), "a shared selector kept the block");
        });
        this.schedule(checks, PieceAssembly.Kind.STRONGHOLD, BuiltinStructures.STRONGHOLD, Level.OVERWORLD);
        this.schedule(checks, PieceAssembly.Kind.FORTRESS, BuiltinStructures.FORTRESS, Level.NETHER);
    }

    private void schedule(TickedChecks checks, PieceAssembly.Kind kind, ResourceKey<Structure> key,
            ResourceKey<Level> dimension) {
        checks.then("structures: assemble " + kind, () -> {
            ServerLevel level = Objects.requireNonNull(this.server.getLevel(dimension), "a dimension is missing");
            Holder<Structure> structure = this.server.registryAccess().lookupOrThrow(Registries.STRUCTURE)
                    .getOrThrow(key);
            this.comparison = CompletableFuture.runAsync(() -> this.compare(kind, structure, level),
                    command -> Thread.ofPlatform().daemon().name("structure checks").start(command));
        });
        checks.await("structures: every " + kind + " is vanilla's", LIMIT.multipliedBy(3), () -> {
            CompletableFuture<Void> running = Objects.requireNonNull(this.comparison, "nothing was started");
            if (!running.isDone()) {
                return false;
            }
            running.join();
            return true;
        });
    }

    private void compare(PieceAssembly.Kind kind, Holder<Structure> structure, ServerLevel level) {
        List<ChunkPos> places = this.findPlaces(kind, level.getSeed());
        this.checkTurns(kind, level.getSeed(), places);
        this.checkHeldAttempt(kind, level.getSeed(), places);
        this.checkGeneration(kind, structure, level, places);
    }

    private List<ChunkPos> findPlaces(PieceAssembly.Kind kind, long seed) {
        List<ChunkPos> places = new ArrayList<>();
        for (int i = 0; i < PLACES; i++) {
            places.add(new ChunkPos((i - PLACES / 2) * PLACE_SPACING, (PLACES / 2 - i) * PLACE_SPACING));
        }
        if (kind == PieceAssembly.Kind.FORTRESS) {
            return places;
        }

        for (int i = 0; i < MAX_SEARCHED_PLACES && places.size() < PLACES + RETRIED_PLACES; i++) {
            ChunkPos pos = new ChunkPos(PLACES * PLACE_SPACING + i, -i);
            if (!PieceAssembly.begin(this.vanilla, kind, seed, pos).finish().hasPortalRoom()) {
                places.add(pos);
            }
        }
        check(places.size() == PLACES + RETRIED_PLACES, "too few strongholds that vanilla tries again");
        return places;
    }

    private List<CompoundTag> vanillaLayout(PieceAssembly.Kind kind, long seed, ChunkPos pos) {
        return PieceAssembly.begin(this.vanilla, kind, seed, pos).finish().layout();
    }

    /** Attempts that take turns on one thread, as they would if they gave it up in between. */
    private void checkTurns(PieceAssembly.Kind kind, long seed, List<ChunkPos> places) {
        List<PieceAssembly> assemblies = new ArrayList<>();
        for (ChunkPos pos : places) {
            assemblies.add(PieceAssembly.begin(this.game, kind, seed, pos));
        }
        PieceAssembly.finishInTurns(assemblies);

        for (int i = 0; i < places.size(); i++) {
            ChunkPos pos = places.get(i);
            check(assemblies.get(i).layout().equals(this.vanillaLayout(kind, seed, pos)),
                    () -> "a " + kind + " in turns with others is not vanilla's at " + pos);
        }
    }

    /** One stops in the middle of a choice until another thread is done with a whole one, which needs no lock of it. */
    private void checkHeldAttempt(PieceAssembly.Kind kind, long seed, List<ChunkPos> places) {
        ChunkPos heldPos = places.getFirst();
        ChunkPos otherPos = places.getLast();
        List<CompoundTag> other = this.vanillaLayout(kind, seed, otherPos);
        AtomicInteger finished = new AtomicInteger();

        PieceAssembly held = PieceAssembly.beginInterrupted(this.game, kind, seed, heldPos,
                FIRST_HELD_DRAW, LAST_HELD_DRAW, () -> Threads.runTogether(1, LIMIT, _ -> {
                    check(PieceAssembly.begin(this.game, kind, seed, otherPos).finish().layout().equals(other),
                            () -> "a " + kind + " beside a held one is not vanilla's at " + otherPos);
                    finished.incrementAndGet();
                })).finish();
        check(finished.get() == LAST_HELD_DRAW - FIRST_HELD_DRAW + 1, "the attempt was not held");
        check(held.layout().equals(this.vanillaLayout(kind, seed, heldPos)),
                () -> "a held " + kind + " is not vanilla's at " + heldPos);
    }

    /** The whole way that a chunk takes, with the height and the further attempts at a stronghold. */
    private void checkGeneration(PieceAssembly.Kind kind, Holder<Structure> structure, ServerLevel level,
            List<ChunkPos> places) {
        Structure reference = this.vanilla.create(kind);
        check(reference.getClass() != structure.value().getClass(), "the reference is the game's own class");
        List<List<CompoundTag>> expected = new ArrayList<>();
        for (ChunkPos pos : places) {
            expected.add(generate(reference, structure, level, pos, () -> { }));
        }

        // All have a place and begin with its pieces together. Each thread begins at another place.
        CyclicBarrier assembling = new CyclicBarrier(THREADS);
        Threads.runTogether(THREADS, LIMIT, index -> {
            for (int i = 0; i < places.size(); i++) {
                int next = (i + index) % places.size();
                ChunkPos pos = places.get(next);
                List<CompoundTag> layout = generate(structure.value(), structure, level, pos,
                        () -> Threads.await(assembling));
                check(layout.equals(expected.get(next)),
                        () -> "a " + kind + " generated beside others is not vanilla's at " + pos);
            }
        });
    }

    /** @param beforePieces runs when the place is accepted, which it is in any biome */
    private static List<CompoundTag> generate(Structure structure, Holder<Structure> holder, ServerLevel level,
            ChunkPos pos, Runnable beforePieces) {
        ChunkGenerator generator = level.getChunkSource().getGenerator();
        RandomState randomState = level.getChunkSource().randomState();
        StructureStart start = structure.generate(holder, level.dimension(), level.registryAccess(), generator,
                generator.getBiomeSource(),
                randomState.createClimateSampler(SamplerContext.builder().enableCaches().build()), randomState,
                level.getServer().getStructureTemplateManager(), level.getSeed(), pos, 0, level, _ -> {
                    beforePieces.run();
                    return true;
                });
        check(start.isValid(), () -> "nothing was generated at " + pos);
        return PieceAssembly.layout(start.getPieces());
    }
}
