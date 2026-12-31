package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import net.caffeinemc.mods.lithium.common.tracking.entity.SectionedEntityMovementListener;
import net.caffeinemc.mods.lithium.common.tracking.entity.SectionedEntityMovementTracker;
import net.caffeinemc.mods.lithium.common.tracking.entity.SectionedItemEntityMovementTracker;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Entity section membership while entities move in the flat wave: moves within a section take no lock, crossings do,
 * and Lithium's movement trackers (hoppers) still hear every section's moves.
 */
final class SectionMoveChecks {
    private static final Field TRACKED_SECTIONS =
            Reflection.field(SectionedEntityMovementTracker.class, "sortedSections");

    /** Section (0, 7, 0) and the one above it: blocks y 112–127 and 128–143 of chunk (0, 0). */
    private static final AABB LOWER = new AABB(0, 112, 0, 16, 128, 16);
    private static final AABB UPPER = new AABB(0, 128, 0, 16, 144, 16);

    /** What the trackers watch: section (0, 7, 0) only. */
    private static final AABB WATCHED = new AABB(4, 120, 4, 12, 124, 12);

    private final ServerLevel level;
    private final Races races;

    SectionMoveChecks(ServerLevel level) {
        this.level = level;
        this.races = new Races(level);
    }

    void run() {
        this.races.run(() -> {
            for (int i = 0; i < 4; i++) {
                this.checkCrossingsDuringAWave();
            }
            this.checkMovementTrackersHearConcurrentMoves();
            this.checkAWatchedSectionStaysDuringTheWave();
        });
        System.out.println("SECTION_MOVE_CHECKS_PASSED");
    }

    /**
     * Zombies in one section move inside it, cross into the section above and move inside that, all at once. Each finds
     * itself through an entity query of its new section within its own tick, and afterwards every query sees them all
     * in the new section and none in the old.
     */
    private void checkCrossingsDuringAWave() {
        List<Zombie> mobs = this.races.racers(EntityTypes.ZOMBIE, 48);
        for (int i = 0; i < mobs.size(); i++) {
            Zombie mob = mobs.get(i);
            mob.setPos(1.5 + i % 12, 120, 1.5 + i / 12);
            mob.setNoGravity(true);
            mob.setNoAi(true);
            check(this.level.addFreshEntity(mob), "zombie was not added");
        }
        try {
            check(this.zombiesIn(LOWER).containsAll(mobs), "zombies were not indexed in their section");
            int misses = this.cross(mobs);
            check(misses == 0, misses + " zombies were not found in their new section during the wave");
            List<Zombie> above = this.zombiesIn(UPPER);
            check(above.containsAll(mobs), () -> mobs.stream().filter(mob -> !above.contains(mob)).count()
                    + " zombies missing from their new section");
            check(this.zombiesIn(LOWER).stream().noneMatch(mobs::contains), "zombies stayed in their old section");
        } finally {
            for (Zombie mob : mobs) {
                mob.discard();
            }
        }
        check(this.zombiesIn(LOWER).stream().noneMatch(mobs::contains)
                && this.zombiesIn(UPPER).stream().noneMatch(mobs::contains), "removed zombies stayed indexed");
    }

    /** Has them all move up in one wave. Returns how many did not find themselves in the section above then. */
    private int cross(List<Zombie> mobs) {
        AtomicInteger misses = new AtomicInteger();
        this.races.together(mobs, mob -> {
            for (int step = 0; step < 8; step++) {
                mob.setPos(mob.getX(), 120 + step * 0.5, mob.getZ()); // Same section: the lock-free path.
            }
            mob.setPos(mob.getX(), 130, mob.getZ());
            if (!this.zombiesIn(UPPER).contains(mob)) {
                misses.incrementAndGet();
            }
            for (int step = 0; step < 8; step++) {
                mob.setPos(mob.getX(), 130 + step * 0.5, mob.getZ());
            }
        });
        return misses.get();
    }

