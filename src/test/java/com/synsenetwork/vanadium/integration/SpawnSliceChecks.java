package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.spawning.ParallelSpawnCount;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

import static com.synsenetwork.vanadium.integration.Fixtures.player;
import static com.synsenetwork.vanadium.live.Checks.check;

/** Mobs counted in slices add up to vanilla's count of all of them, for inputs of every size and kind. */
final class SpawnSliceChecks {
    private static final int MOBS = 2048;

    /** Spawnable chunks, for the caps: as many as around one player. */
    private static final int CHUNK_COUNT = 289;

    /** Entities that can be read only once, as another mod's iterable may be. */
    private static final class SinglePass implements Iterable<Entity> {
        private final Iterable<Entity> entities;
        private boolean isRead;

        SinglePass(Iterable<Entity> entities) {
            this.entities = entities;
        }

        @Override
        public Iterator<Entity> iterator() {
            check(!this.isRead, "unsized input iterated twice");
            this.isRead = true;
            return this.entities.iterator();
        }
    }

    private final ServerLevel level;
    private final TickScheduler scheduler = LiveServer.vanadium().scheduler();

    /** Whichever chunk is asked for, it is the one at the origin. */
    private final NaturalSpawner.ChunkGetter chunks;

    SpawnSliceChecks(ServerLevel level) {
        this.level = level;
        LevelChunk chunk = level.getChunkAt(new BlockPos(0, 100, 0));
        this.chunks = (_, consumer) -> consumer.accept(chunk);
    }

    void run() {
        List<Entity> mobs = this.createMobs();
        for (int size : new int[]{0, 256, 1023, 1024, 1025, MOBS}) {
            this.checkCount(mobs.subList(0, size));
        }
        this.checkMerge();
    }

    private List<Entity> createMobs() {
        List<Entity> mobs = new ArrayList<>(MOBS);
        for (int i = 0; i < MOBS; i++) {
            Mob mob = i % 2 == 0 ? new Pig(EntityTypes.PIG, this.level) : new Zombie(EntityTypes.ZOMBIE, this.level);
            mob.setPos(i % 16, 100, i / 16 % 16);
            if (i % 3 == 0) {
                mob.setPersistenceRequired();
            }
            mobs.add(mob);
        }
        return mobs;
    }

    private LocalMobCapCalculator caps() {
        return new LocalMobCapCalculator(this.level.getChunkSource().chunkMap);
    }

    private void checkCount(List<Entity> mobs) {
        int size = mobs.size();
        NaturalSpawner.SpawnState expected =
                ParallelSpawnCount.createState(CHUNK_COUNT, this.level, mobs, this.chunks, this.caps());
        NaturalSpawner.SpawnState counted = this.count(mobs);
        SpawnCountChecks.same(expected, counted, "sized, " + size);
        long countable = mobs.stream().filter(mob -> !((Mob) mob).isPersistenceRequired()).count();
        check(counted.mobCategoryCounts.values().intStream().sum() == countable, "slice was not used at " + size);

        SpawnCountChecks.same(expected, this.count(new SinglePass(mobs)), "unsized, " + size);
    }

    private NaturalSpawner.SpawnState count(Iterable<Entity> mobs) {
        return ParallelSpawnCount.count(this.scheduler, CHUNK_COUNT, this.level, mobs, this.chunks, this.caps());
    }

    private void checkMerge() {
        PlayerPositionsAccess access = (PlayerPositionsAccess) this.level;
        access.vanadium$setPlayerPositions(new PlayerPositions(List.of(player(this.level, "SpawnCaps"))));
        try {
            this.checkMergeNearPlayer();
        } finally {
            access.vanadium$setPlayerPositions(null);
        }
    }

    private void checkMergeNearPlayer() {
        ChunkPos origin = new ChunkPos(0, 0);
        NaturalSpawner.SpawnState combined =
                ParallelSpawnCount.createState(CHUNK_COUNT, this.level, List.of(), this.chunks, this.caps());
        PotentialCalculator density = new PotentialCalculator();
        for (int i = 0; i < 4; i++) {
            LocalMobCapCalculator caps = this.caps();
            for (int mob = 0; mob < 20; mob++) {
                caps.addMob(origin, MobCategory.MONSTER);
            }
            NaturalSpawner.SpawnState part =
                    ParallelSpawnCount.createState(CHUNK_COUNT, this.level, List.of(), this.chunks, caps);
            part.mobCategoryCounts.put(MobCategory.MONSTER, 20);
            BlockPos pos = new BlockPos(i + 1, 100, 0);
            part.spawnPotential.addCharge(pos, i + 0.25);
            density.addCharge(pos, i + 0.25);
            check(combined.localMobCapCalculator.canSpawn(MobCategory.MONSTER, origin),
                    "the cap is reached with " + i * 20 + " mobs");
            ParallelSpawnCount.merge(combined, part);
        }

        check(combined.mobCategoryCounts.getInt(MobCategory.MONSTER) == 80, "reduction lost category counts");
        check(!combined.localMobCapCalculator.canSpawn(MobCategory.MONSTER, origin),
                "reduction lost local player caps");
        check(combined.spawnPotential.getPotentialEnergyChange(BlockPos.ZERO, 1)
                == density.getPotentialEnergyChange(BlockPos.ZERO, 1), "reduction changed charge values/order");
    }
}
