package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.fluid.FlowRules.Spread;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import it.unimi.dsi.fastutil.ints.IntArrayList;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;

/**
 * Does on captured terrain what vanilla's {@code FlowingFluid.tick} does: finds the new level of a flow and the blocks
 * that it spreads to, with the same answers. The flows of one section run one after the other, and each sees the
 * changes of those before it in {@link #edited}, which nobody else does.
 *
 * <p>Its work is bounded: a flow looks at most {@value #REACH} blocks far to the sides, two down and one up. Where
 * vanilla follows every way to a hole, this looks at each block once per side that the fluid could go to. For one turn,
 * on its worker.
 */
final class FlowSolver {
    /** Vanilla's for water. */
    static final int MAX_SLOPE_DISTANCE = 4;

    private static final int REACH = MAX_SLOPE_DISTANCE + 1;
    private static final int REACH_DOWN = 2;
    private static final int REACH_UP = 1;

    /** The blocks around a flow, which the tables below have by cell: layers of rows along x. */
    private static final int ROW = 2 * REACH + 1;
    private static final int LAYER = ROW * ROW;
    private static final int CELLS = LAYER * (REACH_DOWN + 1 + REACH_UP);
    private static final int ORIGIN = REACH_DOWN * LAYER + REACH * ROW + REACH;

    /** From a cell to the next one, by {@link Direction#ordinal}. The sides come last, and opposites in pairs. */
    private static final int[] STEPS = {-LAYER, LAYER, -ROW, ROW, -1, 1};
    private static final int DOWN = Direction.DOWN.ordinal();
    private static final int UP = Direction.UP.ordinal();
    private static final int FIRST_SIDE = Direction.NORTH.ordinal();

    /** Vanilla's distance where there is no way down. */
    private static final int NO_HOLE = 1000;

    /** Lava that is at least this high gives way to water: vanilla's 0.44444445 blocks. */
    private static final int MIN_REPLACED_LAVA = 4;
    private static final int MIN_CONVERTING_SOURCES = 2;
    private static final int MIN_SOURCES_TO_SPREAD_OVER_A_FALL = 3;
    private static final int FALLING_SPREAD = 7;

    /** {@link #REACH} gets at most into the next section on each side. */
    private static final int SECTIONS_PER_AXIS = 3;
    private static final int SECTIONS = SECTIONS_PER_AXIS * SECTIONS_PER_AXIS * SECTIONS_PER_AXIS;

    private static final int NOT_EDITED = -1;

    private final Flow[] flows;
    private final FlowRules rules;
    private final FluidMaterials materials;
    private final TerrainView terrain;
    private final int minY;
    private final int maxY;

    /** The section of the flows. */
    private final int sectionX;
    private final int sectionY;
    private final int sectionZ;

    /** Null for what nobody has asked for yet or what is missing. */
    private final @Nullable TerrainSection[] sections = new TerrainSection[SECTIONS];
    private final boolean[] asked = new boolean[SECTIONS];

    /** What the flows of this turn have changed: block state ids by packed block position. */
    private final Long2IntOpenHashMap edited = new Long2IntOpenHashMap();

    /** Of the current flow. */
    private int originX;
    private int originY;
    private int originZ;

    /** {@link FluidMaterials#WATER} or {@link FluidMaterials#LAVA}, which also stands for flowing water or lava. */
    private int kind;
    private Spread spread;

    /** Block state ids by cell, for those whose stamp is {@link #flowStamp}. */
    private final int[] states = new int[CELLS];
    private final int[] stateStamps = new int[CELLS];
    private int flowStamp;

    /** The cells that a search for a hole has got to, those whose stamp is {@link #searchStamp}. */
    private final int[] searchStamps = new int[CELLS];
    private final int[] queue = new int[LAYER];
    private int searchStamp;

    /** For each side the fluid that goes there, or 0. */
    private final int[] spreads = new int[STEPS.length];

    /** A section wasn't there. */
    private boolean missing;
    /** The flow depends on a block that is {@link FluidMaterials#UNCERTAIN}. */
    private boolean uncertain;
    /** The flow changes a block in a way that only Minecraft knows, so that no other flow can follow. */
    private boolean unpredictable;

