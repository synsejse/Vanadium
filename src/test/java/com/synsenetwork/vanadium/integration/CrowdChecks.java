package com.synsenetwork.vanadium.integration;

import com.google.common.collect.Lists;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.entity.CrowdGrid;
import com.synsenetwork.vanadium.entity.CrowdGrids;
import com.synsenetwork.vanadium.entity.CrowdSlot;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Continuation;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.SplittableRandom;
import java.util.stream.Collectors;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Crowded-section grids against the real server: in a pen of wandering animals (one section, indexed), every box query
 * between waves returns exactly what the same query returns with the index off, in the same order, and the set brute
 * force over all entities gives; and a packed crowd pushes apart as far with the index as without it.
 */
final class CrowdChecks {
    /** Section y 12 (192..207): a pen and everything in it stay in one section. */
    static final int FLOOR_Y = 200;

    private static final ChunkPos PEN = new ChunkPos(-40, 40);
    private static final ChunkPos UNINDEXED_PEN = new ChunkPos(-38, 40);
    private static final int WANDERING_MOBS = 48;
    private static final int PUSH_TICKS = 40;
    private static final int EARLY_TICKS = 4;

    private static final Field CROWD_SLOT = Reflection.field(EntitySection.class, "vanadium$crowdSlot");

    /** Between the directions of two pigs that follow each other, in radians: no two have the same. */
    private static final double GOLDEN_ANGLE = 2.399963;

    /** A pig that stands still unless something pushes it. */
    private static final class StillPig extends Pig {
        StillPig(ServerLevel level) {
            super(EntityTypes.PIG, level);
        }

        @Override
        protected void registerGoals() {
        }
    }

    private final ServerLevel level;
    private final List<Mob> crowd = new ArrayList<>();

    /** Rounds of queries that are done. */
    private int rounds;

    /** Ticks since the last round, or since the crowd was packed. */
    private int waited;

    /** Whether the packed crowd's section had a grid. */
    private boolean hadGrid;

    /** The game rule's value before the checks. */
    private int cramming;

    /** The packed crowd's spread after each of the early ticks and after the last, with the index. */
    private final List<Double> spreadsOn = new ArrayList<>();

    /** The same without it. */
    private final List<Double> spreadsOff = new ArrayList<>();

    CrowdChecks(ServerLevel level) {
        this.level = level;
    }

    void schedule(TickedChecks checks) {
        this.scheduleQueries(checks);
        this.schedulePushing(checks);
    }

    private void scheduleQueries(TickedChecks checks) {
        checks.then("force the crowd chunks and build pens", () -> {
            for (ChunkPos pen : List.of(PEN, UNINDEXED_PEN)) {
                check(this.level.setChunkForced(pen.x(), pen.z(), true), "could not force crowd chunk " + pen);
                this.level.getChunk(pen.x(), pen.z());
                buildPen(this.level, pen);
            }
        });

        checks.awaitAsync("crowd chunks to tick entities", 100, () ->
                this.level.isPositionEntityTicking(center(PEN))
                        && this.level.isPositionEntityTicking(center(UNINDEXED_PEN)));
        checks.then("spawn a wandering crowd", this::spawnWandering);
        checks.await("the crowded section to get a grid", 5, () -> this.grid() != null);

        checks.until("queries in a moving crowd match the full scan and brute force", () -> {
            // Let them walk between rounds.
            if (++this.waited < 3) {
                return false;
            }

            this.waited = 0;
            this.checkQueries(new SplittableRandom(this.rounds));
            return ++this.rounds >= 6;
        });
    }

    private static BlockPos center(ChunkPos pen) {
        return pen.getMiddleBlockPosition(FLOOR_Y + 1);
    }

    /** A 12×12 stone floor walled with barriers, inside one entity section. */
    static void buildPen(ServerLevel level, ChunkPos chunk) {
        for (int x = 1; x <= 14; x++) {
            for (int z = 1; z <= 14; z++) {
                level.setBlockAndUpdate(chunk.getBlockAt(x, FLOOR_Y, z), Blocks.STONE.defaultBlockState());
                boolean isWall = x == 1 || z == 1 || x == 14 || z == 14;
                BlockState state = (isWall ? Blocks.BARRIER : Blocks.AIR).defaultBlockState();
                level.setBlockAndUpdate(chunk.getBlockAt(x, FLOOR_Y + 1, z), state);
                level.setBlockAndUpdate(chunk.getBlockAt(x, FLOOR_Y + 2, z), state);
            }
        }
    }

