package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.damagesource.DamageSources;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

import static com.synsenetwork.vanadium.live.Checks.check;

/** The ring of arenas, the cow pen and the observer, in chunks that stay force-loaded for the whole run. */
final class Arenas implements AutoCloseable {
    /** Arena 0 belongs to the arm; 1..11 are measured. */
    private static final int COUNT = 12;

    /** Ring radius around the observer and the witness pig's distance beyond each creeper, in blocks. */
    private static final int RING = 32;
    private static final int WITNESS = 5;

    /** Half-width of the cow pen around the observer. */
    private static final int PEN = 12;

    private final ServerLevel level;

    /** The middle of the ring, just above the ground. */
    private final BlockPos centre;
    private final List<Arena> arenas = new ArrayList<>();
    private final TestPlayer observer;

    /** @param cows how many live in the pen */
    Arenas(ServerLevel level, int cows) {
        this.level = level;
        int ground = level.getChunk(0, 0).getHeight(Heightmap.Types.MOTION_BLOCKING, 8, 8) + 1;
        this.centre = new BlockPos(8, ground, 8);
        this.loadChunks();
        this.warmDamage();
        for (int i = 0; i < COUNT; i++) {
            this.arenas.add(new Arena(i, this.spawnStill(EntityTypes.CREEPER, this.onRay(i, RING)),
                    this.spawnStill(EntityTypes.PIG, this.onRay(i, RING + WITNESS))));
        }

        this.buildPen();
        this.spawnCows(cows);
        this.observer = TestPlayer.joinAnswering(level, "ColdObserver",
                new Vec3(this.centre.getX() + 0.5, this.centre.getY() + 3, this.centre.getZ() + 0.5));
        this.observer.player().setGameMode(GameType.CREATIVE);
    }

    private void loadChunks() {
        int reach = RING + WITNESS + 8;
        ChunkPos from = ChunkPos.containing(this.centre.offset(-reach, 0, -reach));
        ChunkPos to = ChunkPos.containing(this.centre.offset(reach, 0, reach));
        for (int x = from.x(); x <= to.x(); x++) {
            for (int z = from.z(); z <= to.z(); z++) {
                this.level.setChunkForced(x, z, true);
                this.level.getChunk(x, z);
            }
        }
    }

    /** Entity damage is warm in every arm (the first blast should not also be the JVM's first hurt). */
    private void warmDamage() {
        Pig pig = this.spawnStill(EntityTypes.PIG, this.centre.offset(2, 0, 2));
        DamageSources sources = this.level.damageSources();
        pig.hurtServer(this.level, sources.explosion(null, null), 1);
        pig.hurtServer(this.level, sources.generic(), 1);
        pig.discard();
    }

    /** The place so many blocks from the middle in the direction of an arena. */
    private BlockPos onRay(int arena, int distance) {
        double angle = 2 * Math.PI * arena / COUNT;
        return this.centre.offset((int) Math.round(distance * Math.cos(angle)), 0,
                (int) Math.round(distance * Math.sin(angle)));
    }

    private void buildPen() {
        List<BlockPos> fence = new ArrayList<>();
        for (int dx = -PEN; dx <= PEN; dx++) {
            for (int dz = -PEN; dz <= PEN; dz++) {
                if (Math.abs(dx) == PEN || Math.abs(dz) == PEN) {
                    fence.add(this.centre.offset(dx, 0, dz));
                }
            }
        }
        for (BlockPos pos : fence) {
            this.level.setBlock(pos, Blocks.OAK_FENCE.defaultBlockState(), Block.UPDATE_ALL);
        }
        for (BlockPos pos : fence) {
            this.level.setBlock(pos, Block.updateFromNeighbourShapes(this.level.getBlockState(pos), this.level, pos),
                    Block.UPDATE_ALL);
        }

        // The observer stands on a pillar in the pen's middle, above the cows, within packet range of every blast.
        for (int dy = 0; dy < 3; dy++) {
            this.level.setBlock(this.centre.above(dy), Blocks.STONE.defaultBlockState(), Block.UPDATE_ALL);
        }
    }

    private void spawnCows(int count) {
        int placed = 0;
        int reach = PEN - 2;
        for (int dx = -reach; dx <= reach && placed < count; dx++) {
            for (int dz = -reach; dz <= reach && placed < count; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }

                this.spawn(EntityTypes.COW, this.centre.offset(dx, 0, dz));
                placed++;
            }
        }
        check(placed == count, "the pen holds at most " + placed + " cows, not " + count);
    }

    /** A mob that stays where it is. */
    private <T extends Mob> T spawnStill(EntityType<T> type, BlockPos pos) {
        T mob = this.spawn(type, pos);
        mob.setNoAi(true);
        return mob;
    }

    private <T extends Mob> T spawn(EntityType<T> type, BlockPos pos) {
        T mob = type.spawn(this.level, pos, EntitySpawnReason.COMMAND);
        check(mob != null, "could not spawn " + type + " at " + pos);
        mob.setPersistenceRequired();
        return mob;
    }

    Arena get(int index) {
        return this.arenas.get(index);
    }

    /** Whether the entity is one of the creepers, which are the only ones that may explode. */
    boolean hasCreeper(@Nullable Entity entity) {
        return this.arenas.stream().anyMatch(arena -> arena.creeper() == entity);
    }

    /** Whether the observer's client has loaded and every creeper and witness ticks. */
    boolean areReady() {
        return this.observer.player().connection.hasClientLoaded() && this.arenas.stream().allMatch(arena ->
                this.level.isPositionEntityTicking(arena.creeper().blockPosition())
                        && this.level.isPositionEntityTicking(arena.witness().blockPosition()));
    }

    /** The observer leaves. */
    @Override
    public void close() {
        this.observer.close();
    }
}
