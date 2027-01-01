package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.damagesource.DamageSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.monster.Enemy;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.LongAdder;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The hostile part of {@link Survival}: a lit shelter where zombies hunt the {@link Visitor}, and a dark room in which
 * Minecraft's natural spawning finds places by day. What spawns naturally there and elsewhere in the level is removed
 * again, the oldest first, so that the mob cap never ends the spawning. Server thread, except for the notes.
 */
final class Monsters {
    /** In blocks, inside. */
    private static final int SHELTER = 9;
    private static final int ROOM = 16;
    private static final int HEIGHT = 3;

    private static final int ZOMBIES = 4;

    /** Below the mob cap of a single player, which is 70. */
    private static final int MAX_WILD = 40;

    private final ServerLevel level;
    private final Site shelter;
    private final Site room;
    private final List<Zombie> zombies = new ArrayList<>();

    /** Who didn't spawn naturally. */
    private final Set<UUID> placed = ConcurrentHashMap.newKeySet();

    /** Those since the last tick. */
    private final Queue<Mob> arrivals = new ConcurrentLinkedQueue<>();

    /** Those that spawned naturally, the oldest first. */
    private final Deque<Mob> wild = new ArrayDeque<>();
    private final LongAdder hits = new LongAdder();

    /** Since {@link #begin}. */
    private long hitsBefore;
    private long spawns;
    private long removals;

    /** Both with the north-west corner above the ground. */
    Monsters(ServerLevel level, BlockPos shelter, BlockPos room) {
        this.level = level;
        this.shelter = new Site(level, shelter, SHELTER + 2, SHELTER + 2);
        this.room = new Site(level, room, ROOM + 2, ROOM + 2);
    }

    /** The outer width of a building, in blocks. */
    static int shelterWidth() {
        return SHELTER + 2;
    }

    static int roomWidth() {
        return ROOM + 2;
    }

    List<Site> sites() {
        return List.of(this.shelter, this.room);
    }

    /** Where the visitor stands. */
    Vec3 middleOfShelter() {
        int middle = 1 + SHELTER / 2;
        return Vec3.atBottomCenterOf(this.shelter.at(middle, 0, middle));
    }

    void build() {
        this.shelter.placeRoom(SHELTER, HEIGHT, SHELTER, Blocks.STONE.defaultBlockState());
        int middle = 1 + SHELTER / 2;
        // Nothing spawns in the light, and nothing burns under a roof.
        this.shelter.place(middle, HEIGHT, middle, Blocks.GLOWSTONE.defaultBlockState());
        this.room.placeRoom(ROOM, HEIGHT, ROOM, Blocks.STONE.defaultBlockState());

        for (int i = 0; i < ZOMBIES; i++) {
            Zombie zombie = this.shelter.createMob(EntityTypes.ZOMBIE, i % 2 == 0 ? 2 : SHELTER - 1,
                    i / 2 == 0 ? 2 : SHELTER - 1);
            this.placed.add(zombie.getUUID());
            check(this.level.addFreshEntity(zombie), "a zombie was not added");
            this.zombies.add(zombie);
        }
    }

    /** An entity came into some level. Any thread. */
    void noteArrival(Entity entity, ServerLevel level) {
        if (level == this.level && entity instanceof Enemy && entity instanceof Mob mob
                && !this.placed.contains(mob.getUUID())) {
            this.arrivals.add(mob);
        }
    }

    /** Somebody was hurt. Any thread. */
    void noteDamage(LivingEntity entity, DamageSource source) {
        if (entity instanceof ServerPlayer && source.getEntity() instanceof Enemy) {
            this.hits.increment();
        }
    }

    void begin() {
        this.hitsBefore = this.hits.sum();
        this.spawns = 0;
        this.removals = 0;
    }

    void endTick() {
        for (Mob mob = this.arrivals.poll(); mob != null; mob = this.arrivals.poll()) {
            this.wild.add(mob);
            this.spawns++;
        }
        if (this.wild.size() <= MAX_WILD) {
            return;
        }

        this.wild.removeIf(Mob::isRemoved);
        while (this.wild.size() > MAX_WILD) {
            this.wild.remove().discard();
            this.removals++;
        }
    }

    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("zombiesInTheShelter", this.zombies.stream().filter(Zombie::isAlive).count());
        json.addProperty("hitsOnPlayers", this.hits.sum() - this.hitsBefore);
        json.addProperty("naturalSpawns", this.spawns);
        json.addProperty("naturalMonstersAtTheEnd", this.wild.stream().filter(Mob::isAlive).count());
        json.addProperty("naturalMonstersRemoved", this.removals);
        return json;
    }

    void checkWorked(JsonObject report) {
        check(report.get("naturalSpawns").getAsLong() > 0, "no monster spawned naturally");
    }
}
