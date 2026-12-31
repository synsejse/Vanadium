package com.synsenetwork.vanadium.integration;

import com.google.common.collect.ImmutableList;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.spawning.SpawnCounts;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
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
import net.minecraft.world.level.entity.EntityLookup;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.SplittableRandom;

import static com.synsenetwork.vanadium.integration.Fixtures.player;
import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Mobs counted in slices add up to vanilla's count of all of them, for inputs of every size and kind, and the caps per
 * player decide what vanilla's do.
 */
final class SpawnChecks {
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

    SpawnChecks(ServerLevel level) {
        this.level = level;
        LevelChunk chunk = level.getChunkAt(new BlockPos(0, 100, 0));
        this.chunks = (_, consumer) -> consumer.accept(chunk);
    }

    void run() {
        List<Entity> mobs = this.createMobs();
        check(this.level.getAllEntities() instanceof Collection<?>, "world entity view does not expose its size");
        for (int size : new int[]{0, 256, 1023, 1024, 1025, MOBS}) {
            this.checkCount(mobs.subList(0, size));
        }
        checkEntityView(mobs.getFirst());

        NaturalSpawner.SpawnState world =
                NaturalSpawner.createState(CHUNK_COUNT, this.level, this.chunks, this.caps());
        this.checkWorldCount(world);
        NaturalSpawner.SpawnState parallel = this.checkParallelCount(mobs);
        this.checkFallback(world);
        this.checkMerge();
        int localCapAllowed = this.checkLocalCapParity();
        System.out.println("SPAWN_PREPARATION_CHECKS_PASSED entities=" + MOBS + " counts="
                + parallel.mobCategoryCounts + " localCapAllowed=" + localCapAllowed);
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
                SpawnPreparation.createState(CHUNK_COUNT, this.level, mobs, this.chunks, this.caps());
        NaturalSpawner.SpawnState counted = this.count(mobs);
        check(expected.mobCategoryCounts.equals(counted.mobCategoryCounts), "sized count differs at " + size);
        long countable = mobs.stream().filter(mob -> !((Mob) mob).isPersistenceRequired()).count();
        check(counted.mobCategoryCounts.values().intStream().sum() == countable, "slice was not used at " + size);

        NaturalSpawner.SpawnState unsized = this.count(new SinglePass(mobs));
        check(expected.mobCategoryCounts.equals(unsized.mobCategoryCounts), "unsized count differs at " + size);
    }

    private NaturalSpawner.SpawnState count(Iterable<Entity> mobs) {
        return SpawnPreparation.count(this.scheduler, CHUNK_COUNT, this.level, mobs, this.chunks, this.caps(),
                this::caps);
    }

    private static void checkEntityView(Entity entity) {
        EntityLookup<Entity> lookup = new EntityLookup<>();
        Collection<?> view = (Collection<?>) lookup.getAllEntities();
        check(view.isEmpty(), "new entity view is not empty");
        lookup.add(entity);
        check(view.size() == 1 && view.contains(entity), "entity view lost live membership");
        expectUnsupported("entity view permits clearing", view::clear);
        Iterator<?> iterator = view.iterator();
        iterator.next();
        expectUnsupported("entity view permits iterator removal", iterator::remove);
        lookup.remove(entity);
        check(view.isEmpty(), "entity view retained a removed entity");
    }

    private static void expectUnsupported(String message, Runnable action) {
        try {
            action.run();
        } catch (UnsupportedOperationException _) {
            return; // The read-only contract holds.
        }

        throw new AssertionError(message);
    }

    private void checkWorldCount(NaturalSpawner.SpawnState reference) {
        LocalMobCapCalculator sharedCaps = this.caps();
        NaturalSpawner.SpawnState counted =
                SpawnPreparation.count(this.scheduler, CHUNK_COUNT, this.level, this.chunks, sharedCaps);
        check(reference.mobCategoryCounts.equals(counted.mobCategoryCounts), "world/C2ME filter changed counts");
        check(counted.localMobCapCalculator.playersNearChunk == sharedCaps.playersNearChunk,
                "parallel spawn count did not share playersNearChunk cache");
    }

    private NaturalSpawner.SpawnState checkParallelCount(List<Entity> mobs) {
        NaturalSpawner.SpawnState reference =
                SpawnPreparation.createState(CHUNK_COUNT, this.level, mobs, this.chunks, this.caps());
        NaturalSpawner.SpawnState parallel = this.count(mobs);
        check(reference.mobCategoryCounts.equals(parallel.mobCategoryCounts), "parallel spawn counts differ");
        check(reference.getSpawnableChunkCount() == parallel.getSpawnableChunkCount(),
                "spawnable chunk count changed");
        BlockPos pos = new BlockPos(0, 100, 0);
        check(reference.spawnPotential.getPotentialEnergyChange(pos, 1)
                == parallel.spawnPotential.getPotentialEnergyChange(pos, 1), "spawn density changed");
        return parallel;
    }

