package com.synsenetwork.vanadium.terrain;

import net.minecraft.core.Direction;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.Arrays;

/**
 * An immutable copy of a block's collision shape, relative to the block's corner. Any thread.
 *
 * <p>It keeps vanilla's grid rather than a list of boxes: an entity that is already inside a shape is stopped by the
 * grid's inner borders, and the grid's heights are those that an entity tries to step up to.
 */
public final class CollisionShape {
    /** Vanilla's tolerance: overlaps up to this size don't count, in blocks. */
    public static final double TOLERANCE = 1.0E-7;

    public static final CollisionShape EMPTY = new CollisionShape(new double[3][0], new boolean[0]);
    public static final CollisionShape FULL_BLOCK = new CollisionShape(
            new double[][] {{0.0, 1.0}, {0.0, 1.0}, {0.0, 1.0}}, new boolean[] {true});

    private static final int X = Direction.Axis.X.ordinal();
    private static final int Y = Direction.Axis.Y.ordinal();
    private static final int Z = Direction.Axis.Z.ordinal();

    /** The grid's borders in ascending order, by {@link Direction.Axis} ordinal. */
    private final double[][] borders;

    /** Whether each cell of the grid is solid, in the order of {@link #cellIndex}. */
    private final boolean[] solid;

    private final boolean large;

    private CollisionShape(double[][] borders, boolean[] solid) {
        this.borders = borders;
        this.solid = solid;

        boolean large = false;
        for (double[] axisBorders : borders) {
            if (axisBorders.length > 0) {
                large |= axisBorders[0] < 0.0 || axisBorders[axisBorders.length - 1] > 1.0;
            }
        }
        this.large = large;
    }

    /** Copies {@code shape}. On the thread that owns it. */
    public static CollisionShape of(VoxelShape shape) {
        if (shape.isEmpty()) {
            return EMPTY;
        }
        if (shape == Shapes.block()) {
            return FULL_BLOCK;
        }

        double[] bordersX = shape.getCoords(Direction.Axis.X).toDoubleArray();
        double[] bordersY = shape.getCoords(Direction.Axis.Y).toDoubleArray();
        double[] bordersZ = shape.getCoords(Direction.Axis.Z).toDoubleArray();
        int sizeY = bordersY.length - 1;
        int sizeZ = bordersZ.length - 1;
        boolean[] solid = new boolean[(bordersX.length - 1) * sizeY * sizeZ];

        // Which cells are solid isn't public, but the boxes that vanilla merges them into have the grid's own borders.
        shape.forAllBoxes((minX, minY, minZ, maxX, maxY, maxZ) -> {
            int endX = Arrays.binarySearch(bordersX, maxX);
            int endY = Arrays.binarySearch(bordersY, maxY);
            int endZ = Arrays.binarySearch(bordersZ, maxZ);
            for (int x = Arrays.binarySearch(bordersX, minX); x < endX; x++) {
                for (int y = Arrays.binarySearch(bordersY, minY); y < endY; y++) {
                    for (int z = Arrays.binarySearch(bordersZ, minZ); z < endZ; z++) {
                        solid[(x * sizeY + y) * sizeZ + z] = true;
                    }
                }
            }
        });
        return new CollisionShape(new double[][] {bordersX, bordersY, bordersZ}, solid);
    }

    public boolean isEmpty() {
        return this.solid.length == 0;
    }

    /** Whether it reaches out of its block, as a fence's does. */
    public boolean isLarge() {
        return this.large;
    }

    /** The grid's borders along the y axis. Callers must not change them. */
    double[] heights() {
        return this.borders[Y];
    }

