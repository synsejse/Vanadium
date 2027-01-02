package com.synsenetwork.vanadium.drop;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** A floor whose top is at y = 1, and air. As in a level, a section is one object until a block in it changes. */
public final class DropTerrain implements TerrainView {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Of the real blocks, without the tags of any data pack. */
    public static final DropBlocks BLOCKS = DropBlocks.ofRegisteredBlocks();

    static final DropSize SIZE = new DropSize(0.25F, 0.25F);

    /** On the floor, in the middle of a block. */
    public static final Vec3 LYING = new Vec3(0.5, 1.0, 0.5);

    private static final int FLOOR_RADIUS = 8;

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    /** Is not there, or null if everything is. */
    private volatile @Nullable SectionPos missing;

    public static DropTerrain floorOf(Block block) {
        DropTerrain terrain = new DropTerrain();
        for (BlockPos pos : BlockPos.betweenClosed(-FLOOR_RADIUS, 0, -FLOOR_RADIUS, FLOOR_RADIUS, 0, FLOOR_RADIUS)) {
            terrain.place(pos, block.defaultBlockState());
        }
        return terrain;
    }

    public static DropTerrain stone() {
        return floorOf(Blocks.STONE);
    }

    /** An item that vanilla has ticked so far, with the first turn in slot 1. */
    static DropState drop(Vec3 position, Vec3 velocity, boolean onGround, DropTimers timers) {
        return DropState.adopted(SIZE, new DropPose(position, velocity, onGround, false, 0.0), timers, 0, 0);
    }

    /** With no limit that a test would meet. */
    static DropRange rangeAround(Vec3 position) {
        return new DropRange(SIZE.box(position).inflate(32.0));
    }

    public void place(BlockPos pos, BlockState state) {
        CollisionShape shape = CollisionShape.of(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        TerrainBlock block = new TerrainBlock(Block.getId(state), shape, ShapeDependence.NONE);
        SectionPos section = SectionPos.of(pos);
        this.sections.put(section, this.at(section).withBlock(pos.getX(), pos.getY(), pos.getZ(), block));
    }

    public void takeAway(SectionPos section) {
        this.missing = section;
    }

    private TerrainSection at(SectionPos section) {
        return this.sections.computeIfAbsent(section, pos -> TerrainSection.air(pos.x(), pos.y(), pos.z()));
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        SectionPos section = SectionPos.of(sectionX, sectionY, sectionZ);
        return section.equals(this.missing) ? null : this.at(section);
    }
}
