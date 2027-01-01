package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.WorldGenLevel;
import net.minecraft.world.level.levelgen.LegacyRandomSource;
import net.minecraft.world.level.levelgen.WorldgenRandom;
import net.minecraft.world.level.levelgen.structure.BoundingBox;
import net.minecraft.world.level.levelgen.structure.StructurePiece;
import net.minecraft.world.level.levelgen.structure.pieces.StructurePiecesBuilder;

import java.util.ArrayList;
import java.util.List;

/**
 * One attempt at a stronghold or a fortress, a piece at a time, so that others can go on between two pieces. It does
 * what vanilla's structures do in one go, except for moving the result to its height. One thread at a time.
 */
final class PieceAssembly {
    private static final String PACKAGE = "net.minecraft.world.level.levelgen.structure.structures.";

    enum Kind {
        STRONGHOLD("Stronghold"),
        FORTRESS("NetherFortress");

        private final String prefix;

        Kind(String prefix) {
            this.prefix = prefix;
        }

        String structureClass() {
            return PACKAGE + this.prefix + "Structure";
        }

        String piecesClass() {
            return PACKAGE + this.prefix + "Pieces";
        }
    }

    /** Does something else in the middle of some draws, and then goes on with vanilla's numbers. */
    private static final class InterruptedRandom extends WorldgenRandom {
        private final int firstDraw;
        private final int lastDraw;
        private final Runnable atDraw;
        private int draws;

        InterruptedRandom(int firstDraw, int lastDraw, Runnable atDraw) {
            super(new LegacyRandomSource(0));
            this.firstDraw = firstDraw;
            this.lastDraw = lastDraw;
            this.atDraw = atDraw;
        }

        @Override
        public int next(int bits) {
            this.draws++;
            if (this.draws >= this.firstDraw && this.draws <= this.lastDraw) {
                this.atDraw.run();
            }
            return super.next(bits);
        }
    }

    private final WorldgenRandom random;
    private final StructurePiecesBuilder builder = new StructurePiecesBuilder();
    private final StructurePiece start;
    private final List<StructurePiece> pending;
    private boolean isStarted;

    private PieceAssembly(ClassLoader classes, Kind kind, long seed, ChunkPos pos, WorldgenRandom random) {
        this.random = random;
        this.random.setLargeFeatureSeed(seed, pos.x(), pos.z());
        try {
            if (kind == Kind.STRONGHOLD) {
                Reflection.call(Reflection.method(Class.forName(kind.piecesClass(), true, classes), "resetPieces"),
                        null);
            }
            Class<? extends StructurePiece> type = Class.forName(kind.piecesClass() + "$StartPiece", true, classes)
                    .asSubclass(StructurePiece.class);
            this.start = Reflection.create(
                    Reflection.constructor(type, RandomSource.class, int.class, int.class),
                    random, pos.getBlockX(2), pos.getBlockZ(2));
            this.pending = Reflection.get(Reflection.field(type, "pendingChildren"), this.start);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(e);
        }
        this.builder.addPiece(this.start);
    }

    /** @param classes has the pieces: the game's loader or {@link VanillaStructures} */
    static PieceAssembly begin(ClassLoader classes, Kind kind, long seed, ChunkPos pos) {
        return new PieceAssembly(classes, kind, seed, pos, new WorldgenRandom(new LegacyRandomSource(0)));
    }

    /** The draws count from 1 on, including those for the seed. */
    static PieceAssembly beginInterrupted(ClassLoader classes, Kind kind, long seed, ChunkPos pos,
            int firstDraw, int lastDraw, Runnable atDraw) {
        return new PieceAssembly(classes, kind, seed, pos, new InterruptedRandom(firstDraw, lastDraw, atDraw));
    }

    /** Adds what follows one piece. False if all pieces are there. */
    private boolean step() {
        if (!this.isStarted) {
            this.isStarted = true;
            this.start.addChildren(this.start, this.builder, this.random);
            return true;
        }
        if (this.pending.isEmpty()) {
            return false;
        }

        StructurePiece piece = this.pending.remove(this.random.nextInt(this.pending.size()));
        piece.addChildren(this.start, this.builder, this.random);
        return true;
    }

    PieceAssembly finish() {
        while (this.step()) {
            // Each step is a piece.
        }
        return this;
    }

    /** Each adds one piece and then lets all others do so, until all are done. */
    static void finishInTurns(List<PieceAssembly> assemblies) {
        boolean isAnyGrowing = true;
        while (isAnyGrowing) {
            isAnyGrowing = false;
            for (PieceAssembly assembly : assemblies) {
                isAnyGrowing |= assembly.step();
            }
        }
    }

    /** Vanilla tries a stronghold again with another seed if this is missing. */
    boolean hasPortalRoom() {
        return Reflection.get(Reflection.field(this.start.getClass(), "portalRoomPiece"), this.start) != null;
    }

    /** The box misses the piece. Minecraft chooses the block but needs no level to place it. */
    void chooseBlock(StructurePiece.BlockSelector selector) {
        BoundingBox outside = new BoundingBox(0, -1000, 0, 0, -1000, 0);
        Reflection.call(Reflection.method(StructurePiece.class, "generateBox", WorldGenLevel.class,
                        BoundingBox.class, int.class, int.class, int.class, int.class, int.class, int.class,
                        boolean.class, RandomSource.class, StructurePiece.BlockSelector.class),
                this.start, null, outside, 0, 0, 0, 0, 0, 0, false, this.random, selector);
    }

    List<CompoundTag> layout() {
        return layout(this.builder.build().pieces());
    }

    /** All that a world saves of the pieces, in their order: kind, box, direction, depth, doors and branches. */
    static List<CompoundTag> layout(List<StructurePiece> pieces) {
        List<CompoundTag> layout = new ArrayList<>();
        for (StructurePiece piece : pieces) {
            // Only pieces made from templates use the context.
            layout.add(piece.createTag(null));
        }
        return layout;
    }
}
