package com.synsenetwork.vanadium.integration;

import com.mojang.datafixers.util.Pair;
import com.synsenetwork.vanadium.diagnostics.WaveDiagnostics;
import com.synsenetwork.vanadium.entity.ColumnScan;
import com.synsenetwork.vanadium.entity.PlayerPositions;
import com.synsenetwork.vanadium.entity.PlayerPositionsAccess;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.spawning.LocalMobCapAccess;
import com.synsenetwork.vanadium.spawning.PlayerMobCaps;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.WorkerPool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.PotentialCalculator;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Whole-level parallel spawn counting against a serial {@code NaturalSpawner.createState} over the same live entities:
 * above the parallel threshold, through Lithium's section iteration and C2ME's simulated-chunk filter, with entities in
 * simulated and merely loaded chunks, mob spawn charges (soul sand valley) and fake players near some of the mobs.
 */
final class SpawnCountChecks {
    /** Forced chunks are simulated, and so is the full ring two chunks around them (C2ME keeps simulation level 33). */
    private static final int FORCED_RADIUS = 1;
    private static final int LOADED_RADIUS = FORCED_RADIUS + 2;

    /**
     * A loading-only ticket so many chunks east makes full, tracked chunks that are not simulated, which C2ME's filter
     * skips.
     */
    private static final int UNSIMULATED_OFFSET = 10;
    private static final int UNSIMULATED_RADIUS = 2;
    private static final int ENTITIES = 2400;

    /** Spawnable chunks, for the caps: as many as around one player. */
    private static final int CHUNK_COUNT = 289;

    /** So many blocks from the center, a player is near the chunks of the center's row and of all beyond it. */
    private static final int HALF_AWAY = 120;

    /** C2ME's filter around the entities that count: only those in chunks that it simulates do. */
    private static final String C2ME_FILTER = "com.ishland.c2me.base.common.util.FilteringIterable";

    private static final Field CHARGE_POS = Reflection.field(PotentialCalculator.PointCharge.class, "pos");
    private static final Field CHARGE = Reflection.field(PotentialCalculator.PointCharge.class, "charge");

    /** Where vanilla keeps the players near each chunk, and the counts of each player. */
    private static final Field PLAYERS_NEAR_CHUNK =
            Reflection.field(LocalMobCapCalculator.class, "playersNearChunk");

    private static final Field PLAYER_MOB_COUNTS = Reflection.field(LocalMobCapCalculator.class, "playerMobCounts");

    private final ServerLevel level;
    private final ServerChunkCache source;

    /** Of the soul sand valley that is next to the origin. */
    private final ChunkPos center;

    /** The block height at which that biome was found. */
    private final int blockY;

    /** Near the west half of the fixture. The north-west quarter has both players. */
    private final ServerPlayer westPlayer;

    /** Near the north half. */
    private final ServerPlayer northPlayer;
    private final List<Entity> entities = new ArrayList<>();

    SpawnCountChecks(MinecraftServer server) {
        this.level = Objects.requireNonNull(server.getLevel(Level.NETHER), "no nether");
        this.source = this.level.getChunkSource();
        Pair<BlockPos, Holder<Biome>> valley = this.level.findClosestBiome3d(
                biome -> biome.is(Biomes.SOUL_SAND_VALLEY), new BlockPos(0, 64, 0), 3200, 32, 64);
        check(valley != null, "no soul sand valley");
        this.center = ChunkPos.containing(valley.getFirst());
        this.blockY = valley.getFirst().getY();
        this.westPlayer = Fixtures.player(this.level, "SpawnCount0");
        this.northPlayer = Fixtures.player(this.level, "SpawnCount1");
        this.westPlayer.setPos(this.center.getMiddleBlockX() - HALF_AWAY, this.blockY, this.center.getMiddleBlockZ());
        this.northPlayer.setPos(this.center.getMiddleBlockX(), this.blockY, this.center.getMiddleBlockZ() - HALF_AWAY);
    }

