package com.synsenetwork.vanadium.gateway;

import com.synsenetwork.vanadium.mixin.world.level.block.entity.TheEndGatewayAccessor;
import com.synsenetwork.vanadium.travel.ChunkLoad;
import com.synsenetwork.vanadium.travel.LiveChunkLoad;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.worldgen.features.EndFeatures;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.TheEndGatewayBlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.feature.EndGatewayFeature;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.Objects;

/**
 * A gateway of a live level. Builds its exit as vanilla does ({@code TheEndGatewayBlockEntity.getPortalPosition}), from
 * chunks that are loaded already. Never loads one while the server waits. Server thread.
 *
 * @param pos of the gateway
 */
record LiveGatewayHost(ServerLevel level, BlockPos pos) implements GatewayHost {
    /** Vanilla's height of a new island, in blocks. */
    private static final double ISLAND_HEIGHT = 75;

    /** How far from the ground vanilla looks for the tallest block, in blocks along x and z. */
    private static final int TALLEST_DISTANCE = 16;

    /** Of the exit above the tallest block, in blocks. */
    private static final int EXIT_HEIGHT = 10;

    /** Null if it has been removed, or if its chunk isn't loaded. */
    @Nullable TheEndGatewayBlockEntity gateway() {
        LevelChunk chunk = this.chunkAt(this.pos.getX(), this.pos.getZ());
        return chunk != null && chunk.getBlockState(this.pos).is(Blocks.END_GATEWAY)
                && chunk.getBlockEntity(this.pos, LevelChunk.EntityCreationType.IMMEDIATE)
                        instanceof TheEndGatewayBlockEntity gateway ? gateway : null;
    }

    private @Nullable LevelChunk chunkAt(int blockX, int blockZ) {
        return this.level.getChunkSource().getChunkNow(SectionPos.blockToSectionCoord(blockX),
                SectionPos.blockToSectionCoord(blockZ));
    }

    private LevelChunk loadedChunkAt(int blockX, int blockZ) {
        return Objects.requireNonNull(this.chunkAt(blockX, blockZ), "a chunk for the exit isn't loaded");
    }

    private TheEndGatewayBlockEntity presentGateway() {
        return Objects.requireNonNull(this.gateway(), "the gateway is gone");
    }

    @Override
    public @Nullable BlockPos exit() {
        return ((TheEndGatewayAccessor) this.presentGateway()).vanadium$exit();
    }

    @Override
    public ChunkLoad load(ChunkPos center, int radius) {
        return new LiveChunkLoad(this.level.getChunkSource(), center, radius, ChunkStatus.FULL,
                ChunkPos.rangeClosed(center, radius).toList());
    }

    @Override
    public boolean isEmpty(ChunkPos chunk) {
        return this.loadedChunkAt(chunk.getMinBlockX(), chunk.getMinBlockZ()).getHighestFilledSectionIndex() == -1;
    }

    @Override
    public void createExit(Vec3 place) {
        TheEndGatewayBlockEntity gateway = this.presentGateway();
        ChunkPos chunk = new ChunkPos(SectionPos.posToSectionCoord(place.x), SectionPos.posToSectionCoord(place.z));
        BlockPos ground = TheEndGatewayAccessor.vanadium$findGround(
                this.loadedChunkAt(chunk.getMinBlockX(), chunk.getMinBlockZ()));
        if (ground == null) {
            ground = BlockPos.containing(place.x + 0.5, ISLAND_HEIGHT, place.z + 0.5);
            this.buildIsland(ground);
        }

        BlockPos exit = this.tallestBlock(ground).above(EXIT_HEIGHT);
        EndGatewayFeature.knownExit(this.pos, false).place(this.level, this.level.getChunkSource().getGenerator(),
                RandomSource.create(), exit);
        gateway.setExitPosition(exit, ((TheEndGatewayAccessor) gateway).vanadium$isExact());
    }

    private void buildIsland(BlockPos top) {
        this.level.registryAccess().lookup(Registries.FEATURE)
                .flatMap(features -> features.get(EndFeatures.END_ISLAND))
                .ifPresent(island -> island.value().place(this.level, this.level.getChunkSource().getGenerator(),
                        RandomSource.create(top.asLong()), top));
    }

    /**
     * Vanilla's result, or {@code around} if there is none. Vanilla begins each of the 1089 columns at the top of the
     * level, and most are empty here.
     */
    private BlockPos tallestBlock(BlockPos around) {
        BlockPos tallest = null;
        int tallestY = this.level.getMinY();
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        for (int dx = -TALLEST_DISTANCE; dx <= TALLEST_DISTANCE; dx++) {
            for (int dz = -TALLEST_DISTANCE; dz <= TALLEST_DISTANCE; dz++) {
                int x = around.getX() + dx;
                int z = around.getZ() + dz;
                LevelChunk chunk = this.loadedChunkAt(x, z);
                for (int y = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z); y > tallestY; y--) {
                    pos.set(x, y, z);
                    if (chunk.getBlockState(pos).isCollisionShapeFullBlock(chunk, pos)) {
                        tallest = pos.immutable();
                        tallestY = y;
                        break;
                    }
                }
            }
        }
        return tallest == null ? around.immutable() : tallest;
    }
}