    /** What {@link SolvedFlows} is made of. */
    private final LongArrayList readPositions = new LongArrayList();
    private final IntArrayList readStates = new IntArrayList();
    private final LongArrayList editPositions = new LongArrayList();
    private final IntArrayList editStates = new IntArrayList();
    private final IntArrayList edits = new IntArrayList();

    /**
     * @param flows at least one, and all in one section
     * @param minY  the lowest block of the world
     * @param maxY  the highest block of the world
     */
    FlowSolver(Flow[] flows, FlowRules rules, TerrainView terrain, int minY, int maxY) {
        this.flows = flows;
        this.rules = rules;
        this.materials = rules.materials();
        this.spread = rules.water();
        this.terrain = terrain;
        this.minY = minY;
        this.maxY = maxY;

        long first = flows[0].position();
        this.sectionX = SectionPos.blockToSectionCoord(BlockPos.getX(first));
        this.sectionY = SectionPos.blockToSectionCoord(BlockPos.getY(first));
        this.sectionZ = SectionPos.blockToSectionCoord(BlockPos.getZ(first));
        this.edited.defaultReturnValue(NOT_EDITED);
    }

    /**
     * Solves the flows in their order. Returns null if terrain was missing. Then the view has been asked for what is
     * known to be missing.
     */
    @Nullable SolvedFlows solve() {
        int[] readEnds = new int[this.flows.length];
        int[] editEnds = new int[this.flows.length];
        int count = 0;
        while (count < this.flows.length && !this.unpredictable) {
            this.flow(this.flows[count]);
            if (this.uncertain) {
                break;
            }
            readEnds[count] = this.readPositions.size();
            editEnds[count] = this.edits.size();
            count++;
        }
        if (this.missing) {
            return null;
        }
        return new SolvedFlows(count, this.uncertain, readEnds, this.readPositions.toLongArray(),
                this.readStates.toIntArray(), editEnds, this.editPositions.toLongArray(),
                this.editStates.toIntArray(), this.edits.toIntArray());
    }

    private void flow(Flow flow) {
        this.originX = BlockPos.getX(flow.position());
        this.originY = BlockPos.getY(flow.position());
        this.originZ = BlockPos.getZ(flow.position());
        this.flowStamp++;

        int type = FluidMaterials.kindOf(flow.type());
        this.kind = type & (FluidMaterials.WATER | FluidMaterials.LAVA);
        this.spread = this.kind == FluidMaterials.WATER ? this.rules.water() : this.rules.lava();
        int fluid = this.traits(ORIGIN) & FluidMaterials.FLUID;
        if ((fluid & (FluidMaterials.WATER | FluidMaterials.LAVA | FluidMaterials.SOURCE)) != type) {
            return;
        }

        if ((fluid & FluidMaterials.SOURCE) == 0) {
            int fed = this.fluidAt(ORIGIN);
            if (fed != fluid) {
                this.edit(ORIGIN, fed, SolvedFlows.OWN);
                fluid = fed;
            }
            if (fluid == 0) {
                return;
            }
        }
        this.spread(fluid);
    }

    /** Vanilla's {@code spread}. */
    private void spread(int fluid) {
        int below = ORIGIN + STEPS[DOWN];
        if (this.canEnter(ORIGIN, below, DOWN)) {
            int falling = this.fluidAt(below);
            if (falling != 0 && this.givesWay(below, DOWN) && FluidMaterials.takes(this.traits(below), falling)) {
                // Vanilla does nothing below the world either, and goes on as if it had.
                if (this.originY > this.minY) {
                    this.edit(below, falling, DOWN);
                }
                if (this.countSources() >= MIN_SOURCES_TO_SPREAD_OVER_A_FALL) {
                    this.spreadToSides(fluid);
                }
                return;
            }
        }

        if ((fluid & FluidMaterials.SOURCE) != 0 || !this.isHole(ORIGIN)) {
            this.spreadToSides(fluid);
        }
    }

    private int countSources() {
        int sources = 0;
        for (int side = FIRST_SIDE; side < STEPS.length; side++) {
            if (this.isSource(this.traits(ORIGIN + STEPS[side]))) {
                sources++;
            }
        }
        return sources;
    }