    private void spawnWandering() {
        SplittableRandom random = new SplittableRandom(3);
        BlockPos center = center(PEN);
        for (int i = 0; i < WANDERING_MOBS; i++) {
            EntityType<? extends Mob> type = i % 2 == 0 ? EntityTypes.SHEEP : EntityTypes.PIG;
            Mob mob = Objects.requireNonNull(type.create(this.level, EntitySpawnReason.COMMAND));
            mob.setPos(center.getX() + 0.5 + random.nextDouble(-5, 5), center.getY(),
                    center.getZ() + 0.5 + random.nextDouble(-5, 5));
            this.add(mob);
        }
    }

    private void add(Mob mob) {
        mob.setPersistenceRequired();
        check(this.level.addFreshEntity(mob), "could not add " + mob);
        this.crowd.add(mob);
    }

    /** Of the section that the crowd's first member is in. */
    private @Nullable CrowdGrid<Entity> grid() {
        long key = SectionPos.asLong(this.crowd.getFirst().blockPosition());
        EntitySection<Entity> section = Fixtures.sectionStorage(this.level).getSection(key);
        if (section == null) {
            return null;
        }

        CrowdSlot<Entity> slot = Reflection.get(CROWD_SLOT, section);
        return slot == null ? null : slot.grid();
    }

    /** Between waves: nothing moves while both paths and brute force answer. */
    private void checkQueries(SplittableRandom random) {
        check(this.crowd.size() >= CrowdGrids.THRESHOLD, "too few mobs for a grid: " + this.crowd.size());
        CrowdGrid<Entity> grid = this.grid();
        check(grid != null, "the crowded section lost its grid");
        List<AABB> boxes = this.boxes(random);
        int validated = 0;
        for (AABB box : boxes) {
            this.checkQuery(box);
            if (grid.query(box, _ -> Continuation.CONTINUE) != null) {
                validated++;
            }
        }
        for (Mob mob : this.crowd) {
            List<Entity> indexed = this.level.getPushableEntities(mob, mob.getBoundingBox());
            Vanadium.config().crowdedSectionIndex = false;
            try {
                check(indexed.equals(this.level.getPushableEntities(mob, mob.getBoundingBox())),
                        "pushable entities differ for " + mob);
            } finally {
                Vanadium.config().crowdedSectionIndex = true;
            }
        }
        // Push boxes stay small: between waves no write is open, so the grid answers every one of them itself.
        check(validated >= this.crowd.size(),
                "the grid answered only " + validated + " of " + boxes.size() + " queries");
    }

    /** Those of the crowd, and random ones around it. */
    private List<AABB> boxes(SplittableRandom random) {
        List<AABB> boxes = new ArrayList<>();
        for (Mob mob : this.crowd) {
            boxes.add(mob.getBoundingBox());
        }
        BlockPos center = center(PEN);
        for (int i = 0; i < 150; i++) {
            double x = center.getX() + random.nextDouble(-9, 9);
            double z = center.getZ() + random.nextDouble(-9, 9);
            double radius = random.nextDouble(0, 3);
            boxes.add(new AABB(x - radius, FLOOR_Y + random.nextDouble(0, 2), z - radius,
                    x + radius, FLOOR_Y + 1 + random.nextDouble(0, 3), z + radius));
        }
        return boxes;
    }

    private void checkQuery(AABB box) {
        List<Entity> found = this.level.getEntities((Entity) null, box, _ -> true);
        List<Sheep> sheep = this.level.getEntities(EntityTypeTest.forClass(Sheep.class), box, _ -> true);
        List<Animal> animals = this.level.getEntitiesOfClass(Animal.class, box);
        Vanadium.config().crowdedSectionIndex = false;
        try {
            List<Entity> scanned = this.level.getEntities((Entity) null, box, _ -> true);
            check(found.equals(scanned), "box " + box + ": " + found.size() + " via the grid, " + scanned.size()
                    + " via the scan (or another order)");
            check(sheep.equals(this.level.getEntities(EntityTypeTest.forClass(Sheep.class), box, _ -> true)),
                    "typed query " + box + " differs");
            check(animals.equals(this.level.getEntitiesOfClass(Animal.class, box)),
                    "class query " + box + " differs");
        } finally {
            Vanadium.config().crowdedSectionIndex = true;
        }

        Set<Entity> inside = Lists.newArrayList(this.level.getAllEntities()).stream()
                .filter(entity -> entity.getBoundingBox().intersects(box)).collect(Collectors.toSet());
        Set<Entity> distinct = Set.copyOf(found);
        check(found.size() == distinct.size(), "box " + box + " returned an entity twice");
        check(distinct.equals(inside),
                "box " + box + ": " + found.size() + " entities, brute force " + inside.size());
    }

