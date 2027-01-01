package com.synsenetwork.vanadium.spawning;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.mixin.world.level.SpawnCountStateAccessor;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import com.synsenetwork.vanadium.world.WorldSimulation;
import it.unimi.dsi.fastutil.objects.ObjectArrayList;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.ReferenceLinkedOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.attribute.EnvironmentAttributes;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.biome.MobSpawnSettings;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Tells natural spawning in one level how many mobs there are, in place of vanilla's scan of all entities in each tick.
 * The level's entity callbacks keep {@link CountedMobs} up to date, a {@link CountTurn} works out on the workers what
 * that means for each player, and {@link #createState} uses the newest answer with the mobs that came after it.
 *
 * <p>Nobody says when a mob becomes persistent or walks within its chunk, so each tick looks at some of them again.
 * Until then they count as before. Mobs that have left a player's surroundings count there until the next census. Too
 * few then spawn for a moment, rather than too many.
 *
 * <p>Nothing spawns while there is no usable census: before the first one, when it takes longer than
 * {@link #MAX_WAITING_TICKS}, or when too many mobs came at once. The level ticks on meanwhile. No save has any of
 * this.
 *
 * <p>One per level, which closes it. Server thread.
 */
public final class SpawnCounts implements AutoCloseable {
    private static final Logger LOGGER = LogManager.getLogger("Vanadium");

    /** Mobs to look at again in each tick, at most half of them new ones. Chosen, not measured. */
    private static final int MAX_EXAMINED = 256;

    /** How old the players' places in a census may get, in ticks of the level. Chosen, not measured. */
    public static final int MAX_WAITING_TICKS = 40;

    private static final class Tracked {
        private final Entity entity;
        private final SpawnMember member;

        /** In {@link SpawnCounts#mobs} until removal. */
        private int index;

        private Tracked(Entity entity, SpawnMember member, int index) {
            this.entity = entity;
            this.member = member;
            this.index = index;
        }
    }

    private final ServerLevel level;
    private final CountedMobs counted = new CountedMobs();
    private final CountTurn turn;
    private final TurnHandle handle;

    /** All loaded entities of a category that spawns, also the persistent ones. By object: a copy is another one. */
    private final Reference2ObjectOpenHashMap<Entity, Tracked> byEntity = new Reference2ObjectOpenHashMap<>();

    /** The same, in no order. */
    private final ObjectArrayList<Tracked> mobs = new ObjectArrayList<>();

    /** Where in {@link #mobs} to go on looking. */
    private int cursor;

    /** In arrival order. A departure must drop its entry even while spawning is paused. */
    private final ReferenceLinkedOpenHashSet<Tracked> unexamined = new ReferenceLinkedOpenHashSet<>();

    /** Of the last request. */
    private @Nullable PlayerSpots requestedPlayers;
    private long requestedRevision;
    private int waitingTicks;

    private boolean paused;
    private boolean warnedOfWaiting;
    private boolean closed;

    /**
     * When the level has loaded. Entities may be loaded by then.
     *
     * @param dimension the server's number for this level
     */
    public SpawnCounts(VanadiumServer server, ServerLevel level, int dimension) {
        this.level = level;
        this.turn = new CountTurn(level.dimension().identifier().toString());
        TurnPool pool = server.turns();
        // Not BACKGROUND: generation may take all of those workers for longer.
        TurnHandle admitted = pool.admit(TurnPriority.ORDINARY, Math.floorMod(dimension, pool.workerCount()),
                this.turn);
        if (admitted == null) {
            throw new IllegalStateException("the pool has no place for the mob count of a level");
        }
        this.handle = admitted;
        for (Entity entity : level.getAllEntities()) {
            this.add(entity);
        }
    }

    /** The level's, or null before it starts and after it has closed. */
    public static @Nullable SpawnCounts of(ServerLevel level) {
        WorldSimulation world = WorldSimulation.of(level);
        return world == null ? null : world.spawnCounts();
    }

    /** For tests: every count that begins from now on passes this gate. */
    public void setGate(CountGate gate) {
        this.turn.setGate(gate);
    }

    public CountProgress progress() {
        SpawnCensus census = this.turn.census();
        return new CountProgress(census == null ? 0 : census.revision(), this.paused);
    }

    /** For the live checks: the newest finished count, or null before the first. */
    public @Nullable SpawnCensus census() {
        return this.turn.census();
    }

    /** For the live checks: how many mobs of the category count in the level at this moment. */
    public int total(MobCategory category) {
        return this.counted.total(category);
    }

    /**
     * When an entity gets into a chunk that is accessible, or its chunk becomes that. Reads no blocks or biomes,
     * because chunks are changing their status then.
     */
    public void add(Entity entity) {
        MobCategory category = entity.getType().getCategory();
        if (this.closed || category == MobCategory.MISC || this.byEntity.containsKey(entity)) {
            return;
        }

        ChunkPos chunk = entity.chunkPosition();
        SpawnMember member = new SpawnMember(category, entity instanceof Mob, chunk.x(), chunk.z());
        Tracked tracked = new Tracked(entity, member, this.mobs.size());
        this.byEntity.put(entity, tracked);
        this.mobs.add(tracked);
        this.unexamined.add(tracked);
        if (!isPersistent(entity)) {
            this.counted.count(member);
        }
    }

    /** When an entity moves to another section. */
    public void move(Entity entity) {
        Tracked tracked = this.byEntity.get(entity);
        if (tracked != null) {
            ChunkPos chunk = entity.chunkPosition();
            this.counted.move(tracked.member, chunk.x(), chunk.z());
        }
    }

    /** When an entity dies, leaves the level or its chunk is no longer accessible. */
    public void remove(Entity entity) {
        Tracked tracked = this.byEntity.remove(entity);
        if (tracked == null) {
            return;
        }

        this.counted.uncount(tracked.member);
        this.unexamined.remove(tracked);
        Tracked last = this.mobs.pop();
        if (last != tracked) {
            this.mobs.set(tracked.index, last);
            last.index = tracked.index;
        }
    }

    /**
     * In place of vanilla's {@code createState}, once in each tick in which chunks tick. Never waits for a count. Null
     * once closed: vanilla has to count itself then.
     */
    public NaturalSpawner.@Nullable SpawnState createState(int spawnableChunks) {
        if (this.closed) {
            return null;
        }

        this.examineMobs();
        SpawnCensus census = this.turn.census();
        if (census != null) {
            this.counted.forgetArrivals(census.revision());
        }
        this.requestCount(census);

        this.paused = census == null || this.waitingTicks > MAX_WAITING_TICKS
                || this.counted.isMissingArrivals(census.revision());
        SpawnPotential potential = new SpawnPotential(census == null ? ChargeField.EMPTY : census.charges());
        MobHeadroom headroom = null;
        if (!this.paused) {
            headroom = new MobHeadroom(census.caps());
            this.counted.addArrivals(headroom, potential);
        }
        return SpawnCountStateAccessor.vanadium$create(spawnableChunks, this.counted.totals(), potential,
                new SpawnCaps(this.level.getChunkSource().chunkMap, headroom));
    }

    /** Hands on what has changed, unless the count before is still on its way. Then the next request has more. */
    private void requestCount(@Nullable SpawnCensus census) {
        if (this.requestedRevision > (census == null ? 0 : census.revision())) {
            this.waitingTicks++;
            if (this.waitingTicks > MAX_WAITING_TICKS && !this.warnedOfWaiting) {
                this.warnedOfWaiting = true;
                LOGGER.warn("No mobs spawn naturally in {} until Vanadium has counted those that are there. That "
                        + "takes longer than {} ticks, because its workers are overloaded or stuck",
                        this.level.dimension().identifier(), MAX_WAITING_TICKS);
            }
            return;
        }

        this.waitingTicks = 0;
        PlayerSpots players = this.locatePlayers();
        if (this.requestedPlayers != null && !this.counted.hasChanges() && players.isSameAs(this.requestedPlayers)) {
            return;
        }
        CountRequest request = this.counted.capture(players);
        this.requestedPlayers = players;
        this.requestedRevision = request.revision();
        this.turn.request(request);
        this.handle.signal();
    }

    private PlayerSpots locatePlayers() {
        List<ServerPlayer> players = new ArrayList<>(this.level.players().size());
        for (ServerPlayer player : this.level.players()) {
            if (!player.isSpectator()) {
                players.add(player);
            }
        }

        UUID[] ids = new UUID[players.size()];
        double[] x = new double[ids.length];
        double[] z = new double[ids.length];
        for (int i = 0; i < ids.length; i++) {
            ServerPlayer player = players.get(i);
            ids[i] = player.getUUID();
            x[i] = player.getX();
            z[i] = player.getZ();
        }
        return new PlayerSpots(ids, x, z);
    }

    /** New mobs first, so that their charges get into the next count, and then the others in turn. */
    private void examineMobs() {
        int left = MAX_EXAMINED;
        while (left > MAX_EXAMINED / 2 && !this.unexamined.isEmpty()) {
            this.examine(this.unexamined.removeFirst());
            left--;
        }

        for (int i = Math.min(left, this.mobs.size()); i > 0; i--) {
            if (this.cursor >= this.mobs.size()) {
                this.cursor = 0;
            }
            this.examine(this.mobs.get(this.cursor++));
        }
    }

    /** Brings up to date what no callback tells of: whether the mob is persistent, and its charge where it stands. */
    private void examine(Tracked tracked) {
        Entity entity = tracked.entity;
        if (isPersistent(entity)) {
            this.counted.uncount(tracked.member);
            return;
        }

        ChunkPos chunk = entity.chunkPosition();
        // The biome of a chunk that isn't there would be made up, or waited for.
        if (this.level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null) {
            BlockPos pos = entity.blockPosition();
            MobSpawnSettings.MobSpawnCost cost = this.level.environmentAttributes()
                    .getValue(EnvironmentAttributes.NATURAL_MOB_SPAWNS, pos).getMobSpawnCost(entity.getType());
            this.counted.setCharge(tracked.member, cost == null || cost.charge() == 0 ? null
                    : new MobCharge(pos.getX(), pos.getY(), pos.getZ(), cost.charge()));
        }
        this.counted.count(tracked.member);
    }

    /** Vanilla counts no mob that never despawns. */
    private static boolean isPersistent(Entity entity) {
        return entity instanceof Mob mob && (mob.isPersistenceRequired() || mob.requiresCustomPersistence());
    }

    /** Before the level is saved for the last time. A count that runs ends unheard. Calling it again does nothing. */
    @Override
    public void close() {
        if (this.closed) {
            return;
        }
        this.closed = true;
        this.handle.retire();
        this.byEntity.clear();
        this.mobs.clear();
        this.unexamined.clear();
    }
}
