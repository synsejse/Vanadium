package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.concurrent.EntityOwnership;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.stage.ChunkStageAccess;
import com.synsenetwork.vanadium.stage.EntityStage;
import com.synsenetwork.vanadium.stage.EntityTickTasks;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.projectile.arrow.Arrow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.levelgen.Heightmap;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Persistent entity tick tasks against real ticks: entities spawned during the wave start next tick and tick once per
 * tick, removed ones stop, serial-rule changes (config edits, reload, mounting) move an entity between the wave and the
 * serial path, the disabled path and re-enabling work, and an entity whose chunk stops ticking leaves the wave.
 */
final class EntityTickTaskChecks {
    private static final ChunkPos CHUNK = new ChunkPos(48, -48);
    private static final BlockPos CENTER = CHUNK.getMiddleBlockPosition(0);

    /** Exact audited vanilla projectiles, which tick in the wave. */
    private static final List<EntityType<?>> PARALLEL_PROJECTILES = List.of(
            EntityTypes.ARROW, EntityTypes.SPECTRAL_ARROW, EntityTypes.SNOWBALL, EntityTypes.EGG,
            EntityTypes.EXPERIENCE_BOTTLE, EntityTypes.LLAMA_SPIT, EntityTypes.SMALL_FIREBALL);

    private static final List<EntityType<?>> SERIAL_PROJECTILES = List.of(
            EntityTypes.ENDER_PEARL, EntityTypes.FIREWORK_ROCKET, EntityTypes.FIREBALL, EntityTypes.WITHER_SKULL,
            EntityTypes.DRAGON_FIREBALL, EntityTypes.WIND_CHARGE, EntityTypes.TRIDENT, EntityTypes.SHULKER_BULLET,
            EntityTypes.SPLASH_POTION);

    /** One tick of a probe: the server's tick then, and whether the entity wave ran it. */
    private record ProbeTick(int serverTick, boolean isInWave) {
    }

    /** Records the server tick and whether it ran inside the entity wave, for every tick it gets. */
    private class Probe extends Pig {
        final List<ProbeTick> ticks = Collections.synchronizedList(new ArrayList<>());

        Probe() {
            super(EntityTypes.PIG, EntityTickTaskChecks.this.level);
        }

        @Override
        public void tick() {
            this.ticks.add(new ProbeTick(EntityTickTaskChecks.this.server.getTickCount(),
                    EntityTickTaskChecks.this.ownership.isActive()));
            super.tick();
        }

        /** How this probe ticked during that server tick: one entry per tick it got, true for the wave. */
        List<Boolean> at(int serverTick) {
            synchronized (this.ticks) {
                return this.ticks.stream().filter(tick -> tick.serverTick == serverTick).map(ProbeTick::isInWave)
                        .toList();
            }
        }
    }

    /** Spawns another probe in its second tick: from inside the wave, on whichever thread runs that tick. */
    private final class Spawner extends Probe {
        /** Null until then. */
        private @Nullable Probe child;

        /** The server's tick then. */
        private int childSpawnedAt;
        private boolean isChildFromWave;

        @Override
        public void tick() {
            if (this.child == null && !this.ticks.isEmpty()) {
                this.spawnChild();
            }
            super.tick();
        }

        private void spawnChild() {
            Probe spawned = new Probe();
            this.childSpawnedAt = EntityTickTaskChecks.this.server.getTickCount();
            this.isChildFromWave = EntityTickTaskChecks.this.ownership.isActive();
            spawned.setPos(this.getX() + 2, this.getY(), this.getZ());
            check(EntityTickTaskChecks.this.level.addFreshEntity(spawned), "could not spawn from the wave");
            this.child = spawned;
        }

        Probe child() {
            return Objects.requireNonNull(this.child, "the spawner has not spawned yet");
        }
    }

    private final ServerLevel level;
    private final MinecraftServer server;
    private final EntityOwnership ownership = LiveServer.vanadium().ownership();
    private final EntityTickTasks<Entity> tasks = LiveServer.vanadium().frame().entities().tasks();
    private final Spawner spawner;
    private final Probe plain;
    private final ArmorStand stand;

    /** The server's tick when the three were added. */
    private int addedAt;