    void run() {
        List<ChunkPos> forced = area(this.center, FORCED_RADIUS);
        ChunkPos unsimulated = new ChunkPos(this.center.x() + UNSIMULATED_OFFSET, this.center.z());
        List<ChunkPos> loaded = new ArrayList<>(area(this.center, LOADED_RADIUS));
        loaded.addAll(area(unsimulated, UNSIMULATED_RADIUS));

        try {
            for (ChunkPos chunk : forced) {
                this.level.setChunkForced(chunk.x(), chunk.z(), true);
            }
            this.source.addTicketWithRadius(TicketType.PLAYER_LOADING, unsimulated, UNSIMULATED_RADIUS);
            Fixtures.awaitChunks(this.level, () -> loaded.stream().allMatch(this::isLoaded),
                    () -> "fixture chunks around " + this.center + " did not reach full status");
            this.spawn(loaded);

            // A full chunk's sections turn visible (tracked or ticking) only once its status change lands.
            Fixtures.awaitChunks(this.level, () -> this.entities.stream().allMatch(this::isVisible),
                    () -> this.entities.stream().filter(entity -> !this.isVisible(entity)).count()
                            + " fixture entities did not become visible");
            this.compare();
        } finally {
            ((PlayerPositionsAccess) this.level).vanadium$setPlayerPositions(null);
            for (Entity entity : this.entities) {
                if (!entity.isRemoved()) {
                    entity.discard();
                }
            }
            for (ChunkPos chunk : forced) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
            this.source.removeTicketWithRadius(TicketType.PLAYER_LOADING, unsimulated, UNSIMULATED_RADIUS);
        }
    }

    /** The chunks of a square, those so many chunks around the center. */
    static List<ChunkPos> area(ChunkPos center, int radius) {
        List<ChunkPos> chunks = new ArrayList<>();
        for (int x = center.x() - radius; x <= center.x() + radius; x++) {
            for (int z = center.z() - radius; z <= center.z() + radius; z++) {
                chunks.add(new ChunkPos(x, z));
            }
        }
        return chunks;
    }

    private boolean isLoaded(ChunkPos chunk) {
        return this.source.getChunkNow(chunk.x(), chunk.z()) != null;
    }

    private boolean isVisible(Entity entity) {
        return this.level.getEntity(entity.getId()) == entity;
    }

    private void spawn(List<ChunkPos> chunks) {
        SplittableRandom random = new SplittableRandom(26);
        // Charged monsters and creatures, uncharged mobs, persistent mobs (skipped) and MISC entities (skipped).
        List<EntityType<?>> types = List.of(EntityTypes.SKELETON, EntityTypes.GHAST, EntityTypes.ENDERMAN,
                EntityTypes.STRIDER, EntityTypes.ZOMBIFIED_PIGLIN, EntityTypes.PIG, EntityTypes.ARMOR_STAND);
        for (int i = 0; i < ENTITIES; i++) {
            // Several entities share a section; one dense section in the center holds a job's worth.
            ChunkPos chunk = i % 5 == 0 ? this.center : chunks.get(random.nextInt(chunks.size()));
            EntityType<?> type = types.get(i % types.size());
            Entity entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
            entity.setPos(chunk.getMinBlockX() + random.nextDouble(16), this.blockY + random.nextDouble(-20, 20),
                    chunk.getMinBlockZ() + random.nextDouble(16));
            entity.setNoGravity(true);
            if (entity instanceof Mob mob) {
                mob.setNoAi(true);
                if (i % 11 == 0) {
                    mob.setPersistenceRequired();
                }
            }
            check(this.level.addFreshEntity(entity), "fixture " + type + " was not added");
            this.entities.add(entity);
        }
    }

