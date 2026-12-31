package com.synsenetwork.vanadium.featurebench;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.chunk.ChunkPacketPreparation;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Counting mobs for the spawn caps, and serializing the chunks that players are sent, in parallel and serially. */
final class SpawnPacketBench {
    /** The chunks that count for the caps: 17 × 17, as many as one player opens. */
    private static final int SPAWNING_CHUNKS = 289;
    private static final int MOST_MOBS = 8192;
    private static final int MOST_CHUNKS = 32;

    private static final List<Block> PALETTE = List.of(Blocks.STONE, Blocks.DIRT, Blocks.GRANITE, Blocks.DIORITE,
            Blocks.ANDESITE, Blocks.COBBLESTONE, Blocks.SANDSTONE, Blocks.GLASS, Blocks.OAK_PLANKS, Blocks.BRICKS,
            Blocks.GOLD_BLOCK, Blocks.IRON_BLOCK, Blocks.DIAMOND_BLOCK, Blocks.EMERALD_BLOCK, Blocks.LAPIS_BLOCK,
            Blocks.COAL_BLOCK);

    private final ServerLevel level;
    private final TickScheduler scheduler;
    private final Measurements measurements;

    SpawnPacketBench(ServerLevel level, TickScheduler scheduler, Measurements measurements) {
        this.level = level;
        this.scheduler = scheduler;
        this.measurements = measurements;
    }

    void spawning() throws IOException {
        ChunkMap map = this.level.getChunkSource().chunkMap;
        LevelChunk chunk = this.level.getChunkAt(new BlockPos(0, 100, 0));
        NaturalSpawner.ChunkGetter chunks = (_, consumer) -> consumer.accept(chunk);
        List<Entity> mobs = this.mobs();
        for (int count : new int[]{256, 2048, MOST_MOBS}) {
            List<Entity> counted = mobs.subList(0, count);
            this.measurements.compare("spawn-count-" + count, on -> Vanadium.config().parallelSpawning = on, () -> {
                LocalMobCapCalculator caps = new LocalMobCapCalculator(map);
                // Off is the serial count the stage falls back to (SpawnCounts.prepare).
                this.measurements.keep(Vanadium.config().parallelSpawning
                        ? SpawnPreparation.count(this.scheduler, SPAWNING_CHUNKS, this.level, counted, chunks, caps,
                                () -> new LocalMobCapCalculator(map))
                        : SpawnPreparation.createState(SPAWNING_CHUNKS, this.level, counted, chunks, caps));
            });
        }
    }

    /** Pigs and zombies in one chunk, a third of which don't count for the caps. */
    private List<Entity> mobs() {
        List<Entity> mobs = new ArrayList<>(MOST_MOBS);
        for (int i = 0; i < MOST_MOBS; i++) {
            Mob mob = i % 2 == 0 ? new Pig(EntityTypes.PIG, this.level) : new Zombie(EntityTypes.ZOMBIE, this.level);
            mob.setPos(i % 16, 100, i / 16 % 16);
            if (i % 3 == 0) {
                mob.setPersistenceRequired();
            }
            mobs.add(mob);
        }
        return mobs;
    }

    void packets() throws IOException {
        List<LevelChunk> chunks = new ArrayList<>();
        for (int x = 0; x < MOST_CHUNKS; x++) {
            this.level.setChunkForced(x, 0, true);
            chunks.add(this.level.getChunk(x, 0));
        }
        try {
            this.comparePackets(chunks, "flat");
            fillWithPalette(chunks);
            this.comparePackets(chunks, "palette");
        } finally {
            for (LevelChunk chunk : chunks) {
                this.level.setChunkForced(chunk.getPos().x(), chunk.getPos().z(), false);
            }
        }
    }

    /** @param content what the chunks consist of, for the case's name */
    private void comparePackets(List<LevelChunk> chunks, String content) throws IOException {
        for (int size : new int[]{8, MOST_CHUNKS}) {
            List<LevelChunk> batch = chunks.subList(0, size);
            this.measurements.compare("chunk-packets-" + size + "-" + content,
                    on -> Vanadium.config().parallelChunkPackets = on, () -> {
                if (!Vanadium.config().parallelChunkPackets) {
                    this.serialize(batch);
                    return;
                }

                try (ChunkPacketPreparation preparation = new ChunkPacketPreparation()) {
                    preparation.prepare(this.scheduler, batch);
                    this.serialize(batch);
                }
            });
        }
    }

    private void serialize(List<LevelChunk> batch) {
        for (LevelChunk chunk : batch) {
            this.measurements.keep(new ClientboundLevelChunkPacketData(chunk));
        }
    }

    /** Eight dense palette sections per chunk. The edits are outside all measurements. */
    private static void fillWithPalette(List<LevelChunk> chunks) {
        for (LevelChunk chunk : chunks) {
            for (int i = 4; i < 12; i++) {
                LevelChunkSection section = chunk.getSections()[i];
                for (int pos = 0; pos < 4096; pos++) {
                    BlockState state = PALETTE.get((pos * 13 + (pos >> 4)) & 15).defaultBlockState();
                    section.setBlockState(pos & 15, pos >> 8, (pos >> 4) & 15, state);
                }
            }
        }
    }
}