    EntityTickTaskChecks(ServerLevel level) {
        this.level = level;
        this.server = level.getServer();
        this.spawner = new Spawner();
        this.plain = new Probe();
        this.stand = new ArmorStand(EntityTypes.ARMOR_STAND, level);
    }

    void schedule(TickedChecks checks) {
        checks.then("which entities tick in the wave", this::checkSerialTypes);
        this.scheduleSpawning(checks);
        this.scheduleSerialRules(checks);
        this.scheduleLeaving(checks);
    }

    private void checkSerialTypes() {
        EntityStage stage = LiveServer.vanadium().frame().entities();
        check(stage.requiresSerial(Fixtures.create(this.level, EntityTypes.TNT))
                && !stage.requiresSerial(Fixtures.create(this.level, EntityTypes.ZOMBIE)),
                "TNT ticks in the wave, or a zombie does not");
        for (EntityType<?> type : PARALLEL_PROJECTILES) {
            check(!stage.requiresSerial(Fixtures.create(this.level, type)), type + " should tick in the wave");
        }
        for (EntityType<?> type : SERIAL_PROJECTILES) {
            check(stage.requiresSerial(Fixtures.create(this.level, type)), type + " must remain serial");
        }

        Arrow ofAMod = new Arrow(EntityTypes.ARROW, this.level) {
        };
        check(stage.requiresSerial(ofAMod), "a mod's kind of arrow must remain serial");
    }

    private void scheduleSpawning(TickedChecks checks) {
        checks.forceChunks("entity tasks", this.level, List.of(CHUNK));
        checks.await("the chunk stage to tick the chunk", 20, () -> this.ticksChunk(true));

        checks.then("spawn probes", () -> {
            this.add(this.spawner, 0);
            this.add(this.plain, 3);
            this.add(this.stand, 5);
            this.addedAt = this.server.getTickCount();
        });

        checks.then("an entity added between ticks ticks once next tick, in the wave", () -> {
            check(this.server.getTickCount() == this.addedAt + 1, "a tick without its step");
            this.checkInWave(this.spawner, "spawner");
            this.checkInWave(this.plain, "plain");
            check(Boolean.FALSE.equals(this.tasks.isSerial(this.plain))
                    && Boolean.FALSE.equals(this.tasks.isSerial(this.stand)), "probes are not wave tasks");
        });

        checks.await("the spawner to spawn from the wave", 10, () -> this.spawner.child != null);

        checks.then("an entity spawned during the wave did not tick that tick", () -> {
            int spawnedAt = this.spawner.childSpawnedAt;
            check(this.spawner.isChildFromWave, "the spawn did not happen inside the wave");
            check(spawnedAt == this.server.getTickCount() - 1, "spawn tick bookkeeping is off");
            Probe child = this.spawner.child();
            check(child.ticks.stream().allMatch(tick -> tick.serverTick > spawnedAt),
                    "the child ticked during its spawn tick");
            this.checkInWave(child, "child, first tick after spawning");
        });

        checks.then("the child ticks exactly once per tick", () -> {
            Probe child = this.spawner.child();
            this.checkInWave(child, "child, second tick");
            this.checkInWave(this.spawner, "spawner");
            child.discard();
        });
    }

    /**
     * Whether the chunk stage has the fixture's chunk among its cached positions, or hasn't, and vanilla would visit
     * the same ones. A ticket that changes after the stage makes them differ for a tick.
     */
    private boolean ticksChunk(boolean expected) {
        ServerChunkCache source = this.level.getChunkSource();
        LongSet visited = new LongOpenHashSet();
        source.chunkMap.getDistanceManager().forEachEntityTickingChunk(visited::add);
        long[] positions = ((ChunkStageAccess) source).vanadium$chunkStage().cachedPositions();
        LongSet cached = new LongOpenHashSet(positions);
        check(cached.size() == positions.length, "the chunk stage ticks a chunk twice");
        return cached.equals(visited) && cached.contains(CHUNK.pack()) == expected;
    }

    private void add(Entity entity, int offsetX) {
        int x = CENTER.getX() + offsetX;
        int y = this.level.getHeight(Heightmap.Types.MOTION_BLOCKING, x, CENTER.getZ());
        entity.setPos(x + 0.5, y, CENTER.getZ() + 0.5);
        check(this.level.addFreshEntity(entity), "could not add " + entity);
    }