    /** Vanilla's {@code spreadToSides} and {@code getSpread}: to all sides from which the way to a hole is shortest. */
    private void spreadToSides(int fluid) {
        int left = (fluid & FluidMaterials.FALLING) != 0
                ? FALLING_SPREAD
                : (fluid & FluidMaterials.AMOUNT) - this.spread.dropOff();
        if (left <= 0) {
            return;
        }

        int shortest = NO_HOLE;
        Arrays.fill(this.spreads, 0);
        for (int side = FIRST_SIDE; side < STEPS.length; side++) {
            int beside = ORIGIN + STEPS[side];
            if (!this.canEnter(ORIGIN, beside, side)) {
                continue;
            }
            int entering = this.fluidAt(beside);
            if (entering == 0 || !FluidMaterials.takes(this.traits(beside), entering)) {
                continue;
            }

            int distance = this.distanceToHole(beside, side, Math.min(this.spread.slopeDistance(), shortest));
            if (distance > shortest) {
                continue;
            }
            if (distance < shortest) {
                Arrays.fill(this.spreads, 0);
                shortest = distance;
            }
            if (this.givesWay(beside, side)) {
                this.spreads[side] = entering;
            }
        }

        for (int side = FIRST_SIDE; side < STEPS.length; side++) {
            if (this.spreads[side] != 0) {
                this.edit(ORIGIN + STEPS[side], this.spreads[side], side);
            }
        }
    }

    /**
     * How many steps it takes from a block beside the flow to one that the fluid falls from, or {@link #NO_HOLE}.
     *
     * @param side        from the flow to the block. The first step doesn't go back, as in vanilla
     * @param maxDistance further ones don't matter
     */
    private int distanceToHole(int start, int side, int maxDistance) {
        if (this.isHole(start)) {
            return 0;
        }

        this.searchStamp++;
        this.searchStamps[start] = this.searchStamp;
        this.queue[0] = start;
        int next = 0;
        int end = 1;
        for (int distance = 1; distance <= maxDistance; distance++) {
            int stepEnd = end;
            while (next < stepEnd) {
                int cell = this.queue[next++];
                for (int direction = FIRST_SIDE; direction < STEPS.length; direction++) {
                    int beside = cell + STEPS[direction];
                    if (this.searchStamps[beside] == this.searchStamp || cell == start && direction == (side ^ 1)
                            || !this.canEnter(cell, beside, direction)
                            || !FluidMaterials.takes(this.traits(beside), this.kind)) {
                        continue;
                    }
                    if (this.isHole(beside)) {
                        return distance;
                    }
                    this.searchStamps[beside] = this.searchStamp;
                    this.queue[end++] = beside;
                }
            }
        }
        return NO_HOLE;
    }

    /** Vanilla's {@code getNewLiquid}: the fluid that a block gets from those around it, or 0. */
    private int fluidAt(int cell) {
        int highest = 0;
        int sources = 0;
        for (int side = FIRST_SIDE; side < STEPS.length; side++) {
            int beside = cell + STEPS[side];
            int traits = this.traits(beside);
            if ((traits & this.kind) != 0 && this.isOpen(cell, beside, side)) {
                if ((traits & FluidMaterials.SOURCE) != 0) {
                    sources++;
                }
                highest = Math.max(highest, traits & FluidMaterials.AMOUNT);
            }
        }

        if (sources >= MIN_CONVERTING_SOURCES && this.spread.makesSources()) {
            int below = this.traits(cell + STEPS[DOWN]);
            if ((below & FluidMaterials.SOLID) != 0 || this.isSource(below)) {
                return this.kind | FluidMaterials.SOURCE | FluidMaterials.FULL_AMOUNT;
            }
        }

        int above = cell + STEPS[UP];
        if ((this.traits(above) & this.kind) != 0 && this.isOpen(cell, above, UP)) {
            return this.kind | FluidMaterials.FALLING | FluidMaterials.FULL_AMOUNT;
        }
        int amount = highest - this.spread.dropOff();
        return amount <= 0 ? 0 : this.kind | amount;
    }

    private boolean isSource(int traits) {
        return (traits & this.kind) != 0 && (traits & FluidMaterials.SOURCE) != 0;
    }

    /** Vanilla's {@code canMaybePassThrough}. */
    private boolean canEnter(int from, int to, int direction) {
        int traits = this.traits(to);
        return (traits & FluidMaterials.HOLDS_FLUID) != 0 && !this.isSource(traits)
                && this.isOpen(from, to, direction);
    }

