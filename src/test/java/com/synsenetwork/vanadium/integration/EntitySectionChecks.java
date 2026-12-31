package com.synsenetwork.vanadium.integration;

import com.google.common.collect.Lists;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.spawning.SpawnPreparation;
import net.caffeinemc.mods.lithium.common.entity.PositionedEntityTrackingSection;
import net.caffeinemc.mods.lithium.common.world.ChunkAwareEntityIterable;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LocalMobCapCalculator;
import net.minecraft.world.level.NaturalSpawner;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The live section storage is served by Vanadium's index: queries across chunk and section boundaries on both sides of
 * zero, Lithium's per-section position, and Lithium's chunk-aware spawn counting, which would otherwise iterate
 * vanilla's (empty) section map.
 */
final class EntitySectionChecks {
    private static final List<ChunkPos> CHUNKS =
            List.of(new ChunkPos(-1, -1), new ChunkPos(-1, 0), new ChunkPos(0, -1), new ChunkPos(0, 0));

    /** Spawnable chunks, for the caps: as many as around one player. */
    private static final int CHUNK_COUNT = 289;
    private static final Field SECTIONS = Reflection.field(EntitySectionStorage.class, "sections");
    private static final Field SECTION_IDS = Reflection.field(EntitySectionStorage.class, "sectionIds");

    private final ServerLevel level;
    private final ServerChunkCache source;
    private final EntitySectionStorage<Entity> storage;
    private final NaturalSpawner.ChunkGetter spawnChunks;
    private final List<Zombie> zombies = new ArrayList<>();

    EntitySectionChecks(ServerLevel level) {
        this.level = level;
        this.source = level.getChunkSource();
        this.storage = Fixtures.sectionStorage(level);
        this.spawnChunks = (key, consumer) -> consumer.accept(level.getChunk(ChunkPos.getX(key), ChunkPos.getZ(key)));
    }

    void run() {
        try {
            for (ChunkPos chunk : CHUNKS) {
                this.level.setChunkForced(chunk.x(), chunk.z(), true);
                this.level.getChunk(chunk.x(), chunk.z());
            }
            this.addZombies();
            check(this.zombies.stream().noneMatch(Zombie::isPersistenceRequired),
                    "fixture zombies must count toward spawning");

            // Full chunks make their sections accessible (tracked or ticking) once the status change lands.
            Fixtures.awaitChunks(this.level, this::isAccessible, () -> "fixture sections did not become accessible");
            // Spawn counting (through C2ME's filter) only sees entities in chunks C2ME simulates; forced chunks become
            // simulated once their ticket levels propagate, which can lag the sections becoming accessible.
            Fixtures.awaitChunks(this.level, this::isSimulated,
                    () -> "fixture chunks did not become simulated for spawn counting");

            this.checkStorage();
            this.checkQueries();
            this.checkSpawnCounts();
        } finally {
            for (Zombie zombie : this.zombies) {
                if (!zombie.isRemoved()) {
                    zombie.discard();
                }
            }
            for (ChunkPos chunk : CHUNKS) {
                this.level.setChunkForced(chunk.x(), chunk.z(), false);
            }
        }

        System.out.println("ENTITY_SECTION_CHECKS_PASSED");
    }

    /** They straddle X/Z zero and a section boundary in Y (112). */
    private void addZombies() {
        for (double x : new double[]{-7.5, -0.5, 0.5, 9.5}) {
            for (double z : new double[]{-9.5, -0.5, 0.5, 6.5}) {
                for (double y : new double[]{110, 114}) {
                    Zombie zombie = Objects.requireNonNull(
                            EntityTypes.ZOMBIE.create(this.level, EntitySpawnReason.COMMAND));
                    zombie.setPos(x, y, z);
                    zombie.setNoGravity(true);
                    zombie.setNoAi(true);
                    check(this.level.addFreshEntity(zombie), "zombie was not added");
                    this.zombies.add(zombie);
                }
            }
        }
    }

    private boolean isAccessible() {
        for (Zombie zombie : this.zombies) {
            EntitySection<Entity> section = this.storage.getSection(SectionPos.asLong(zombie.blockPosition()));
            if (section == null || !section.getStatus().isAccessible()) {
                return false;
            }
        }
        return true;
    }

    private boolean isSimulated() {
        Predicate<Entity> filter = SpawnCountChecks.c2meFilter(
                SpawnPreparation.capture(0, this.level, this.spawnChunks, this.caps()));
        return filter == null || this.zombies.stream().allMatch(filter);
    }