    private void schedulePushing(TickedChecks checks) {
        checks.then("spawn a packed crowd with the index on", () -> {
            this.discardCrowd();
            // Packed above the threshold, the crowd would also take cramming damage; only pushing is compared.
            this.cramming = this.level.getGameRules().get(GameRules.MAX_ENTITY_CRAMMING);
            this.level.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, 0, this.level.getServer());
            this.spawnPacked(PEN);
        });

        checks.until("the indexed crowd pushes apart", () -> {
            this.hadGrid |= this.grid() != null;
            if (!this.hasPushedApart(this.spreadsOn)) {
                return false;
            }

            check(this.hadGrid, "the packed crowd's section never got a grid");
            this.discardCrowd();
            Vanadium.config().crowdedSectionIndex = false;
            return true;
        });

        checks.then("spawn the same crowd with the index off", () -> this.spawnPacked(UNINDEXED_PEN));

        checks.until("the unindexed crowd pushes apart as far", () -> {
            check(this.grid() == null, "a grid was built with the index off");
            if (!this.hasPushedApart(this.spreadsOff)) {
                return false;
            }

            Vanadium.config().crowdedSectionIndex = true;
            this.level.getGameRules().set(GameRules.MAX_ENTITY_CRAMMING, this.cramming, this.level.getServer());
            this.compareSpreads();
            this.discardCrowd();
            this.level.setChunkForced(PEN.x(), PEN.z(), false);
            this.level.setChunkForced(UNINDEXED_PEN.x(), UNINDEXED_PEN.z(), false);
            return true;
        });
    }

    private void discardCrowd() {
        for (Mob mob : this.crowd) {
            mob.discard();
        }
        this.crowd.clear();
    }

    /** Pigs (a few more than an indexed section needs) within 0.3 blocks of the pen's centre, at fixed offsets. */
    private void spawnPacked(ChunkPos pen) {
        BlockPos center = center(pen);
        int count = CrowdGrids.THRESHOLD + 6;
        for (int i = 0; i < count; i++) {
            Mob pig = new StillPig(this.level);
            double angle = i * GOLDEN_ANGLE;
            double radius = 0.05 + 0.25 * i / count;
            pig.setPos(center.getX() + 0.5 + radius * Math.cos(angle), center.getY(),
                    center.getZ() + 0.5 + radius * Math.sin(angle));
            this.add(pig);
        }
        this.waited = 0;
    }

    /** Notes the crowd's spread after the early ticks and the last one. True after the last. */
    private boolean hasPushedApart(List<Double> spreads) {
        this.waited++;
        if (this.waited <= EARLY_TICKS || this.waited == PUSH_TICKS) {
            spreads.add(this.spread());
        }
        return this.waited == PUSH_TICKS;
    }

    /** Mean horizontal distance from the crowd's centroid. */
    private double spread() {
        double x = this.crowd.stream().mapToDouble(Mob::getX).average().orElseThrow();
        double z = this.crowd.stream().mapToDouble(Mob::getZ).average().orElseThrow();
        return this.crowd.stream().mapToDouble(mob -> Math.hypot(mob.getX() - x, mob.getZ() - z)).average()
                .orElseThrow();
    }

    private void compareSpreads() {
        double on = this.spreadsOn.getLast();
        double off = this.spreadsOff.getLast();
        check(off > 0.8 && on > 0.8, "the crowds did not push apart: on=" + on + " off=" + off);
        // Tick by tick while the crowd bursts apart (the grid exists from the second tick: it is built after the
        // first), before the pen's walls bound the spread, and at the end.
        for (int tick = 2; tick <= EARLY_TICKS; tick++) {
            double earlyOn = this.spreadsOn.get(tick - 1);
            double earlyOff = this.spreadsOff.get(tick - 1);
            check(isAsFar(earlyOn, earlyOff), "pushing differs with the index at tick " + tick + ": on=" + earlyOn
                    + " off=" + earlyOff);
        }
        check(isAsFar(on, off), "pushing differs with the index: on=" + on + " off=" + off);
        System.out.println("CROWD_PUSH spread after ticks 1.." + EARLY_TICKS + "/" + PUSH_TICKS + ": index on="
                + row(this.spreadsOn) + " off=" + row(this.spreadsOff));
    }

    private static boolean isAsFar(double on, double off) {
        return on > off * 0.75 && on < off * 1.33;
    }

    private static String row(List<Double> spreads) {
        return spreads.stream().map(spread -> String.format(Locale.ROOT, "%.2f", spread))
                .collect(Collectors.joining("/"));
    }
}