    private void compare() {
        NaturalSpawner.ChunkGetter chunks = fullChunksNow(this.source);
        this.compareSharedCaps(chunks);
        ((PlayerPositionsAccess) this.level).vanadium$setPlayerPositions(
                new PlayerPositions(List.of(this.westPlayer, this.northPlayer)));
        NaturalSpawner.SpawnState reference =
                NaturalSpawner.createState(CHUNK_COUNT, this.level, chunks, this.caps());

        // The captured input is Lithium's sliceable section iteration, possibly inside C2ME's filter. The reference
        // count went through it, so each column's entity count (the next split's weights) is known.
        Iterable<Entity> captured = SpawnPreparation.capture(CHUNK_COUNT, this.level, chunks, this.caps());
        Object scan = isC2meFilter(captured)
                ? Reflection.get(Reflection.field(captured.getClass(), "delegate"), captured)
                : captured;
        check(scan instanceof ColumnScan<?>, () -> "spawn count input " + captured.getClass().getName()
                + " is not the sliceable section iteration");
        ColumnScan<?> columns = (ColumnScan<?>) scan;
        long scanned = columns.weight();
        check(scanned >= this.entities.size() && scanned >= 1024,
                "only " + scanned + " entities in accessible sections");
        Predicate<Entity> filter = c2meFilter(captured);
        this.checkReference(reference, filter);

        for (int workers : new int[]{1, 3, 8}) {
            try (WorkerPool pool = new WorkerPool(workers)) {
                TickScheduler scheduler = new TickScheduler(pool, new WaveDiagnostics(System.out::println), 1);
                NaturalSpawner.SpawnState parallel = SpawnPreparation.count(scheduler, CHUNK_COUNT, this.level,
                        SpawnPreparation.capture(CHUNK_COUNT, this.level, chunks, this.caps()), chunks, this.caps());
                same(reference, parallel, "workers=" + workers);
                sameNearPlayers(reference, parallel, "workers=" + workers);
            }
        }
        // The production entry point, on the live scheduler.
        NaturalSpawner.SpawnState live = SpawnPreparation.count(LiveServer.vanadium().scheduler(), CHUNK_COUNT,
                this.level, chunks, this.caps());
        same(reference, live, "entry point");
        sameNearPlayers(reference, live, "entry point");
        System.out.println("SPAWN_COUNT_CHECKS_PASSED entities=" + scanned + " columns=" + columns.size()
                + " filtered=" + (filter != null) + " charges=" + reference.spawnPotential.charges.size()
                + " counts=" + reference.mobCategoryCounts);
    }

    private LocalMobCapCalculator caps() {
        return new LocalMobCapCalculator(this.source.chunkMap);
    }

    /** Without {@link PlayerPositions}, as with {@code fastPaths} off, all jobs count in the same maps, vanilla's. */
    private void compareSharedCaps(NaturalSpawner.ChunkGetter chunks) {
        LocalMobCapCalculator serial = this.capsInMaps();
        NaturalSpawner.createState(CHUNK_COUNT, this.level, chunks, serial);
        LocalMobCapCalculator parallel = this.capsInMaps();
        SpawnPreparation.count(LiveServer.vanadium().scheduler(), CHUNK_COUNT, this.level, chunks, parallel);

        Map<ServerPlayer, Object> expected = countsInMaps(serial);
        check(expected.size() == 2, "fixture mobs are not near both players");
        check(countsInMaps(parallel).equals(expected),
                () -> "counts in vanilla's maps: " + countsInMaps(parallel) + " != " + expected);
    }

    private static Map<ServerPlayer, Object> countsInMaps(LocalMobCapCalculator caps) {
        Map<ServerPlayer, Object> counts = new HashMap<>();
        Reflection.<Map<ServerPlayer, Object>>get(PLAYER_MOB_COUNTS, caps).forEach((player, mobs) ->
                counts.put(player, Reflection.get(Reflection.field(mobs.getClass(), "counts"), mobs)));
        return counts;
    }

    /** Knows the two players near the fixture's halves, whom the chunk map doesn't. */
    private LocalMobCapCalculator capsInMaps() {
        LocalMobCapCalculator caps = this.caps();
        Map<Long, List<ServerPlayer>> playersNearChunk = Reflection.get(PLAYERS_NEAR_CHUNK, caps);
        for (ChunkPos chunk : area(this.center, UNSIMULATED_OFFSET + UNSIMULATED_RADIUS)) {
            List<ServerPlayer> near = new ArrayList<>();
            if (chunk.x() <= this.center.x()) {
                near.add(this.westPlayer);
            }
            if (chunk.z() <= this.center.z()) {
                near.add(this.northPlayer);
            }
            playersNearChunk.put(chunk.pack(), near);
        }
        return caps;
    }

    /** The fixture reaches every part of the serial count that the parallel ones are compared with. */
    private void checkReference(NaturalSpawner.SpawnState reference, @Nullable Predicate<Entity> filter) {
        List<Entity> simulated = this.entities;
        if (filter != null) {
            simulated = this.entities.stream().filter(filter).toList();
            check(!simulated.isEmpty() && simulated.size() < this.entities.size(),
                    "fixture entities do not span simulated (" + simulated.size() + ") and unsimulated chunks");
        }
        long countable = simulated.stream().filter(SpawnCountChecks::isCounted).count();
        check(reference.mobCategoryCounts.values().intStream().sum() >= countable,
                "serial reference missed fixture entities: " + reference.mobCategoryCounts);
        check(!reference.spawnPotential.charges.isEmpty(),
                "no spawn charges at " + this.center + ": fixture is not in a charged biome");
        PlayerMobCaps caps = ((LocalMobCapAccess) reference.localMobCapCalculator).vanadium$caps();
        check(caps != null, "the calculator does not use the players' positions");
        for (int player = 0; player < 2; player++) {
            int near = caps.count(MobCategory.MONSTER, player);
            check(near > 0 && near < reference.mobCategoryCounts.getInt(MobCategory.MONSTER),
                    near + " fixture monsters near player " + player);
        }
    }