    private LocalMobCapCalculator caps() {
        return new LocalMobCapCalculator(this.source.chunkMap);
    }

    private void checkStorage() {
        Map<?, ?> sections = Reflection.get(SECTIONS, this.storage);
        check(sections.isEmpty(), "vanilla section map is in use");
        Collection<?> ids = Reflection.get(SECTION_IDS, this.storage);
        check(ids.isEmpty(), "vanilla sorted section keys are in use");
        for (Zombie zombie : this.zombies) {
            this.checkSectionOf(zombie);
        }
    }

    private void checkSectionOf(Zombie zombie) {
        long key = SectionPos.asLong(zombie.blockPosition());
        SectionPos pos = SectionPos.of(key);
        EntitySection<Entity> section = this.storage.getSection(key);
        check(section != null && section.getEntities().anyMatch(entity -> entity == zombie),
                "zombie missing from section " + pos);
        check(section.getStatus().isAccessible(), "fixture section " + pos + " is not accessible");
        check(this.storage.getOrCreateSection(key) == section, "getOrCreateSection replaced an existing section");
        if (section instanceof PositionedEntityTrackingSection positioned) {
            check(positioned.lithium$getPos() == key,
                    "Lithium section position " + positioned.lithium$getPos() + " != " + key);
        }

        long chunk = ChunkPos.pack(pos.x(), pos.z());
        check(this.storage.getExistingSectionsInChunk(chunk).anyMatch(existing -> existing == section),
                "chunk stream lost section " + pos);
        check(this.storage.getExistingSectionPositionsInChunk(chunk).anyMatch(existing -> existing == key),
                "chunk keys lost " + pos);
        check(this.storage.getAllChunksWithExistingSections().contains(chunk),
                "chunk set lost " + ChunkPos.unpack(chunk));
    }

    private void checkQueries() {
        for (AABB box : List.of(new AABB(-12, 100, -12, 12, 130, 12), new AABB(-1, 113, -1, 1, 116, 1),
                new AABB(-8, 109, -10, -7, 111, -9))) {
            Set<Entity> expected = Lists.newArrayList(this.level.getAllEntities()).stream()
                    .filter(entity -> entity.getBoundingBox().intersects(box)).collect(Collectors.toSet());
            List<Entity> found = this.level.getEntities((Entity) null, box, _ -> true);
            Set<Entity> actual = Set.copyOf(found);
            check(found.size() == actual.size(), "box query " + box + " visited an entity twice");
            check(actual.equals(expected),
                    "box query " + box + ": " + found.size() + " entities, brute force " + expected.size());

            List<Zombie> typed = this.level.getEntities(EntityTypeTest.forClass(Zombie.class), box, _ -> true);
            Set<Zombie> inside = this.zombies.stream().filter(zombie -> zombie.getBoundingBox().intersects(box))
                    .collect(Collectors.toSet());
            check(Set.copyOf(typed).equals(inside), "typed query " + box + " differs");
        }
    }

    private void checkSpawnCounts() {
        List<Entity> visible = Lists.newArrayList(this.level.getAllEntities());
        if (this.storage instanceof ChunkAwareEntityIterable<?> iterable) {
            List<EntityAccess> iterated = Lists.newArrayList(iterable.lithium$IterateEntitiesInTrackedSections());
            Set<EntityAccess> distinct = Set.copyOf(iterated);
            check(iterated.size() == distinct.size(), "chunk-aware iteration repeated an entity");
            check(distinct.equals(Set.copyOf(visible)),
                    "chunk-aware iteration (" + iterated.size() + ") differs from visible entities");
        }

        // Through Lithium's redirect (when present) and Vanadium's count hook, against vanilla's visible entities.
        NaturalSpawner.SpawnState world =
                NaturalSpawner.createState(CHUNK_COUNT, this.level, this.spawnChunks, this.caps());
        NaturalSpawner.SpawnState reference =
                SpawnPreparation.createState(CHUNK_COUNT, this.level, visible, this.spawnChunks, this.caps());
        check(world.mobCategoryCounts.equals(reference.mobCategoryCounts),
                "spawn counts " + world.mobCategoryCounts + " != " + reference.mobCategoryCounts);
        check(world.mobCategoryCounts.getInt(MobCategory.MONSTER) >= this.zombies.size(),
                "spawn counting missed fixture zombies: " + world.mobCategoryCounts);
    }
}