    /** The stage's fallback, on a count state of its own: the level's keeps its skipped-count bookkeeping. */
    private void checkFallback(NaturalSpawner.SpawnState reference) {
        VanadiumConfig config = Vanadium.config();
        boolean previous = config.parallelSpawning;
        try {
            config.parallelSpawning = false;
            NaturalSpawner.SpawnState serial =
                    new SpawnCounts(this.level, this.scheduler).prepare(CHUNK_COUNT, this.chunks, this.caps());
            check(reference.mobCategoryCounts.equals(serial.mobCategoryCounts), "spawn fallback changed counts");
        } finally {
            config.parallelSpawning = previous;
        }
    }

    private void checkMerge() {
        ChunkPos origin = new ChunkPos(0, 0);
        ServerPlayer player = player(this.level.getServer().overworld(), "SpawnCaps");
        NaturalSpawner.SpawnState combined =
                SpawnPreparation.createState(CHUNK_COUNT, this.level, List.of(), this.chunks, this.caps());
        PotentialCalculator density = new PotentialCalculator();
        for (int i = 0; i < 4; i++) {
            LocalMobCapCalculator caps = this.caps();
            caps.playersNearChunk.put(origin.pack(), List.of(player));
            for (int mob = 0; mob < 20; mob++) {
                caps.addMob(origin, MobCategory.MONSTER);
            }
            NaturalSpawner.SpawnState part =
                    SpawnPreparation.createState(CHUNK_COUNT, this.level, List.of(), this.chunks, caps);
            part.mobCategoryCounts.put(MobCategory.MONSTER, 20);
            BlockPos pos = new BlockPos(i + 1, 100, 0);
            part.spawnPotential.addCharge(pos, i + 0.25);
            density.addCharge(pos, i + 0.25);
            SpawnPreparation.merge(combined, part);
        }

        check(combined.mobCategoryCounts.getInt(MobCategory.MONSTER) == 80, "reduction lost category counts");
        check(!combined.localMobCapCalculator.canSpawn(MobCategory.MONSTER, origin),
                "reduction lost local player caps");
        check(combined.spawnPotential.getPotentialEnergyChange(BlockPos.ZERO, 1)
                == density.getPotentialEnergyChange(BlockPos.ZERO, 1), "reduction changed charge values/order");
    }

    /**
     * {@code LocalMobCapCalculator.canSpawn} against vanilla's method ({@link Fixtures#withVanillaPaths}) for chunks
     * near no, one or several players, each player below, at or above its cap in every category, or without counts.
     *
     * @return how often a mob was allowed to spawn
     */
    private int checkLocalCapParity() {
        List<ServerPlayer> players = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            players.add(Fixtures.player(this.level, "LocalCap" + i));
        }

        SplittableRandom random = new SplittableRandom(2635);
        int allowed = 0;
        int cases = 0;
        for (int round = 0; round < 20; round++) {
            LocalMobCapCalculator caps = this.capsAround(players, random);
            for (int chunkX = 0; chunkX < 16; chunkX++) {
                ChunkPos pos = new ChunkPos(chunkX, 0);
                List<ServerPlayer> near = someOf(players, random);
                caps.playersNearChunk.put(pos.pack(), near.isEmpty() ? List.of() : ImmutableList.copyOf(near));
                for (MobCategory category : MobCategory.values()) {
                    boolean expected = Fixtures.withVanillaPaths(() -> caps.canSpawn(category, pos));
                    check(caps.canSpawn(category, pos) == expected, () -> "canSpawn(" + category + ") near players "
                            + near.stream().map(players::indexOf).toList() + " was " + !expected + ", vanilla "
                            + expected);
                    cases++;
                    if (expected) {
                        allowed++;
                    }
                }
            }
        }
        check(allowed > 0 && allowed < cases,
                "local cap fixtures need both outcomes: " + allowed + " of " + cases);
        return allowed;
    }

    private LocalMobCapCalculator capsAround(List<ServerPlayer> players, SplittableRandom random) {
        LocalMobCapCalculator caps = this.caps();
        // The last player never gets counts: vanilla lets it spawn every category.
        for (int i = 0; i < players.size() - 1; i++) {
            ChunkPos own = new ChunkPos(100 + i, 0);
            caps.playersNearChunk.put(own.pack(), ImmutableList.of(players.get(i)));
            for (MobCategory category : MobCategory.values()) {
                int cap = category.getMaxInstancesPerChunk();
                int from = Math.max(0, cap - 1);
                int mobs = random.nextInt(from, Math.max(from + 1, cap + 2));
                for (int mob = 0; mob < mobs; mob++) {
                    caps.addMob(own, category);
                }
            }
        }
        return caps;
    }

    private static List<ServerPlayer> someOf(List<ServerPlayer> players, SplittableRandom random) {
        List<ServerPlayer> some = new ArrayList<>();
        for (ServerPlayer player : players) {
            if (random.nextInt(3) == 0) {
                some.add(player);
            }
        }
        Collections.shuffle(some, random);
        return some;
    }
}