    /** Vanilla counts neither persistent mobs nor what is no mob. */
    private static boolean isCounted(Entity entity) {
        if (entity instanceof Mob mob && (mob.isPersistenceRequired() || mob.requiresCustomPersistence())) {
            return false;
        }

        return entity.getType().getCategory() != MobCategory.MISC;
    }

    /**
     * The spawn count's chunk getter, as vanilla's private {@code ServerChunkCache.getFullChunk}: a tracked holder's
     * chunk if its FULL future has already completed with one. It never loads or waits; a holder still loading, or
     * none, yields nothing.
     */
    static NaturalSpawner.ChunkGetter fullChunksNow(ServerChunkCache source) {
        return (key, output) -> {
            ChunkHolder holder = source.getVisibleChunkIfPresent(key);
            if (holder != null) {
                holder.getFullChunkFuture().getNow(ChunkHolder.UNLOADED_LEVEL_CHUNK).ifSuccess(output);
            }
        };
    }

    /** Which entities C2ME lets count, or null if it filters none. */
    static @Nullable Predicate<Entity> c2meFilter(Iterable<Entity> source) {
        return isC2meFilter(source)
                ? Reflection.get(Reflection.field(source.getClass(), "predicate"), source)
                : null;
    }

    private static boolean isC2meFilter(Iterable<Entity> source) {
        return source.getClass().getName().equals(C2ME_FILTER);
    }

    private static void sameNearPlayers(NaturalSpawner.SpawnState expected, NaturalSpawner.SpawnState actual,
                                        String what) {
        PlayerMobCaps expectedCaps = ((LocalMobCapAccess) expected.localMobCapCalculator).vanadium$caps();
        PlayerMobCaps actualCaps = ((LocalMobCapAccess) actual.localMobCapCalculator).vanadium$caps();
        check(expectedCaps != null && actualCaps != null, what + ": players' positions not used");
        for (int player = 0; player < 2; player++) {
            for (MobCategory category : MobCategory.values()) {
                check(actualCaps.count(category, player) == expectedCaps.count(category, player), what + ": "
                        + actualCaps.count(category, player) + " of " + category + " near player " + player
                        + ", not " + expectedCaps.count(category, player));
            }
        }
    }

    /** Compares what doesn't depend on players. */
    static void same(NaturalSpawner.SpawnState expected, NaturalSpawner.SpawnState actual, String what) {
        check(expected.getSpawnableChunkCount() == actual.getSpawnableChunkCount(), what + ": spawnable chunk count");
        check(expected.mobCategoryCounts.equals(actual.mobCategoryCounts),
                what + ": counts " + actual.mobCategoryCounts + " != " + expected.mobCategoryCounts);

        List<PotentialCalculator.PointCharge> expectedCharges = expected.spawnPotential.charges;
        List<PotentialCalculator.PointCharge> actualCharges = actual.spawnPotential.charges;
        check(expectedCharges.size() == actualCharges.size(),
                what + ": " + actualCharges.size() + " charges != " + expectedCharges.size());
        for (int i = 0; i < expectedCharges.size(); i++) {
            BlockPos pos = Reflection.get(CHARGE_POS, expectedCharges.get(i));
            double charge = Reflection.get(CHARGE, expectedCharges.get(i));
            check(pos.equals(Reflection.get(CHARGE_POS, actualCharges.get(i)))
                    && charge == Reflection.<Double>get(CHARGE, actualCharges.get(i)),
                    what + ": charge " + i + " differs");
        }

        List<BlockPos> positions = new ArrayList<>(List.of(BlockPos.ZERO));
        if (!expectedCharges.isEmpty()) {
            positions.add(Reflection.get(CHARGE_POS, expectedCharges.getFirst()));
        }
        positions.add(new BlockPos(-1000, 40, 1000));
        for (BlockPos pos : positions) {
            check(expected.spawnPotential.getPotentialEnergyChange(pos, 0.7)
                    == actual.spawnPotential.getPotentialEnergyChange(pos, 0.7), what + ": spawn potential at " + pos);
        }
    }
}
