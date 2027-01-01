package com.synsenetwork.vanadium.fluid;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.Mth;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.material.FlowingFluid;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.function.Predicate;

/**
 * What each block state is to water and lava, so that a worker asks no block and joins no shapes. Any thread.
 *
 * <p>A fluid is written as the bits {@link #WATER} or {@link #LAVA}, {@link #SOURCE}, {@link #FALLING} and its
 * {@link #AMOUNT}, and 0 is none. The traits of a state are those of its fluid with the other bits.
 */
final class FluidMaterials {
    /** From 1 to 8, in the lowest bits. */
    static final int AMOUNT = 0xF;
    static final int FULL_AMOUNT = 8;
    static final int SOURCE = 1 << 4;
    static final int FALLING = 1 << 5;
    static final int WATER = 1 << 6;
    static final int LAVA = 1 << 7;
    static final int FLUID = AMOUNT | SOURCE | FALLING | WATER | LAVA;

    /** Fluids can get into the block, at least some. */
    static final int HOLDS_FLUID = 1 << 8;

    /** The block decides itself which fluids it takes, and stays. */
    static final int CONTAINER = 1 << 9;

    /** What two sources need below them to make a third. */
    static final int SOLID = 1 << 10;

    /** Nobody knows without the live world what fluids do here: that is left to Minecraft. */
    static final int UNCERTAIN = 1 << 11;

    /** For a {@link #CONTAINER}: which fluids it takes. */
    private static final int TAKES_WATER_SOURCE = 1 << 12;
    private static final int TAKES_FLOWING_WATER = 1 << 13;
    private static final int TAKES_LAVA_SOURCE = 1 << 14;
    private static final int TAKES_FLOWING_LAVA = 1 << 15;

    private static final int DIRECTIONS = Direction.values().length;

    /** The side of a block is a grid of so many squares along each axis, as vanilla's shapes are. */
    private static final int GRID = 16;
    private static final int ROWS_PER_LONG = Long.SIZE / GRID;
    private static final int LONGS_PER_FACE = GRID / ROWS_PER_LONG;

    /** In blocks. */
    private static final double TOLERANCE = 1.0E-7;

    /** The number of a side that leaves everything open, and of one that is closed by itself. */
    private static final int OPEN_FACE = 0;
    private static final int CLOSED_FACE = 1;

    /** By block state id. */
    private final int[] traits;

    /** The number of the shape on each side, by {@link Direction#ordinal}, state after state. */
    private final char[] faces;

    /** The squares that each shape of a side covers, face after face. */
    private final long[] covered;

    private final int air;
    private final int voidAir;
    private final int bedrock;

    /** Block state ids by {@link LiquidBlock#LEVEL}. */
    private final int[] water;
    private final int[] lava;

    private FluidMaterials(int[] traits, char[] faces, long[] covered) {
        this.traits = traits;
        this.faces = faces;
        this.covered = covered;
        this.air = Block.getId(Blocks.AIR.defaultBlockState());
        this.voidAir = Block.getId(Blocks.VOID_AIR.defaultBlockState());
        this.bedrock = Block.getId(Blocks.BEDROCK.defaultBlockState());
        this.water = levels(Blocks.WATER);
        this.lava = levels(Blocks.LAVA);
    }

    private static int[] levels(Block liquid) {
        int[] ids = new int[LiquidBlock.LEVEL.getPossibleValues().size()];
        for (int level = 0; level < ids.length; level++) {
            ids[level] = Block.getId(liquid.defaultBlockState().setValue(LiquidBlock.LEVEL, level));
        }
        return ids;
    }

    /** Of all registered blocks, with the tags as they are. Server thread. */
    static FluidMaterials ofRegisteredBlocks() {
        return of(state -> state.is(BlockTags.WASHED_AWAY_BY_FLUIDS));
    }