    /**
     * Whether it overlaps a box, given relative to the block's corner. As in vanilla, a full block counts from the
     * smallest overlap and any other shape from one larger than {@link #TOLERANCE} along every axis. It sees all of the
     * shape, also what reaches out of the block, and a box that lies inside it. Vanilla adds the corner to the shape
     * instead of subtracting it from the box, so far from the origin the two can differ by the rounding of a
     * coordinate. Who may not miss an overlap has to ask with a box that is larger by more than that and the tolerance.
     */
    public boolean intersects(double minX, double minY, double minZ, double maxX, double maxY, double maxZ) {
        if (this == FULL_BLOCK) {
            return minX < 1.0 && maxX > 0.0 && minY < 1.0 && maxY > 0.0 && minZ < 1.0 && maxZ > 0.0;
        }

        for (int x = 0; x < this.borders[X].length - 1; x++) {
            if (!overlaps(this.borders[X], x, minX, maxX)) {
                continue;
            }
            for (int y = 0; y < this.borders[Y].length - 1; y++) {
                if (!overlaps(this.borders[Y], y, minY, maxY)) {
                    continue;
                }
                for (int z = 0; z < this.borders[Z].length - 1; z++) {
                    if (this.solid[this.cellIndex(x, y, z)] && overlaps(this.borders[Z], z, minZ, maxZ)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * How far a box gets along an axis before this shape stops it: vanilla's {@code VoxelShape.collide}.
     *
     * @param axis     the {@link Direction.Axis} ordinal
     * @param origins  block coordinates, of which the three from {@code origin} on are this shape's block
     * @param min      the box's lower corner
     * @param max      the box's upper corner
     * @param distance how far the box would go, negative towards lower coordinates
     */
    double clip(int axis, int[] origins, int origin, double[] min, double[] max, double distance) {
        if (Math.abs(distance) < TOLERANCE) {
            return 0.0;
        }

        int axisB = (axis + 1) % 3;
        int axisC = (axis + 2) % 3;
        int originB = origins[origin + axisB];
        int originC = origins[origin + axisC];
        int startB = Math.max(0, this.cellAt(axisB, originB, min[axisB] + TOLERANCE));
        int endB = Math.min(this.borders[axisB].length - 1, this.cellAt(axisB, originB, max[axisB] - TOLERANCE) + 1);
        int startC = Math.max(0, this.cellAt(axisC, originC, min[axisC] + TOLERANCE));
        int endC = Math.min(this.borders[axisC].length - 1, this.cellAt(axisC, originC, max[axisC] - TOLERANCE) + 1);
        double[] axisBorders = this.borders[axis];
        int originA = origins[origin + axis];

        if (distance > 0.0) {
            for (int a = this.cellAt(axis, originA, max[axis] - TOLERANCE) + 1; a < axisBorders.length - 1; a++) {
                if (this.hasSolid(axis, a, startB, endB, startC, endC)) {
                    double free = axisBorders[a] + originA - max[axis];
                    return free >= -TOLERANCE ? Math.min(distance, free) : distance;
                }
            }
            return distance;
        }

        for (int a = this.cellAt(axis, originA, min[axis] + TOLERANCE) - 1; a >= 0; a--) {
            if (this.hasSolid(axis, a, startB, endB, startC, endC)) {
                double free = axisBorders[a + 1] + originA - min[axis];
                return free <= TOLERANCE ? Math.max(distance, free) : distance;
            }
        }
        return distance;
    }

    /** Whether layer {@code a} along {@code axis} has a solid cell in the given range of the two axes after it. */
    private boolean hasSolid(int axis, int a, int startB, int endB, int startC, int endC) {
        for (int b = startB; b < endB; b++) {
            for (int c = startC; c < endC; c++) {
                int cell = switch (axis) {
                    case 0 -> this.cellIndex(a, b, c);
                    case 1 -> this.cellIndex(c, a, b);
                    default -> this.cellIndex(b, c, a);
                };
                if (this.solid[cell]) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The cell a coordinate lies in: -1 before the grid, and the number of cells behind it. */
    private int cellAt(int axis, int origin, double coordinate) {
        double[] axisBorders = this.borders[axis];
        int cell = -1;
        // Adds the origin to the border, as vanilla does: subtracting it from the coordinate rounds differently.
        while (cell + 1 < axisBorders.length && coordinate >= axisBorders[cell + 1] + origin) {
            cell++;
        }
        return cell;
    }

    private int cellIndex(int x, int y, int z) {
        return (x * (this.borders[Y].length - 1) + y) * (this.borders[Z].length - 1) + z;
    }

    private static boolean overlaps(double[] axisBorders, int cell, double min, double max) {
        return Math.min(axisBorders[cell + 1], max) - Math.max(axisBorders[cell], min) > TOLERANCE;
    }

    @Override
    public boolean equals(Object other) {
        return this == other || other instanceof CollisionShape shape
                && Arrays.equals(this.solid, shape.solid) && Arrays.deepEquals(this.borders, shape.borders);
    }

    @Override
    public int hashCode() {
        return 31 * Arrays.hashCode(this.solid) + Arrays.deepHashCode(this.borders);
    }
}
