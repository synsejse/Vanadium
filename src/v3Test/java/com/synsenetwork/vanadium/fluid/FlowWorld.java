package com.synsenetwork.vanadium.fluid;

import com.synsenetwork.vanadium.fluid.FlowRules.Spread;
import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.LiquidBlock;
import net.minecraft.world.level.block.LiquidBlockContainer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.FluidState;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A world of air for the tests of flows. The test's thread is the host and changes it; workers read its sections, each
 * of which is immutable. A change of a block schedules the fluids in it and beside it, as vanilla's liquid blocks do.
 */
final class FlowWorld implements FlowHost, TerrainView {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    static final int MIN_Y = -64;
    static final int MAX_Y = 319;

    /** Nothing here waits for it to go on. */
    static final long GAME_TIME = 1000;

    /** The real blocks. The tags aren't there, so these stand for what fluids wash away. */
    static final FluidMaterials MATERIALS = FluidMaterials.of(state -> state.isAir()
            || state.getBlock() instanceof LiquidBlock || state.is(Blocks.WALL_TORCH));

    /** Vanilla's in the Overworld. */
    static final FlowRules RULES = new FlowRules(MATERIALS, new Spread(1, 4, true), new Spread(2, 2, false));

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    /** Workers find nothing there. */
    private volatile @Nullable SectionPos uncaptured;

    /** The rest is the host's. */
    private FlowRules rules = RULES;
    private final Set<Long> frozenChunks = new HashSet<>();
    private final Map<BlockPos, Fluid> scheduled = new LinkedHashMap<>();
    private final List<BlockPos> ticked = new ArrayList<>();
    private boolean failTick;
    private int washedAway;

    void place(BlockPos pos, Block block) {
        this.place(pos, block.defaultBlockState());
    }

    void place(BlockPos pos, BlockState state) {
        SectionPos section = SectionPos.of(pos);
        this.sections.put(section, this.at(section).withBlock(pos.getX(), pos.getY(), pos.getZ(),
                new TerrainBlock(Block.getId(state), CollisionShape.EMPTY, ShapeDependence.NONE)));
        this.scheduleAt(pos);
        for (Direction direction : Direction.values()) {
            this.scheduleAt(pos.relative(direction));
        }
    }

    private void scheduleAt(BlockPos pos) {
        FluidState fluid = this.state(pos).getFluidState();
        if (!fluid.isEmpty()) {
            this.scheduled.put(pos.immutable(), fluid.getType());
        }
    }

    /** A trough of stone along x, one block wide and deep, whose first block inside is this one. */
    void buildChannel(BlockPos first, int length) {
        for (int x = -1; x <= length; x++) {
            for (int z = -1; z <= 1; z++) {
                this.place(first.offset(x, -1, z), Blocks.STONE);
                if (x < 0 || x == length || z != 0) {
                    this.place(first.offset(x, 0, z), Blocks.STONE);
                }
            }
        }
    }

    /** What is scheduled, which is nobody's then. */
    Map<BlockPos, Fluid> takeScheduled() {
        Map<BlockPos, Fluid> taken = new LinkedHashMap<>(this.scheduled);
        this.scheduled.clear();
        return taken;
    }

    boolean hasScheduled() {
        return !this.scheduled.isEmpty();
    }

    /** Flows that were left to Minecraft. Nothing happens there. */
    List<BlockPos> ticked() {
        return this.ticked;
    }

    int washedAway() {
        return this.washedAway;
    }

    void setRules(FlowRules rules) {
        this.rules = rules;
    }

    void hide(@Nullable SectionPos section) {
        this.uncaptured = section;
    }

    void stopTicking(ChunkPos chunk) {
        this.frozenChunks.add(chunk.pack());
    }

    BlockState get(BlockPos pos) {
        return pos.getY() < MIN_Y || pos.getY() > MAX_Y
                ? Blocks.VOID_AIR.defaultBlockState()
                : Block.stateById(this.at(SectionPos.of(pos)).stateId(pos.getX(), pos.getY(), pos.getZ()));
    }

    private TerrainSection at(SectionPos section) {
        TerrainSection placed = this.sections.get(section);
        return placed == null ? TerrainSection.air(section.x(), section.y(), section.z()) : placed;
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        SectionPos section = SectionPos.of(sectionX, sectionY, sectionZ);
        return section.equals(this.uncaptured) ? null : this.at(section);
    }

    @Override
    public FlowRules rules() {
        return this.rules;
    }

    @Override
    public void reloadMaterials() {
        throw new AssertionError("no test reloads tags");
    }

    @Override
    public BlockState state(BlockPos pos) {
        return this.get(pos);
    }

    @Override
    public void forgetChunks() {
    }

    @Override
    public boolean isTicking(long chunk) {
        return !this.frozenChunks.contains(chunk);
    }

    @Override
    public boolean isSurrounded(BlockPos pos) {
        return true;
    }

    @Override
    public void change(BlockPos pos, BlockState before, FluidState after) {
        this.place(pos, after.createLegacyBlock());
    }

    @Override
    public void spread(BlockPos pos, BlockState before, Direction direction, FluidState fluid) {
        if (before.getBlock() instanceof LiquidBlockContainer) {
            this.place(pos, before.setValue(BlockStateProperties.WATERLOGGED, true));
        } else if (direction == Direction.DOWN && before.is(Blocks.WATER)
                && fluid.createLegacyBlock().is(Blocks.LAVA)) {
            this.place(pos, Blocks.STONE);
        } else {
            if (!before.isAir()) {
                this.washedAway++;
            }
            this.place(pos, fluid.createLegacyBlock());
        }
    }

    void failNextTick() {
        this.failTick = true;
    }

    @Override
    public void tick(BlockPos pos, Fluid type) {
        if (this.failTick) {
            this.failTick = false;
            throw new IllegalStateException("failed fluid tick");
        }
        this.ticked.add(pos);
    }

    @Override
    public long gameTime() {
        return GAME_TIME;
    }

    @Override
    public void connect(@Nullable FluidTurns flows) {
    }

    @Override
    public void schedule(BlockPos pos, Fluid type) {
        this.scheduled.put(pos, type);
    }
}
