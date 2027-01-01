package com.synsenetwork.vanadium.light;

import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import net.minecraft.core.Direction;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.lighting.LightEngine;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.shapes.Shapes;
import net.minecraft.world.phys.shapes.VoxelShape;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * What light sees of each block state, so that a worker asks no block and joins no shapes. States that light can't tell
 * apart share a material, such as stone and dirt. Materials are numbers that mean nothing to another instance: one per
 * server. Any thread.
 */
public final class LightMaterials {
    /** The material of air, which vanilla registers first. */
    static final int AIR = 0;

    static final int MAX_LEVEL = 15;

    /** By {@link Direction#ordinal}, in which opposite directions differ in the lowest bit. */
    private static final Direction[] DIRECTIONS = Direction.values();

    /** The face of a block that stops no light by its shape. */
    private static final int OPEN_FACE = 0;

    /** Less than this much of a block's side leaves a gap, whatever vanilla's tolerances are. */
    private static final double COVERED_AREA = 0.999;

    /** @param faces the number of its shape on each side, by direction */
    private record Material(int emission, int dampening, List<Integer> faces) {
    }

    /** The boxes of a shape that fills the block along {@code axis}. */
    private record Face(Direction.Axis axis, List<AABB> boxes) {
    }

    /** By block state id. */
    private final char[] materials;

    /** By material. */
    private final byte[] emissions;
    private final byte[] dampenings;
    private final boolean[] shaped;

    /** The number of the shape on each side: one for each direction, material after material. */
    private final int[] faces;
    private final int faceCount;

    /** Whether two faces that touch leave no gap, by the one's number times the number of faces, plus the other's. */
    private final BitSet closed;

    private LightMaterials(char[] materials, List<Material> distinct, int faceCount, BitSet closed) {
        this.materials = materials;
        this.emissions = new byte[distinct.size()];
        this.dampenings = new byte[distinct.size()];
        this.shaped = new boolean[distinct.size()];
        this.faces = new int[distinct.size() * DIRECTIONS.length];
        this.faceCount = faceCount;
        this.closed = closed;

        for (int material = 0; material < distinct.size(); material++) {
            Material properties = distinct.get(material);
            this.emissions[material] = (byte) properties.emission();
            this.dampenings[material] = (byte) properties.dampening();
            for (int direction = 0; direction < DIRECTIONS.length; direction++) {
                int face = properties.faces().get(direction);
                this.faces[material * DIRECTIONS.length + direction] = face;
                this.shaped[material] |= face != OPEN_FACE;
            }
        }
    }

    /** Of all registered blocks. Once the registries are frozen; takes a while, so not during a tick. */
    public static LightMaterials ofRegisteredBlocks() {
        char[] materials = new char[Block.BLOCK_STATE_REGISTRY.size()];
        Object2IntOpenHashMap<Material> numbers = new Object2IntOpenHashMap<>();
        numbers.defaultReturnValue(-1);
        List<Material> distinct = new ArrayList<>();
        FaceNumbers faces = new FaceNumbers();

        for (int id = 0; id < materials.length; id++) {
            Material properties = describe(Block.stateById(id), faces);
            int material = numbers.getInt(properties);
            if (material < 0) {
                material = distinct.size();
                if (material > Character.MAX_VALUE) {
                    throw new IllegalStateException("The registered blocks differ in more than "
                            + (Character.MAX_VALUE + 1) + " ways in how they let light through");
                }
                numbers.put(properties, material);
                distinct.add(properties);
            }
            materials[id] = (char) material;
        }
        return new LightMaterials(materials, distinct, faces.shapes.size(), faces.closedPairs());
    }

    private static Material describe(BlockState state, FaceNumbers faces) {
        List<Integer> sides = new ArrayList<>(DIRECTIONS.length);
        for (Direction direction : DIRECTIONS) {
            sides.add(faces.number(LightEngine.getOcclusionShape(state, direction), direction.getAxis()));
        }
        // A light level has four bits; a mod can declare anything.
        return new Material(Math.clamp(state.getLightEmission(), 0, MAX_LEVEL),
                Math.clamp(state.getLightDampening(), 0, MAX_LEVEL), List.copyOf(sides));
    }

    int of(BlockState state) {
        return this.materials[Block.getId(state)];
    }

    /** The level that it shines with, 0 to 15. */
    int emission(int material) {
        return this.emissions[material];
    }

    /** What indirect light loses on its way into the block, 1 to 15. */
    int loss(int material) {
        return Math.max(1, this.dampenings[material]);
    }

    /** Whether no light gets in and none comes out. */
    boolean isDark(int material) {
        return this.emissions[material] == 0 && this.dampenings[material] == MAX_LEVEL;
    }

    /**
     * Whether the sides of two neighbours stop light between them, each alone or both together.
     *
     * @param direction the {@link Direction#ordinal} from the one to the other
     */
    boolean occludes(int from, int to, int direction) {
        if (!this.shaped[from] && !this.shaped[to]) {
            return false;
        }

        int fromFace = this.faces[from * DIRECTIONS.length + direction];
        int toFace = this.faces[to * DIRECTIONS.length + (direction ^ 1)];
        return this.closed.get(fromFace * this.faceCount + toFace);
    }

    /** Numbers the different shapes of sides while the table is made. */
    private static final class FaceNumbers {
        private final Object2IntOpenHashMap<Face> numbers = new Object2IntOpenHashMap<>();
        private final List<VoxelShape> shapes = new ArrayList<>(List.of(Shapes.empty()));
        private final List<Direction.Axis> axes = new ArrayList<>(List.of(Direction.Axis.X));
        private final List<Double> areas = new ArrayList<>(List.of(0.0));

        private int number(VoxelShape shape, Direction.Axis axis) {
            if (shape.isEmpty()) {
                return OPEN_FACE;
            }

            Face face = new Face(axis, shape.toAabbs());
            int known = this.numbers.getInt(face);
            if (known != OPEN_FACE) {
                return known;
            }

            // It is as deep as the block, so its volume is the area of the side that it covers.
            double area = 0.0;
            for (AABB box : face.boxes()) {
                area += box.getXsize() * box.getYsize() * box.getZsize();
            }
            int number = this.shapes.size();
            this.numbers.put(face, number);
            this.shapes.add(shape);
            this.axes.add(axis);
            this.areas.add(area);
            return number;
        }

        private BitSet closedPairs() {
            int count = this.shapes.size();
            BitSet closed = new BitSet(Math.multiplyExact(count, count));
            for (int one = 0; one < count; one++) {
                for (int other = Math.max(one, 1); other < count; other++) {
                    boolean canMeet = one == OPEN_FACE || this.axes.get(one) == this.axes.get(other);
                    // Spares a large modpack's table most of the joins.
                    if (canMeet && this.areas.get(one) + this.areas.get(other) >= COVERED_AREA
                            && Shapes.faceShapeOccludes(this.shapes.get(one), this.shapes.get(other))) {
                        closed.set(one * count + other);
                        closed.set(other * count + one);
                    }
                }
            }
            return closed;
        }
    }
}
