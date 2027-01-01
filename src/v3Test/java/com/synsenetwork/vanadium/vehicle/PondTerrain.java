package com.synsenetwork.vanadium.vehicle;

import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.entity.vehicle.boat.AbstractBoat;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** The same blocks for a turn and for vanilla's own arithmetic: air where nothing was placed. */
final class PondTerrain implements TerrainView, BlockGetter {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** Of the real blocks, without the tags of any data pack. */
    static final BoatBlocks BLOCKS = BoatBlocks.ofRegisteredBlocks();

    /** An oak boat's. */
    static final BoatTraits TRAITS = new BoatTraits(1.375F, 0.5625F, 0.1875, 0.0F, 2);

    static final Rider COW = new Rider(new UUID(2, 1), true, false, 90.0F, 0.0);
    static final Rider PIG = new Rider(new UUID(2, 2), true, false, 270.0F, 0.0);

    /** Of {@link #pond}, whose floor is at y = 1. */
    static final double SURFACE = 1.0F + 8.0F / 9.0F;

    /** Where its buoyancy and its weight cancel out. */
    static final Vec3 AFLOAT = new Vec3(0.5, SURFACE - 0.65 * TRAITS.height(), 0.5);

    private static final int POND_RADIUS = 8;
    private static final int MIN_Y = -64;
    private static final int HEIGHT = 384;

    private final Map<SectionPos, TerrainSection> sections = new ConcurrentHashMap<>();

    /** Is not there, or null if everything is. */
    private volatile @Nullable SectionPos missing;

    /** One block of still water on stone. */
    static PondTerrain pond() {
        return new PondTerrain().fill(new BlockPos(-POND_RADIUS, 0, -POND_RADIUS),
                new BlockPos(POND_RADIUS, 0, POND_RADIUS), Blocks.STONE.defaultBlockState())
                .fill(new BlockPos(-POND_RADIUS, 1, -POND_RADIUS), new BlockPos(POND_RADIUS, 1, POND_RADIUS),
                        Blocks.WATER.defaultBlockState());
    }

    static VehicleTree tree(Vec3 position, Vec3 velocity, AbstractBoat.Status status, List<Rider> riders) {
        BoatPose pose = new BoatPose(position, velocity, 0.0F, 0.0F, false, false, 0.0, status, velocity.y);
        return VehicleTree.adopted(TRAITS, riders, pose, 0);
    }

    static VehicleTree afloat(Rider... riders) {
        return tree(AFLOAT, Vec3.ZERO, AbstractBoat.Status.IN_WATER, List.of(riders));
    }

    /** With nobody around, and no limit that a test would meet. */
    static VehicleInput input(Vec3 impulse) {
        return new VehicleInput(impulse, TRAITS.box(AFLOAT).inflate(32.0), List.of());
    }

    /** Returns itself. */
    PondTerrain fill(BlockPos from, BlockPos to, BlockState state) {
        CollisionShape shape = CollisionShape.of(state.getCollisionShape(EmptyBlockGetter.INSTANCE, BlockPos.ZERO));
        TerrainBlock block = new TerrainBlock(Block.getId(state), shape, ShapeDependence.NONE);
        for (BlockPos pos : BlockPos.betweenClosed(from, to)) {
            SectionPos section = SectionPos.of(pos);
            this.sections.put(section, this.at(section).withBlock(pos.getX(), pos.getY(), pos.getZ(), block));
        }
        return this;
    }

    /** Returns itself. */
    PondTerrain place(BlockPos pos, BlockState state) {
        return this.fill(pos, pos, state);
    }

    void takeAway(SectionPos section) {
        this.missing = section;
    }

    private TerrainSection at(SectionPos section) {
        TerrainSection placed = this.sections.get(section);
        return placed == null ? TerrainSection.air(section.x(), section.y(), section.z()) : placed;
    }

    @Override
    public @Nullable TerrainSection section(int sectionX, int sectionY, int sectionZ) {
        SectionPos section = SectionPos.of(sectionX, sectionY, sectionZ);
        return section.equals(this.missing) ? null : this.at(section);
    }

    @Override
    public @Nullable BlockEntity getBlockEntity(BlockPos pos) {
        return null;
    }

    @Override
    public BlockState getBlockState(BlockPos pos) {
        return Block.stateById(this.at(SectionPos.of(pos)).stateId(pos.getX(), pos.getY(), pos.getZ()));
    }

    @Override
    public FluidState getFluidState(BlockPos pos) {
        return this.getBlockState(pos).getFluidState();
    }

    @Override
    public int getHeight() {
        return HEIGHT;
    }

    @Override
    public int getMinY() {
        return MIN_Y;
    }
}
