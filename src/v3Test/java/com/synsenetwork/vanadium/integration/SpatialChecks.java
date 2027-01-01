package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.spatial.CrowdMemberAccess;
import com.synsenetwork.vanadium.spatial.SectionCrowd;
import com.synsenetwork.vanadium.spatial.SectionCrowdAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySelector;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.UUID;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A crowd at a corner of four chunks with negative coordinates: animals, a boat, a happy ghast that is larger than a
 * cell, and a connected player. While they move, grow, cross sections, change dimension, unload and come back, the
 * level's box queries find whom vanilla's own list of each section has in the box, in the same order.
 *
 * <p>The reference reads {@code EntitySection.getEntities()}, which no mixin changes, and tests every box. Each
 * comparison runs at the end of a tick, when nothing moves.
 */
final class SpatialChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Of a section, in blocks from the floor. Out of sight of whoever stays with the other checks. */
    private static final Vec3 CORNER = new Vec3(-320, 0, -320);

    /** In the section that begins at the corner, away from its borders. */
    private static final Vec3 PLAYER = CORNER.add(6.5, 0, 6.5);
    private static final Vec3 BOAT = CORNER.add(8.5, 0, 8.5);

    /** Across the borders on all axes: it is 4 blocks wide and high, and a section begins 12 blocks above the floor. */
    private static final Vec3 GHAST = CORNER.add(-1, 10, -1);

    /** In the void of the End, in the chunk that {@link IndependenceChecks} keeps loaded. */
    private static final Vec3 IN_THE_END = new Vec3(328.5, 72, 328.5);

    /** In one section, and so many that it is still crowded once some have walked out of it. */
    private static final int CROWD = 2 * SectionCrowd.CROWDED;

    /** The crowd's square, in blocks from the corner on both axes. */
    private static final double CROWD_START = 2.0;
    private static final double CROWD_END = 12.0;

    /** On all sides of the corner, and up to so many blocks from it on each axis. */
    private static final int STRAGGLERS = 12;
    private static final double STRAGGLER_DISTANCE = 3.0;

    /** Around the crowd, for random queries and for whoever is left. In blocks. */
    private static final double SURROUNDINGS = 24.0;
    private static final int RANDOM_QUERIES = 100;

    /** Of comparisons, in a tick each. */
    private static final int ROUNDS = 40;

    /** What a mob with turns of its own asks for beyond its box, in blocks. */
    private static final double COLLIDER_DISTANCE = 1.0;

    private static final double SAME_PLACE = 0.01;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private final MinecraftServer server;
    private final ServerLevel level;
    private final ServerLevel end;
    private final IndependenceChecks independence;
    private final EntitySectionStorage<Entity> storage;
    private final int groundY;
    private final List<ChunkPos> chunks = new ArrayList<>();
    private final SplittableRandom random = new SplittableRandom(5);

    /** All but the player. */
    private final List<Entity> crowd = new ArrayList<>();

    /** One in the crowded section. */
    private Cow cow;

    /** From {@link #begin} on. */
    private ServerPlayer player;
    private ClientView view;
    private Vec3 home = Vec3.ZERO;

    private int rounds;

    /** How often something that can be collided with was near an animal. */
    private int collisions;

    SpatialChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;

        PersistentEntitySectionManager<Entity> manager =
                Reflection.get(Reflection.field(ServerLevel.class, "entityManager"), this.level);
        this.storage = Reflection.get(Reflection.field(PersistentEntitySectionManager.class, "sectionStorage"),
                manager);
        ChunkPos last = ChunkPos.containing(BlockPos.containing(CORNER));
        for (int x = last.x() - 1; x <= last.x(); x++) {
            for (int z = last.z() - 1; z <= last.z(); z++) {
                this.chunks.add(new ChunkPos(x, z));
            }
        }
    }

    /** After all others that use the clients of {@link IndependenceChecks}. */
    void schedule(TickedChecks checks) {
        checks.then("crowd: bring a player and load its chunks", this::begin);
        checks.await("crowd: the player is there and the chunks tick", LIMIT, () ->
                this.isPlayerAt(this.onGround(PLAYER)) && this.areChunksTicking());
        checks.then("crowd: add it", this::addCrowd);
        checks.await("crowd: queries find whom vanilla's lists have while it moves", LIMIT, () -> {
            this.compareAll();
            this.rounds++;
            return this.rounds >= ROUNDS;
        });

        checks.then("crowd: queries follow changes within a tick", () -> {
            check(this.collisions > 0, "no animal was near the boat or the ghast, so nothing was compared for them");
            this.followsSize();
            this.followsSections();
            this.followsDimensions();
        });
        this.scheduleReload(checks);
        checks.then("crowd: remove it", () -> {
            this.crowd.forEach(Entity::discard);
            this.forceChunks(false);
        });
    }

    /** The live entities are gone with their chunks, and others with the same UUIDs come back. */
    private void scheduleReload(TickedChecks checks) {
        checks.then("crowd: leave it alone", () -> {
            this.teleportPlayer(this.home);
            this.forceChunks(false);
        });
        checks.await("crowd: it is unloaded", LIMIT, () -> this.isPlayerAt(this.home)
                && this.crowd.stream().allMatch(Entity::isRemoved));
        checks.then("crowd: nothing is left of it", () -> {
            for (Entity entity : this.crowd) {
                check(!isInGrid(entity), () -> entity + " is unloaded and still in a grid");
            }
            check(this.level.getEntities((Entity) null, this.surroundings(), this.crowd::contains).isEmpty(),
                    "an unloaded entity was found");
            this.forceChunks(true);
        });

        checks.await("crowd: it is loaded again", LIMIT, () -> this.areChunksTicking()
                && this.crowd.stream().allMatch(entity -> this.level.getEntity(entity.getUUID()) != null));
        checks.then("crowd: queries find those that came back", () -> {
            List<UUID> uuids = this.crowd.stream().map(Entity::getUUID).toList();
            this.crowd.clear();
            for (UUID uuid : uuids) {
                this.crowd.add(Objects.requireNonNull(this.level.getEntity(uuid)));
            }
            this.compareAll();
        });
    }

    private void begin() {
        this.view = this.independence.clients().getFirst().view();
        this.player = this.server.getPlayerList().getPlayers().stream()
                .filter(candidate -> candidate.getId() == this.view.player()).findFirst().orElseThrow();
        this.home = this.player.position();
        this.forceChunks(true);
        this.teleportPlayer(this.onGround(PLAYER));
    }

    private void teleportPlayer(Vec3 to) {
        check(this.player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "the player was not placed");
    }

    private boolean isPlayerAt(Vec3 spot) {
        this.view.checkConnected();
        return this.view.status() == ClientView.Status.READY
                && this.view.placement().position().distanceTo(spot) < SAME_PLACE
                && this.player.position().distanceTo(spot) < SAME_PLACE;
    }

    /** Not setChunkForced, which waits for the chunk. */
    private void forceChunks(boolean forced) {
        for (ChunkPos chunk : this.chunks) {
            this.level.getChunkSource().updateChunkForced(chunk, forced);
        }
    }

    private boolean areChunksTicking() {
        return this.chunks.stream().allMatch(chunk ->
                this.level.isPositionEntityTicking(chunk.getMiddleBlockPosition(this.groundY)));
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private void addCrowd() {
        for (int i = 0; i < CROWD; i++) {
            EntityType<? extends Animal> type = i % 2 == 0 ? EntityTypes.COW : EntityTypes.PIG;
            this.add(type, CORNER.add(this.random.nextDouble(CROWD_START, CROWD_END), 0,
                    this.random.nextDouble(CROWD_START, CROWD_END)));
        }
        this.cow = (Cow) this.crowd.getFirst();
        for (int i = 0; i < STRAGGLERS; i++) {
            this.add(EntityTypes.PIG, CORNER.add(
                    this.random.nextDouble(-STRAGGLER_DISTANCE, STRAGGLER_DISTANCE), 0,
                    this.random.nextDouble(-STRAGGLER_DISTANCE, STRAGGLER_DISTANCE)));
        }

        this.add(EntityTypes.OAK_BOAT, BOAT);
        Mob ghast = this.add(EntityTypes.HAPPY_GHAST, GHAST);
        ghast.setNoAi(true);
        ghast.setNoGravity(true);
        check(this.sectionOf(this.player).vanadium$crowd().hasGrid(), "the crowded section has no grid");
    }

    private <T extends Entity> T add(EntityType<T> type, Vec3 spot) {
        T entity = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
        entity.snapTo(this.onGround(spot), 0, 0);
        if (entity instanceof Mob mob) {
            mob.setPersistenceRequired();
        }
        check(this.level.addFreshEntity(entity), () -> entity + " was not added");
        this.crowd.add(entity);
        return entity;
    }

    /** What is listed there doesn't say whether the grid answers, so this asks it as well. */
    private void compareAll() {
        int answers = 0;
        for (Entity entity : this.crowd) {
            AABB box = entity.getBoundingBox();
            this.compare(box);
            this.comparePushing(entity);
            boolean isAnswered = this.sectionOf(entity).vanadium$crowd().query(box, _ -> Continuation.CONTINUE) != null;
            answers += isAnswered ? 1 : 0;
        }
        check(answers >= SectionCrowd.SPARSE, "the grid answered only " + answers + " queries");

        if (this.player.position().distanceTo(this.onGround(PLAYER)) < SURROUNDINGS) {
            this.comparePushing(this.player);
            check(this.level.getEntitiesOfClass(ServerPlayer.class, this.player.getBoundingBox())
                    .contains(this.player), "the player was not found");
        }
        for (int i = 0; i < RANDOM_QUERIES; i++) {
            Vec3 middle = this.onGround(CORNER).add(this.random.nextDouble(-SURROUNDINGS, SURROUNDINGS),
                    this.random.nextDouble(-2, 16), this.random.nextDouble(-SURROUNDINGS, SURROUNDINGS));
            this.compare(AABB.ofSize(middle, this.random.nextDouble(8), this.random.nextDouble(8),
                    this.random.nextDouble(8)));
        }
    }

    private void compare(AABB box) {
        List<Entity> expected = this.scan(box);
        checkSame(expected, this.level.getEntities((Entity) null, box, _ -> true), box);

        // One test that knows its class, one that only knows its type, and one that hardly anybody passes.
        checkSame(expected.stream().filter(Cow.class::isInstance).toList(),
                this.level.getEntities(EntityTypeTest.forClass(Cow.class), box, _ -> true), box);
        checkSame(expected.stream().filter(entity -> entity.getType() == EntityTypes.PIG).toList(),
                this.level.getEntities(EntityTypes.PIG, box, _ -> true), box);
        checkSame(expected.stream().filter(ServerPlayer.class::isInstance).toList(),
                this.level.getEntitiesOfClass(ServerPlayer.class, box, _ -> true), box);
    }

    /** What the server thread asks for each mob that has turns of its own. */
    private void comparePushing(Entity entity) {
        AABB box = entity.getBoundingBox();
        Predicate<Entity> isOther = other -> other != entity;
        checkSame(this.scan(box).stream().filter(isOther.and(EntitySelector.pushableBy(entity))).toList(),
                this.level.getPushableEntities(entity, box), box);

        AABB near = box.inflate(COLLIDER_DISTANCE);
        Predicate<Entity> isSolid = EntitySelector.NO_SPECTATORS.and(entity::canCollideWith);
        List<Entity> colliders = this.scan(near).stream().filter(isOther.and(isSolid)).toList();
        checkSame(colliders, this.level.getEntities(entity, near, isSolid), near);
        check(this.level.getEntityCollisions(entity, near).size() == colliders.size(),
                () -> entity + " collides with others than " + colliders);
        this.collisions += colliders.size();
    }

    /** Vanilla's scan: the sections that it visits for the box, and the boxes of everybody in their lists. */
    private List<Entity> scan(AABB box) {
        List<Entity> found = new ArrayList<>();
        this.storage.forEachAccessibleNonEmptySection(box, section -> {
            section.getEntities().filter(entity -> entity.getBoundingBox().intersects(box)).forEach(found::add);
            return Continuation.CONTINUE;
        });
        return found;
    }

    private static void checkSame(List<? extends Entity> expected, List<? extends Entity> found, AABB box) {
        check(found.equals(expected), () -> "in " + box + " there are " + expected + ", but a query found " + found);
    }

    /** The box changes, and the position doesn't. */
    private void followsSize() {
        double height = this.cow.getBbHeight();
        this.cow.setBaby(true);
        check(this.cow.getBbHeight() < height, "a calf is as large as a cow");
        this.compareAll();
        this.cow.setBaby(false);
        this.compareAll();

        // Larger than any animal, and back.
        AABB box = this.cow.getBoundingBox();
        this.cow.setBoundingBox(box.inflate(5));
        this.compareAll();
        check(this.level.getEntities((Entity) null, box.move(0, 4, 0)).contains(this.cow), "a large box was missed");
        this.cow.setBoundingBox(box);
        this.compareAll();
    }

    /** To the other side of each border, and back to the end of the crowded section's list. */
    private void followsSections() {
        Vec3 before = this.cow.position();
        for (Vec3 beyond : List.of(new Vec3(-2, 0, 2), new Vec3(2, 0, -2), new Vec3(2, 13, 2), new Vec3(-2, 13, -2))) {
            this.cow.setPos(this.onGround(CORNER.add(beyond)));
            this.compareAll();
            check(this.scan(this.cow.getBoundingBox()).contains(this.cow), "the cow is not where it was put");
            this.cow.setPos(before);
            this.compareAll();
        }
    }

    private void followsDimensions() {
        Mob traveller = this.add(EntityTypes.PIG, PLAYER);
        check(isInGrid(traveller), "the pig is not in the crowd's grid");
        Entity arrived = traveller.teleport(new TeleportTransition(this.end, IN_THE_END, Vec3.ZERO, 0, 0,
                TeleportTransition.DO_NOTHING));
        this.crowd.remove(traveller);
        check(arrived != null && arrived.level() == this.end, "the pig did not arrive in the End");
        check(!isInGrid(traveller), "the pig is still in the grid of the level that it left");
        check(this.end.getEntities((Entity) null, arrived.getBoundingBox()).contains(arrived),
                "the pig was not found in the End");
        this.compareAll();
        arrived.discard();
    }

    private static boolean isInGrid(Entity entity) {
        return ((CrowdMemberAccess) entity).vanadium$crowdMember() != null;
    }

    @SuppressWarnings("unchecked")
    private SectionCrowdAccess<Entity> sectionOf(Entity entity) {
        EntitySection<Entity> section = this.storage.getSection(SectionPos.asLong(entity.blockPosition()));
        return (SectionCrowdAccess<Entity>) Objects.requireNonNull(section, () -> "no section has " + entity);
    }

    private AABB surroundings() {
        return AABB.ofSize(this.onGround(CORNER), 2 * SURROUNDINGS, 2 * SURROUNDINGS, 2 * SURROUNDINGS);
    }
}
