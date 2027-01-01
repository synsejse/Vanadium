package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.column.ColumnDirectory;
import com.synsenetwork.vanadium.mixin.world.level.SpawnRulesInvoker;
import com.synsenetwork.vanadium.mixin.world.level.SpawnStateInvoker;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.SpawnGroupData;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.biome.MobSpawnSettings;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.gamerules.GameRules;
import org.jspecify.annotations.Nullable;

import java.util.concurrent.TimeUnit;

/**
 * Lets workers look for the places where monsters spawn in one level. Vanilla still chooses a start in each chunk.
 * From there {@link SpawnAreas} finds where packs could stand, mostly nowhere, while the level ticks on. A later tick
 * asks the live level about what was found with vanilla's own rules, as if it had just been chosen: the distance to
 * players, biome and structures, light, collisions and the caps. Only then is there a monster.
 *
 * <p>Vanilla keeps the other categories, and the starts in water or lava, where drowned and guardians come from. A
 * pack that starts on dry land doesn't get into a fluid here.
 *
 * <p>What is under way is in no save. One per level, which closes it. Server thread.
 */
public final class NaturalSpawns implements AutoCloseable {
    private static final MobCategory CATEGORY = MobCategory.MONSTER;

    /** After this much time in a tick no other start is looked at; one always is. Chosen, not measured. */
    private static final long SPAWN_NANOS = TimeUnit.MILLISECONDS.toNanos(2);

    /** Vanilla's {@code MAGIC_NUMBER}: a category's cap is meant for so many chunks. */
    private static final int CAP_CHUNKS = 17 * 17;

    private final ServerLevel level;
    private final PackFinder finder;
    private final SpawnAreas<LevelChunk> areas;

    /** Between {@link #beginTick} and {@link #endTick}, if monsters may spawn at all. */
    private boolean takesStarts;

    private long placed;
    private long refused;
    private boolean closed;

    /** Before the level ticks, once the registries are frozen. */
    public NaturalSpawns(VanadiumServer server, ServerLevel level, ColumnDirectory columns) {
        this.level = level;
        this.finder = new PackFinder(server.publications(), server.turns().workerCount(), columns::view,
                SpawnMaterials.ofRegisteredBlocks());
        this.areas = new SpawnAreas<>(this.finder, server.turns());
    }

    /** The level's, or null before it starts and after it has closed. */
    public static @Nullable NaturalSpawns of(ServerLevel level) {
        WorldSimulation world = WorldSimulation.of(level);
        return world == null ? null : world.naturalSpawns();
    }

    /** For tests: every area that is searched from now on passes this gate. */
    public void setGate(ScoutGate gate) {
        this.finder.setGate(gate);
    }

    public SpawnProgress progress() {
        return new SpawnProgress(this.areas.size(), this.areas.permits(), this.placed, this.refused);
    }

    /**
     * In each tick in which chunks tick, after the mobs were counted and before vanilla chooses its starts: adds the
     * monsters for which there are places. If none may spawn now, those places are forgotten.
     *
     * @param enemies whether the server lets monsters spawn
     */
    public void beginTick(boolean enemies) {
        if (this.closed) {
            return;
        }

        this.takesStarts = enemies && this.level.getGameRules().get(GameRules.SPAWN_MOBS);
        NaturalSpawner.SpawnState state = this.takesStarts ? this.level.getChunkSource().getLastSpawnState() : null;
        long deadline = System.nanoTime() + SPAWN_NANOS;
        for (SpawnAreas.Area<LevelChunk> area = this.areas.nextAnswer(); area != null;
                area = this.areas.nextAnswer()) {
            SpawnCluster cluster = state == null ? null : area.nextCluster();
            if (cluster == null) {
                this.areas.finish(area);
                continue;
            }

            long before = this.placed;
            this.place(area, cluster, state);
            if (this.placed == before) {
                this.refused++;
            }
            if (System.nanoTime() - deadline >= 0) {
                return;
            }
        }
    }

    /**
     * In place of vanilla's attempt from this start. False if vanilla has to make it.
     *
     * @param chunk the one with the start
     */
    public boolean take(MobCategory category, ChunkAccess chunk, BlockPos start) {
        if (!this.takesStarts || category != CATEGORY || !(chunk instanceof LevelChunk loaded)) {
            return false;
        }
        BlockState state = loaded.getBlockState(start);
        if (!state.getFluidState().isEmpty()) {
            return false;
        }

        // Most starts are in the ground, where vanilla's attempt ends as well.
        if (!state.isRedstoneConductor(loaded, start)) {
            ChunkPos pos = loaded.getPos();
            this.areas.offer(loaded, pos.x(), pos.z(), new SpawnStart(start.getX(), start.getY(), start.getZ(),
                    this.level.getRandom().nextLong()));
        }
        return true;
    }