    private void checkInWave(Probe probe, String what) {
        List<Boolean> seen = probe.at(this.server.getTickCount());
        check(seen.equals(List.of(true)), what + ": expected one wave tick, got " + seen);
    }

    private void checkSerial(Probe probe, String what) {
        List<Boolean> seen = probe.at(this.server.getTickCount());
        check(seen.equals(List.of(false)), what + ": expected one serial tick, got " + seen);
    }

    private static void setSerialTypes(String... types) {
        Vanadium.config().serialEntityTypes = List.of(types);
        Vanadium.config().validate();
    }

    /** The configuration is asked for anew in each step: a reload replaces it. */
    private void scheduleSerialRules(TickedChecks checks) {
        checks.then("a removed entity stops ticking and loses its task", () -> {
            Probe removed = this.spawner.child();
            check(removed.at(this.server.getTickCount()).isEmpty(), "removed child still ticked");
            check(this.tasks.isSerial(removed) == null, "removed child kept its task");
            setSerialTypes("minecraft:pig"); // Applies from the next tick on.
        });

        checks.then("a serial type rule moves pigs to the serial path", () -> {
            this.checkSerial(this.plain, "plain under a pig rule");
            this.checkSerial(this.spawner, "spawner under a pig rule");
            check(Boolean.TRUE.equals(this.tasks.isSerial(this.plain)), "plain's task is not serial");
            check(LiveServer.runCommand(this.server, "vanadium reload") == 1, "reload failed");
            check(Vanadium.config().serialEntityTypes.isEmpty(), "the live config file has serial entity rules");
        });

        checks.then("reload restores the wave", () -> {
            this.checkInWave(this.plain, "plain after reload");
            setSerialTypes("minecraft:armor_stand");
        });

        checks.then("an armor stand rule leaves pigs in the wave", () -> {
            this.checkInWave(this.plain, "plain under an armor stand rule");
            check(Boolean.TRUE.equals(this.tasks.isSerial(this.stand)), "the armor stand is not serial");
            check(this.spawner.startRiding(this.plain, true, false)
                    && this.stand.startRiding(this.spawner, true, false),
                    "the armor stand could not ride a pig on a pig");
        });

        checks.then("a serial passenger moves the whole tree to the serial path", () -> {
            check(this.stand.getRootVehicle() == this.plain, "the armor stand dismounted by itself");
            this.checkSerial(this.plain, "plain carrying a pig with a serial passenger");
            this.spawner.stopRiding();
        });

        checks.then("dismounting returns the vehicle to the wave", () -> {
            this.checkInWave(this.plain, "plain after the dismount");
            setSerialTypes();
            Vanadium.config().parallelEntities = false;
        });

        checks.then("the disabled path ticks every entity once, outside the wave", () -> {
            this.checkSerial(this.plain, "plain with parallel entities off");
            check(this.tasks.memberCount() == 0, "the disabled path kept tasks");
            Vanadium.config().parallelEntities = true;
        });
    }

    private void scheduleLeaving(TickedChecks checks) {
        checks.then("re-enabling rescans the tick list", () -> {
            this.checkInWave(this.plain, "plain after re-enabling");
            check(Boolean.FALSE.equals(this.tasks.isSerial(this.spawner)), "spawner lost after the rescan");
            check(this.level.setChunkForced(CHUNK.x(), CHUNK.z(), false), "could not unforce the fixture chunk");
        });

        checks.await("the chunk stage to leave the chunk out", 100, () -> this.ticksChunk(false));
        // The tick list drops them when their section stops ticking; the next dispatch drops their tasks.
        checks.await("entities in a chunk that stops ticking to leave the wave", 100, () ->
                !this.level.isPositionEntityTicking(CENTER) && this.tasks.isSerial(this.spawner) == null
                        && this.tasks.isSerial(this.plain) == null);

        checks.then("entities outside ticking chunks do not tick", () -> {
            int tick = this.server.getTickCount();
            check(this.spawner.at(tick).isEmpty() && this.plain.at(tick).isEmpty(),
                    "entity in a stopped chunk ticked");
            for (Entity entity : List.of(this.spawner, this.plain, this.stand)) {
                entity.discard();
            }
        });
    }
}
