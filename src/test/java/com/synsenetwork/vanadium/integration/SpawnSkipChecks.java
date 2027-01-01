package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.spawning.ParallelSpawnCount;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The spawn count of real ticks against vanilla's own {@code NaturalSpawner.createState} over the same entities: with
 * {@code spawn_mobs} true (counted every tick, through the parallel column split), then false, when a dedicated server
 * counts nothing. The fixture is enough mobs in enough columns for the counting wave, simulated by C2ME.
 */
final class SpawnSkipChecks {
    private static final ChunkPos CENTER = new ChunkPos(-96, 96);
    private static final int RADIUS = 2;
    private static final int ENTITIES = 1800;

    private final ServerLevel level;
    private final ServerChunkCache source;
    private final NaturalSpawner.ChunkGetter chunks;
    private final List<ChunkPos> area = ChunkPos.rangeClosed(CENTER, RADIUS).toList();
    private final List<Entity> entities = new ArrayList<>();

    /** What {@code spawn_mobs} was before the checks. */
    private final boolean previousRule;

    SpawnSkipChecks(ServerLevel level) {
        this.level = level;
        this.source = level.getChunkSource();
        this.chunks = SpawnCountChecks.fullChunksNow(this.source);
        this.previousRule = level.getGameRules().get(GameRules.SPAWN_MOBS);
    }

    void schedule(TickedChecks checks) {
        checks.then("spawn skip fixture", () -> {
            this.spawnFixture();
            this.setSpawnMobs(true);
        });

        // Visible, and counted: C2ME only counts entities in chunks it simulates, which takes ticket updates.
        checks.awaitAsync("spawn skip fixture simulated", 200, this::isFixtureSimulated);

        checks.then("spawn counts with spawn_mobs true", () -> {
            this.checkCounted();
            this.setSpawnMobs(false);
        });

        checks.then("no spawn count with spawn_mobs false", this::checkSkipped);

        StageDispatchChecks dispatch = new StageDispatchChecks(this.level, CENTER);
        // The fixture's centre chunk is simulated and spawnable: tickSpawningChunk's dispatch order there.
        checks.awaitAsync("spawn dispatch chunk ticking", 100, dispatch::ready);
        checks.then("spawn dispatch order", dispatch::spawning);
        // Its neighbours are forced too, so its block entities may tick in the wave.
        checks.then("block-entity dispatch", dispatch::blockEntities);

        checks.then("spawn skip cleanup", () -> {
            this.setSpawnMobs(this.previousRule);
            this.entities.forEach(Entity::discard);
            for (ChunkPos chunk : this.area) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
        });
    }

    private void setSpawnMobs(boolean value) {
        this.level.getGameRules().set(GameRules.SPAWN_MOBS, value, this.level.getServer());
    }

    private void spawnFixture() {
        for (ChunkPos chunk : this.area) {
            this.level.setChunkForced(chunk.x(), chunk.z(), true);
        }
        SplittableRandom random = new SplittableRandom(96);
        List<EntityType<?>> types =
                List.of(EntityTypes.PIG, EntityTypes.SILVERFISH, EntityTypes.BAT, EntityTypes.ARMOR_STAND);
        for (int i = 0; i < ENTITIES; i++) {
            ChunkPos chunk = this.area.get(i % this.area.size());
            check(this.level.getChunk(chunk.x(), chunk.z()).getPos().equals(chunk), "fixture chunk " + chunk);
            EntityType<?> type = types.get(i % types.size());
            Entity entity = Fixtures.floating(this.level, type, new Vec3(chunk.getMinBlockX() + random.nextDouble(16),
                    120 + random.nextDouble(60), chunk.getMinBlockZ() + random.nextDouble(16)));
            if (i % 13 == 0 && entity instanceof Mob mob) {
                mob.setPersistenceRequired();
            }
            this.entities.add(entity);
        }
    }

    private boolean isFixtureSimulated() {
        Predicate<Entity> isSimulated = SpawnCountChecks.simulated(ParallelSpawnCount.capture(0, this.level,
                this.chunks, new LocalMobCapCalculator(this.source.chunkMap))).predicate();
        return this.entities.stream().allMatch(entity ->
                this.level.getEntity(entity.getId()) == entity && isSimulated.test(entity));
    }

    private void checkCounted() {
        NaturalSpawner.SpawnState expected = this.reference();
        check(expected.mobCategoryCounts.values().intStream().sum() >= ENTITIES / 2,
                "fixture mobs not counted: " + expected.mobCategoryCounts);
        NaturalSpawner.SpawnState state = this.source.getLastSpawnState();
        check(state != null, "no spawn state");
        SpawnCountChecks.same(expected, state, "spawn_mobs true");

        for (boolean enemies : new boolean[]{true, false}) {
            for (boolean persistent : new boolean[]{true, false}) {
                check(NaturalSpawner.getFilteredSpawningCategories(expected, enemies, persistent)
                        .equals(NaturalSpawner.getFilteredSpawningCategories(state, enemies, persistent)),
                        "spawning categories differ");
            }
        }
    }

    private void checkSkipped() {
        NaturalSpawner.SpawnState state = this.source.getLastSpawnState();
        check(state != null, "no spawn state");
        check(state.mobCategoryCounts.isEmpty() && state.spawnPotential.charges.isEmpty(),
                "counted with spawn_mobs false: " + state.mobCategoryCounts);
        check(state.getSpawnableChunkCount() == this.reference().getSpawnableChunkCount(), "spawnable chunk count");
    }

    private NaturalSpawner.SpawnState reference() {
        return NaturalSpawner.createState(this.source.chunkMap.getDistanceManager().getNaturalSpawnChunkCount(),
                this.level, this.chunks, new LocalMobCapCalculator(this.source.chunkMap));
    }
}
