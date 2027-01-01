package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.stage.ChunkTickAccess;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The spawn count of real ticks against vanilla's own {@code NaturalSpawner.createState} over the same entities: with
 * {@code spawn_mobs} true (counted every tick, through the parallel column split), then false (skipped until read; read
 * off the server thread it is null, read on it the count is made then), and every tick once it has been read. The
 * fixture is enough mobs in enough columns for the counting wave, simulated by C2ME.
 */
final class SpawnSkipChecks {
    private static final ChunkPos CENTER = new ChunkPos(-96, 96);
    private static final int RADIUS = 2;
    private static final int ENTITIES = 1800;
    private static final Duration READING_LIMIT = Duration.ofSeconds(10);
    private static final Field LAST_SPAWN_STATE = Reflection.field(ServerChunkCache.class, "lastSpawnState");

    /** The placeholder {@link SpawnCounts} stores in place of a count; null while the stored state is real. */
    private static final Field DEFERRED = Reflection.field(SpawnCounts.class, "deferred");

    private final ServerLevel level;
    private final ServerChunkCache source;
    private final NaturalSpawner.ChunkGetter chunks;
    private final List<ChunkPos> area = SpawnCountChecks.area(CENTER, RADIUS);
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

        checks.then("spawn count skipped with spawn_mobs false", this::checkSkipped);

        checks.then("spawn counts every tick once read", () -> {
            check(!this.isDeferred(), "count skipped after it was read");
            SpawnCountChecks.same(this.reference(), this.stored(), "after a read");
        });

        StageDispatchChecks dispatch = new StageDispatchChecks(this.level, CENTER);
        // The fixture's centre chunk is simulated and spawnable: tickSpawningChunk's dispatch order there.
        checks.awaitAsync("spawn dispatch chunk ticking", 100, dispatch::ready);
        checks.then("spawn dispatch order", dispatch::spawning);
        // Its neighbours are forced too, so its block entities may tick in the wave.
        checks.then("block-entity dispatch", dispatch::blockEntities);

        checks.then("spawn skip cleanup", () -> {
            this.setSpawnMobs(this.previousRule);
            for (Entity entity : this.entities) {
                if (!entity.isRemoved()) {
                    entity.discard();
                }
            }
            for (ChunkPos chunk : this.area) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
            System.out.println("SPAWN_SKIP_CHECKS_PASSED entities=" + this.entities.size());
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
            Entity entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
            entity.setPos(chunk.getMinBlockX() + random.nextDouble(16), 120 + random.nextDouble(60),
                    chunk.getMinBlockZ() + random.nextDouble(16));
            entity.setNoGravity(true);
            if (entity instanceof Mob mob) {
                mob.setNoAi(true);
                if (i % 13 == 0) {
                    mob.setPersistenceRequired();
                }
            }
            check(this.level.addFreshEntity(entity), "fixture " + type + " was not added");
            this.entities.add(entity);
        }
    }

    private boolean isFixtureSimulated() {
        Predicate<Entity> filter = SpawnCountChecks.c2meFilter(SpawnPreparation.capture(0, this.level, this.chunks,
                new LocalMobCapCalculator(this.source.chunkMap)));
        return this.entities.stream().allMatch(entity ->
                this.level.getEntity(entity.getId()) == entity && (filter == null || filter.test(entity)));
    }

    private void checkCounted() {
        check(!this.isDeferred(), "count skipped while spawn_mobs is true");
        NaturalSpawner.SpawnState expected = this.reference();
        check(expected.mobCategoryCounts.values().intStream().sum() >= ENTITIES / 2,
                "fixture mobs not counted: " + expected.mobCategoryCounts);
        NaturalSpawner.SpawnState state = this.source.getLastSpawnState();
        check(state != null, "no spawn state");
        check(state == this.stored(), "getLastSpawnState replaced a counted state");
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
        check(this.isDeferred(), "count made with spawn_mobs false and nothing reading it");
        NaturalSpawner.SpawnState placeholder = this.stored();
        check(placeholder.mobCategoryCounts.isEmpty() && placeholder.spawnPotential.charges.isEmpty(),
                "placeholder holds counts");
        NaturalSpawner.SpawnState expected = this.reference();
        check(placeholder.getSpawnableChunkCount() == expected.getSpawnableChunkCount(),
                "placeholder spawnable chunk count");

        // Another thread cannot count: it sees no state yet.
        Threads.runTogether(1, READING_LIMIT, _ -> {
            NaturalSpawner.SpawnState offThread = this.source.getLastSpawnState();
            check(offThread == null, "off-thread read returned " + offThread);
        });

        // The server thread, between ticks, gets the count made now.
        NaturalSpawner.SpawnState state = this.source.getLastSpawnState();
        check(state != null, "server-thread read returned null");
        check(state != placeholder && this.stored() == state, "count not stored as lastSpawnState");
        check(!this.isDeferred(), "still deferred after a count");
        SpawnCountChecks.same(expected, state, "read while skipped");
        check(this.source.getLastSpawnState() == state, "second read recounted");
    }

    /** Whether the last tick skipped its count. */
    private boolean isDeferred() {
        return Reflection.get(DEFERRED, ((ChunkTickAccess) this.source).vanadium$chunkStage().spawnCounts()) != null;
    }

    /** What the last tick stored, without the read that would make it count. */
    private NaturalSpawner.SpawnState stored() {
        NaturalSpawner.@Nullable SpawnState stored = Reflection.get(LAST_SPAWN_STATE, this.source);
        check(stored != null, "no stored spawn state");
        return stored;
    }

    private NaturalSpawner.SpawnState reference() {
        return NaturalSpawner.createState(this.source.chunkMap.getDistanceManager().getNaturalSpawnChunkCount(),
                this.level, this.chunks, new LocalMobCapCalculator(this.source.chunkMap));
    }
}