    private List<Zombie> zombiesIn(AABB box) {
        return this.level.getEntities(EntityTypeTest.forClass(Zombie.class), box, _ -> true);
    }

    /**
     * Lithium's hopper trackers wait for one move in a watched section. Items in that section move at the same time on
     * several threads; every round the tracker hears the moves and wakes its listener once.
     */
    private void checkMovementTrackersHearConcurrentMoves() {
        SectionedItemEntityMovementTracker<ItemEntity> tracker =
                SectionedItemEntityMovementTracker.registerAt(this.level, WATCHED, ItemEntity.class);
        checkWraps(tracker);
        AtomicInteger wakes = new AtomicInteger();
        SectionedEntityMovementListener listener = _ -> wakes.incrementAndGet();

        List<ItemEntity> items = new ArrayList<>();
        for (int i = 0; i < 32; i++) {
            ItemEntity item = new ItemEntity(this.level, 2.5 + i % 8, 118, 2.5 + i / 8, new ItemStack(Items.STONE));
            item.setNoGravity(true);
            check(this.level.addFreshEntity(item), "item was not added");
            items.add(item);
        }

        try {
            for (int round = 0; round < 16; round++) {
                // Re-listens to the sections the last round's moves were heard in; a tracker lost from them stays deaf.
                tracker.listenToEntityMovementOnce(listener);
                int before = wakes.get();
                this.moveItems(items, round);
                int woken = wakes.get() - before;
                check(woken == 1, "round " + round + " woke the tracker's listener " + woken + " times");
            }
        } finally {
            for (ItemEntity item : items) {
                item.discard();
            }
            tracker.unRegister(this.level);
        }
    }

    /** The wraps are optional (Lithium's option may be off); here it is on, so they must have applied. */
    private static void checkWraps(SectionedEntityMovementTracker<?> tracker) {
        List<EntitySection<?>> sections = Reflection.get(TRACKED_SECTIONS, tracker);
        List<Field> tracked = Arrays.stream(EntitySection.class.getDeclaredFields())
                .filter(field -> field.getName().endsWith("tracked") && field.getType() == boolean.class).toList();
        check(tracked.size() == 1, "an entity section has " + tracked.size() + " marks for its trackers");
        tracked.getFirst().setAccessible(true);
        check(sections.size() == 1 && Reflection.<Boolean>get(tracked.getFirst(), sections.getFirst()),
                "movement-tracking lock was not applied to the watched section");
        check(Arrays.stream(SectionedEntityMovementTracker.class.getDeclaredMethods()).map(Method::getName)
                .anyMatch(name -> name.contains("vanadium$")), "tracker registration is not wrapped");
    }

    private void moveItems(List<ItemEntity> items, int round) {
        this.races.together(items, item -> {
            for (int step = 0; step < 8; step++) {
                item.setPos(item.getX(), 118 + (round + step) % 4 * 0.25, item.getZ());
            }
        });
    }

    /** A hopper is destroyed in the wave. The section it watched is empty, but somebody may just be moving into it. */
    private void checkAWatchedSectionStaysDuringTheWave() {
        SectionedItemEntityMovementTracker<ItemEntity> tracker =
                SectionedItemEntityMovementTracker.registerAt(this.level, WATCHED, ItemEntity.class);
        EntitySectionStorage<Entity> storage = Fixtures.sectionStorage(this.level);
        long watched = SectionPos.asLong(0, 7, 0);
        AtomicReference<EntitySection<Entity>> duringWave = new AtomicReference<>();
        this.races.wave(List.of(
                this.races.tick(this.races.create(EntityTypes.ZOMBIE), () -> {
                    tracker.unRegister(this.level);
                    duringWave.set(storage.getSection(watched));
                }),
                this.races.tick(this.races.create(EntityTypes.ZOMBIE), () -> {
                })));
        check(duringWave.get() != null && storage.getSection(watched) == null,
                "the watched section was " + duringWave + " in the wave");
    }
}