    /** After vanilla has gone through all chunks where mobs may spawn. */
    public void endTick() {
        if (this.closed) {
            return;
        }

        int room = 0;
        NaturalSpawner.SpawnState state = this.level.getChunkSource().getLastSpawnState();
        if (this.takesStarts && state != null) {
            room = CATEGORY.getMaxInstancesPerChunk() * state.getSpawnableChunkCount() / CAP_CHUNKS
                    - state.getMobCategoryCounts().getInt(CATEGORY);
        }
        this.takesStarts = false;
        this.areas.endTick(room);
    }

    /**
     * What vanilla's {@code spawnCategoryForPosition} does from a start, but only at the sites that were found. The
     * caps are asked again for every monster.
     */
    private void place(SpawnAreas.Area<LevelChunk> area, SpawnCluster cluster, NaturalSpawner.SpawnState state) {
        LevelChunk chunk = area.chunkOf(cluster);
        ChunkPos chunkPos = chunk.getPos();
        if (this.level.getChunkSource().getChunkNow(chunkPos.x(), chunkPos.z()) != chunk
                || !this.level.canSpawnEntitiesInChunk(chunkPos)
                || !this.level.getChunkSource().chunkMap.anyPlayerCloseEnoughForSpawning(chunkPos)) {
            return;
        }

        SpawnStateInvoker caps = (SpawnStateInvoker) state;
        BlockPos.MutableBlockPos pos = new BlockPos.MutableBlockPos();
        int clusterSize = 0;
        for (SpawnSite[] pack : cluster.packs()) {
            MobSpawnSettings.SpawnerData type = null;
            SpawnGroupData groupData = null;
            int steps = PackSearch.MAX_PACK_STEPS;
            int packSize = 0;
            for (SpawnSite site : pack) {
                if (site.step() >= steps) {
                    break;
                }
                if (!area.hasPermit() || !caps.vanadium$hasRoom(CATEGORY)
                        || !caps.vanadium$hasRoomNear(CATEGORY, chunkPos)) {
                    return;
                }

                pos.set(site.x(), site.y(), site.z());
                double x = site.x() + 0.5;
                double z = site.z() + 0.5;
                Player nearest = this.level.getNearestPlayer(x, site.y(), z, -1.0, false);
                if (nearest == null) {
                    return;
                }
                double distance = nearest.distanceToSqr(x, site.y(), z);
                if (!SpawnRulesInvoker.vanadium$isRightDistance(this.level, chunk, pos, distance)) {
                    continue;
                }

                if (type == null) {
                    type = SpawnRulesInvoker.vanadium$chooseMob(this.level, this.level.structureManager(),
                            this.level.getChunkSource().getGenerator(), CATEGORY, this.level.getRandom(), pos)
                            .orElse(null);
                    if (type == null) {
                        break;
                    }
                    steps = type.count().sample(this.level.getRandom());
                    if (site.step() >= steps) {
                        break;
                    }
                }

                Mob mob = this.create(chunk, caps, type, pos, distance);
                if (mob == null) {
                    continue;
                }
                this.areas.usePermit(area);
                groupData = mob.finalizeSpawn(this.level, this.level.getCurrentDifficultyAt(mob.blockPosition()),
                        EntitySpawnReason.NATURAL, groupData);
                this.level.addFreshEntityWithPassengers(mob);
                caps.vanadium$afterSpawn(mob, chunk);
                this.placed++;

                clusterSize++;
                packSize++;
                if (clusterSize >= mob.getMaxSpawnClusterSize()) {
                    return;
                }
                if (mob.isMaxGroupSizeReached(packSize)) {
                    break;
                }
            }
        }
    }

    /**
     * A monster that vanilla's rules allow here at this moment, and that isn't in the level yet. Null if there is none.
     *
     * @param distance the square of that to the nearest player
     */
    private @Nullable Mob create(LevelChunk chunk, SpawnStateInvoker caps, MobSpawnSettings.SpawnerData type,
                                 BlockPos.MutableBlockPos pos, double distance) {
        if (!SpawnRulesInvoker.vanadium$isValidPosition(this.level, CATEGORY, this.level.structureManager(),
                this.level.getChunkSource().getGenerator(), type, pos, distance)
                || !caps.vanadium$canSpawn(type.type(), this.level, pos, chunk)) {
            return null;
        }

        Mob mob = SpawnRulesInvoker.vanadium$createMob(this.level, type.type());
        if (mob == null) {
            return null;
        }
        mob.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5, this.level.getRandom().nextFloat() * 360.0F, 0.0F);
        return SpawnRulesInvoker.vanadium$isValidForMob(this.level, mob, distance) ? mob : null;
    }

    /**
     * Before the level is saved for the last time and its terrain closes. Waits for no turn. Calling it again does
     * nothing.
     */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.takesStarts = false;
        this.areas.close();
    }
}