    /**
     * For tests, which have no tags.
     *
     * @param isWashedAway whether fluids replace the block
     */
    static FluidMaterials of(Predicate<BlockState> isWashedAway) {
        int[] traits = new int[Block.BLOCK_STATE_REGISTRY.size()];
        char[] faces = new char[traits.length * DIRECTIONS];
        FaceNumbers numbers = new FaceNumbers();
        for (int id = 0; id < traits.length; id++) {
            BlockState state = Block.stateById(id);
            traits[id] = describe(state, isWashedAway.test(state));
            // A shape that isn't the same everywhere either is uncertain or belongs to a block that holds no fluid.
            if (!state.getBlock().hasDynamicShape()) {
                char[] sides = numbers.sides(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
                System.arraycopy(sides, 0, faces, id * DIRECTIONS, DIRECTIONS);
            }
        }
        return new FluidMaterials(traits, faces, numbers.covered.toLongArray());
    }

    // FlowingFluid tests this exact flag below a possible source. A collision shape gives a different answer.
    @SuppressWarnings("deprecation")
    private static int describe(BlockState state, boolean washedAway) {
        Block block = state.getBlock();
        FluidState fluidState = state.getFluidState();
        int traits = traits(fluidState);
        boolean certain = (traits != 0 || fluidState.isEmpty()) && !block.hasDynamicShape();
        if (state.isSolid()) {
            traits |= SOLID;
        }

        if (block instanceof LiquidBlockContainer container) {
            traits |= HOLDS_FLUID | CONTAINER;
            // A mod's may look at the world around it.
            if (BuiltInRegistries.BLOCK.getKey(block).getNamespace().equals(Identifier.DEFAULT_NAMESPACE)) {
                traits |= takes(container, state, Fluids.WATER, TAKES_WATER_SOURCE)
                        | takes(container, state, Fluids.FLOWING_WATER, TAKES_FLOWING_WATER)
                        | takes(container, state, Fluids.LAVA, TAKES_LAVA_SOURCE)
                        | takes(container, state, Fluids.FLOWING_LAVA, TAKES_FLOWING_LAVA);
            } else {
                certain = false;
            }
        } else if (washedAway) {
            traits |= HOLDS_FLUID;
        }

        boolean takesPart = (traits & HOLDS_FLUID) != 0 || !fluidState.isEmpty();
        return takesPart && !certain ? traits | UNCERTAIN : traits;
    }

    private static int takes(LiquidBlockContainer container, BlockState state, Fluid fluid, int trait) {
        return container.canPlaceLiquid(null, EmptyBlockGetter.INSTANCE, BlockPos.ZERO, state, fluid) ? trait : 0;
    }

    /** The bits of a fluid, or 0 for none and for a mod's. */
    private static int traits(FluidState fluid) {
        int kind = kindOf(fluid.getType());
        if (kind == 0) {
            return 0;
        }
        return kind | fluid.getAmount() | (fluid.getValue(FlowingFluid.FALLING) ? FALLING : 0);
    }

    /**
     * {@link #WATER} or {@link #LAVA}, with {@link #SOURCE} if the type is that of its sources, or 0 for any other
     * fluid.
     */
    static int kindOf(Fluid type) {
        if (type == Fluids.WATER) {
            return WATER | SOURCE;
        }
        if (type == Fluids.FLOWING_WATER) {
            return WATER;
        }
        if (type == Fluids.LAVA) {
            return LAVA | SOURCE;
        }
        return type == Fluids.FLOWING_LAVA ? LAVA : 0;
    }

    /** Vanilla's state of a fluid that is written in bits. */
    static FluidState stateOf(int fluid) {
        if (fluid == 0) {
            return Fluids.EMPTY.defaultFluidState();
        }

        FlowingFluid type = (fluid & WATER) != 0 ? Fluids.WATER : Fluids.LAVA;
        return (fluid & SOURCE) != 0
                ? type.getSource(false)
                : type.getFlowing(fluid & AMOUNT, (fluid & FALLING) != 0);
    }

    /** What is at a block, by the id of its state. */
    int traits(int stateId) {
        return this.traits[stateId];
    }

    /** The id of the block that is nothing but this fluid, or of air for none. */
    int blockOf(int fluid) {
        if (fluid == 0) {
            return this.air;
        }

        int level = 0;
        if ((fluid & SOURCE) == 0) {
            level = FULL_AMOUNT - (fluid & AMOUNT) + ((fluid & FALLING) != 0 ? FULL_AMOUNT : 0);
        }
        return ((fluid & WATER) != 0 ? this.water : this.lava)[level];
    }

    /** What vanilla finds above and below the world. */
    int voidAir() {
        return this.voidAir;
    }

    /** A block that no fluid gets through. */
    int bedrock() {
        return this.bedrock;
    }

    /** Whether a block with these traits has room for the fluid, if it {@linkplain #HOLDS_FLUID holds} any. */
    static boolean takes(int traits, int fluid) {
        if ((traits & CONTAINER) == 0) {
            return true;
        }

        boolean source = (fluid & SOURCE) != 0;
        int needed;
        if ((fluid & WATER) != 0) {
            needed = source ? TAKES_WATER_SOURCE : TAKES_FLOWING_WATER;
        } else {
            needed = source ? TAKES_LAVA_SOURCE : TAKES_FLOWING_LAVA;
        }
        return (traits & needed) != 0;
    }

    /**
     * Whether the collision shapes of two neighbours leave no gap between them, each alone or both together.
     *
     * @param direction the {@link Direction#ordinal} from the one to the other; opposite ones differ in the lowest bit
     */
    boolean areClosed(int fromStateId, int toStateId, int direction) {
        int from = this.faces[fromStateId * DIRECTIONS + direction];
        int to = this.faces[toStateId * DIRECTIONS + (direction ^ 1)];
        if (from == CLOSED_FACE || to == CLOSED_FACE) {
            return true;
        }
        if (from == OPEN_FACE || to == OPEN_FACE) {
            return false;
        }

        for (int i = 0; i < LONGS_PER_FACE; i++) {
            if ((this.covered[from * LONGS_PER_FACE + i] | this.covered[to * LONGS_PER_FACE + i]) != -1L) {
                return false;
            }
        }
        return true;
    }

    /** Numbers the different shapes of sides while the table is made. */
    private static final class FaceNumbers {
        private final Object2IntOpenHashMap<LongArrayList> numbers = new Object2IntOpenHashMap<>();
        private final LongArrayList covered = new LongArrayList();

        /** Most states share their shape with others. */
        private final Map<VoxelShape, char[]> known = new IdentityHashMap<>();

        private FaceNumbers() {
            this.numbers.defaultReturnValue(-1);
            long[] closed = new long[LONGS_PER_FACE];
            Arrays.fill(closed, -1L);
            this.number(new long[LONGS_PER_FACE]);
            this.number(closed);
        }

        private char[] sides(VoxelShape shape) {
            char[] sides = this.known.get(shape);
            if (sides == null) {
                sides = new char[DIRECTIONS];
                for (Direction direction : Direction.values()) {
                    sides[direction.ordinal()] = this.number(cover(shape, direction));
                }
                this.known.put(shape, sides);
            }
            return sides;
        }

        private char number(long[] squares) {
            LongArrayList key = LongArrayList.wrap(squares);
            int number = this.numbers.getInt(key);
            if (number < 0) {
                number = this.numbers.size();
                if (number > Character.MAX_VALUE) {
                    throw new IllegalStateException("The registered blocks have more than "
                            + (Character.MAX_VALUE + 1) + " different sides");
                }
                this.numbers.put(key, number);
                this.covered.addAll(key);
            }
            return (char) number;
        }

        /**
         * The squares of a side that a shape covers where it touches it. One that it covers in part counts as open.
         * As in vanilla, a shape that reaches over the side doesn't touch it.
         */
        private static long[] cover(VoxelShape shape, Direction direction) {
            long[] squares = new long[LONGS_PER_FACE];
            Direction.Axis axis = direction.getAxis();
            boolean positive = direction.getAxisDirection() == Direction.AxisDirection.POSITIVE;
            double side = positive ? 1.0 : 0.0;
            if (shape.isEmpty() || Math.abs((positive ? shape.max(axis) : shape.min(axis)) - side) > TOLERANCE) {
                return squares;
            }

            shape.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> {
                double end = positive ? axis.choose(maxX, maxY, maxZ) : axis.choose(minX, minY, minZ);
                if (Math.abs(end - side) > TOLERANCE) {
                    return;
                }

                boolean alongX = axis == Direction.Axis.X;
                boolean alongZ = axis == Direction.Axis.Z;
                int lastRow = last(alongX ? maxY : maxX);
                int firstColumn = first(alongZ ? minY : minZ);
                int lastColumn = last(alongZ ? maxY : maxZ);
                for (int row = first(alongX ? minY : minX); row <= lastRow; row++) {
                    for (int column = firstColumn; column <= lastColumn; column++) {
                        squares[row / ROWS_PER_LONG] |= 1L << row % ROWS_PER_LONG * GRID + column;
                    }
                }
            });
            return squares;
        }

        private static int first(double min) {
            return Math.max(0, Mth.ceil((min - TOLERANCE) * GRID));
        }

        private static int last(double max) {
            return Math.min(GRID, Mth.floor((max + TOLERANCE) * GRID)) - 1;
        }
    }
}
