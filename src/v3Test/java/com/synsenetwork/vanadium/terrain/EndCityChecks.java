package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePieceSerializationContext;
import net.minecraft.world.level.levelgen.structure.structures.EndCityPieces;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplateManager;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * An End city has the pieces and the one ship that vanilla's own classes give it, also if another city is assembled
 * in the middle of it. Each overlap is one for which vanilla's classes do get two ships or none. Nothing is placed in
 * the world. All of it runs on threads of its own, and the server goes on.
 */
final class EndCityChecks {
    private static final BlockPos ORIGIN = new BlockPos(0, 64, 0);

    /** Each seed is a city. */
    private static final int MAX_SEARCHED_SEEDS = 2048;

    /** The draws count from 1 on. */
    private static final int NEVER = 0;
    private static final int FIRST_DRAW = 1;

    private static final Duration OVERLAP_LIMIT = Duration.ofSeconds(60);
    private static final Duration LIMIT = Duration.ofSeconds(300);

    /**
     * @param layout all that a world saves of the pieces, in their order
     * @param draws  how many random numbers it took
     */
    private record City(long seed, List<CompoundTag> layout, int draws) {
        long ships() {
            return this.layout.stream().filter(piece -> piece.getStringOr("Template", "").equals("ship")).count();
        }
    }

    /** The other city is assembled when the held one draws this number. Both are as vanilla has them alone. */
    private record Overlap(City held, City other, int draw) {
    }

    /** Does something else before one draw, and then goes on with vanilla's numbers. */
    private static final class InterruptedRandom extends LegacyRandomSource {
        private final int heldDraw;
        private final Runnable atDraw;
        private int draws;

        InterruptedRandom(long seed, int heldDraw, Runnable atDraw) {
            super(seed);
            this.heldDraw = heldDraw;
            this.atDraw = atDraw;
        }

        @Override
        public int next(int bits) {
            this.draws++;
            if (this.draws == this.heldDraw) {
                this.atDraw.run();
            }
            return super.next(bits);
        }
    }

    private final MinecraftServer server;
    private final Method game = assembly(EndCityPieces.class);

    /** Only one thread at a time may use it. */
    private final Method vanilla;
    private @Nullable CompletableFuture<Void> comparison;

    EndCityChecks(MinecraftServer server) {
        this.server = server;
        try {
            this.vanilla = assembly(Class.forName(EndCityPieces.class.getName(), true, new VanillaStructures()));
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
    }

    private static Method assembly(Class<?> pieces) {
        return Reflection.method(pieces, "startHouseTower", StructureTemplateManager.class, BlockPos.class,
                Rotation.class, List.class, RandomSource.class);
    }

    void schedule(TickedChecks checks) {
        checks.then("end cities: assemble them inside each other", () ->
                this.comparison = CompletableFuture.runAsync(this::compare,
                        command -> Thread.ofPlatform().daemon().name("end city checks").start(command)));
        checks.await("end cities: every one is vanilla's", LIMIT, () -> {
            CompletableFuture<Void> running = Objects.requireNonNull(this.comparison, "nothing was started");
            if (!running.isDone()) {
                return false;
            }
            running.join();
            return true;
        });
    }

    private void compare() {
        check(this.game.getDeclaringClass() != this.vanilla.getDeclaringClass(),
                "the reference is the game's own class");
        City withShip = this.findCity(1);
        City withoutShip = this.findCity(0);

        // The ship of the other city takes the held one's away. One without a ship lets the held one have a second.
        this.checkOverlap(this.findOverlap(withShip, 0));
        this.checkOverlap(this.findOverlap(withoutShip, 2));

        this.failAtLastDraw(withShip);
        check(this.assemble(this.game, withShip.seed).equals(withShip), "a city after a failed one is not vanilla's");
    }

    private City findCity(int ships) {
        for (long seed = 0; seed < MAX_SEARCHED_SEEDS; seed++) {
            City city = this.assemble(this.vanilla, seed);
            if (city.ships() == ships) {
                return city;
            }
        }
        throw new AssertionError("vanilla has no city whose number of ships is " + ships);
    }

    /** One where vanilla's shared field gives the held city, which has one ship, another number of them. */
    private Overlap findOverlap(City other, int wrongShips) {
        for (long seed = 0; seed < MAX_SEARCHED_SEEDS; seed++) {
            City held = this.assemble(this.vanilla, seed);
            if (seed == other.seed || held.ships() != 1) {
                continue;
            }

            for (int draw = FIRST_DRAW; draw <= held.draws; draw++) {
                City disturbed = this.assemble(this.vanilla, seed, draw, () ->
                        this.assemble(this.vanilla, other.seed));
                if (disturbed.ships() == wrongShips) {
                    return new Overlap(held, other, draw);
                }
            }
        }
        throw new AssertionError("vanilla's cities don't disturb each other, so the check would prove nothing");
    }

    private void checkOverlap(Overlap overlap) {
        City other = overlap.other;
        Runnable assembleOther = () -> check(this.assemble(this.game, other.seed).equals(other),
                () -> "the city of seed " + other.seed + " in the middle of another is not vanilla's");

        // The held one waits for the other, so a lock around a city would end this by its limit.
        this.checkHeld(overlap, "beside one on another thread", () ->
                Threads.runTogether(1, OVERLAP_LIMIT, _ -> assembleOther.run()));
        this.checkHeld(overlap, "around another on its own thread", assembleOther);
        this.checkHeld(overlap, "around one that fails", () -> this.failAtLastDraw(other));
    }

    private void checkHeld(Overlap overlap, String situation, Runnable atDraw) {
        City held = this.assemble(this.game, overlap.held.seed, overlap.draw, atDraw);
        check(held.ships() == 1, () -> "a city " + situation + " has " + held.ships() + " ships");
        check(held.equals(overlap.held),
                () -> "the city of seed " + held.seed + " " + situation + " is not vanilla's");
    }

    /** Ends the game's own attempt by an exception, when all that it is going to decide on ships is decided. */
    private void failAtLastDraw(City city) {
        IllegalStateException failure = new IllegalStateException("the city is given up");
        try {
            this.assemble(this.game, city.seed, city.draws, () -> {
                throw failure;
            });
        } catch (IllegalStateException e) {
            check(e == failure, () -> "the city failed for another reason: " + e);
            return;
        }
        throw new AssertionError("the city did not fail");
    }

    private City assemble(Method assembly, long seed) {
        return this.assemble(assembly, seed, NEVER, () -> { });
    }

    private City assemble(Method assembly, long seed, int heldDraw, Runnable atDraw) {
        InterruptedRandom random = new InterruptedRandom(seed, heldDraw, atDraw);
        List<StructurePiece> pieces = new ArrayList<>();
        Reflection.call(assembly, null, this.server.getStructureTemplateManager(), ORIGIN, Rotation.NONE, pieces,
                random);

        StructurePieceSerializationContext context =
                StructurePieceSerializationContext.fromLevel(this.server.overworld());
        List<CompoundTag> layout = new ArrayList<>();
        for (StructurePiece piece : pieces) {
            layout.add(piece.createTag(context));
        }
        return new City(seed, layout, random.draws);
    }
}