    private boolean isOpen(int from, int to, int direction) {
        return !this.materials.areClosed(this.state(from), this.state(to), direction);
    }

    /** Vanilla's {@code isWaterHole}: whether the fluid falls from this block into the one below. */
    private boolean isHole(int cell) {
        int below = cell + STEPS[DOWN];
        int traits = this.traits(below);
        boolean hasRoom = (traits & this.kind) != 0
                || (traits & FluidMaterials.HOLDS_FLUID) != 0 && FluidMaterials.takes(traits, this.kind);
        return hasRoom && this.isOpen(cell, below, DOWN);
    }

    /** Vanilla's {@code canBeReplacedWith} of what is in the block already. */
    private boolean givesWay(int cell, int direction) {
        int traits = this.traits(cell);
        if ((traits & FluidMaterials.WATER) != 0) {
            return direction == DOWN && this.kind == FluidMaterials.LAVA;
        }
        if ((traits & FluidMaterials.LAVA) != 0) {
            return this.kind == FluidMaterials.WATER && ((traits & FluidMaterials.AMOUNT) >= MIN_REPLACED_LAVA
                    || (this.traits(cell + STEPS[UP]) & FluidMaterials.LAVA) != 0);
        }
        return true;
    }

    /** @param direction from the flow to the block, or {@link SolvedFlows#OWN} */
    private void edit(int cell, int fluid, int direction) {
        int before = this.state(cell);
        long position = this.position(cell);
        this.editPositions.add(position);
        this.editStates.add(before);
        this.edits.add(fluid | direction << SolvedFlows.DIRECTION_SHIFT);

        int traits = this.materials.traits(before);
        boolean turnsToStone = direction == DOWN && this.kind == FluidMaterials.LAVA
                && (traits & FluidMaterials.WATER) != 0;
        if (direction != SolvedFlows.OWN && ((traits & FluidMaterials.CONTAINER) != 0 || turnsToStone)) {
            this.unpredictable = true;
            return;
        }
        this.states[cell] = this.materials.blockOf(fluid);
        this.edited.put(position, this.states[cell]);
    }

    private int traits(int cell) {
        int traits = this.materials.traits(this.state(cell));
        this.uncertain |= (traits & FluidMaterials.UNCERTAIN) != 0;
        return traits;
    }

    /** The block state id at a cell. The result depends on it from the first time on that the flow asks. */
    private int state(int cell) {
        if (this.stateStamps[cell] == this.flowStamp) {
            return this.states[cell];
        }

        long position = this.position(cell);
        int state = this.edited.get(position);
        if (state == NOT_EDITED) {
            state = this.captured(position);
        }
        this.states[cell] = state;
        this.stateStamps[cell] = this.flowStamp;
        this.readPositions.add(position);
        this.readStates.add(state);
        return state;
    }

    private long position(int cell) {
        return BlockPos.asLong(this.originX + cell % ROW - REACH, this.originY + cell / LAYER - REACH_DOWN,
                this.originZ + cell / ROW % ROW - REACH);
    }

    /** Takes missing terrain for a wall, so that the search goes on and asks for what else is missing. */
    private int captured(long position) {
        int blockX = BlockPos.getX(position);
        int blockY = BlockPos.getY(position);
        int blockZ = BlockPos.getZ(position);
        if (blockY < this.minY || blockY > this.maxY) {
            return this.materials.voidAir();
        }

        int x = SectionPos.blockToSectionCoord(blockX);
        int y = SectionPos.blockToSectionCoord(blockY);
        int z = SectionPos.blockToSectionCoord(blockZ);
        int index = ((x - this.sectionX + 1) * SECTIONS_PER_AXIS + y - this.sectionY + 1) * SECTIONS_PER_AXIS
                + z - this.sectionZ + 1;
        if (!this.asked[index]) {
            this.asked[index] = true;
            this.sections[index] = this.terrain.section(x, y, z);
        }
        TerrainSection section = this.sections[index];
        if (section == null) {
            this.missing = true;
            return this.materials.bedrock();
        }
        return section.stateId(blockX, blockY, blockZ);
    }
}
