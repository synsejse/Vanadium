package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mob.ChoreTrace;
import com.synsenetwork.vanadium.mob.TurnGate;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.sheep.Sheep;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A shorn sheep and a chicken with turns of their own stand in pens, at negative coordinates. What their turns decide
 * has to happen in the world once: the grass goes and the wool grows back, and an egg is there. A bite whose grass is
 * replaced meanwhile gives nothing. The chicken goes to vanilla and back without losing the time until its next egg.
 */
final class LivestockChecks {
    /** How many layers of blocks the fixture's flat world has. The uppermost is grass. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-12, -14);
    private static final int SHEEP_IN_CHUNK = 4;
    private static final int CHICKEN_IN_CHUNK = 11;
    private static final int WALL_HEIGHT = 3;

    /** Until the first egg, in ticks: longer than the chicken takes to get its own turns. */
    private static final int SOON = 60;
    /** An egg that isn't the next one is further away than that, in ticks. */
    private static final int LATER = 5000;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_livestock_checks", "release");

    private final ServerLevel level;

    /** What the sheep stands on, and the chicken. */
    private final BlockPos pasture;
    private final BlockPos coop;
    private final Sheep sheep;
    private final Chicken chicken;
    private final ChoreTrace trace;

    /** Before the last step that changed something. */
    private int bitesBefore;
    private int turnsBefore;
    private int eggTimeBefore;

    LivestockChecks(MinecraftServer server) {
        this.level = server.overworld();
        int floorY = this.level.getMinY() + GROUND_LAYERS - 1;
        this.pasture = CHUNK.getBlockAt(SHEEP_IN_CHUNK, floorY, SHEEP_IN_CHUNK);
        this.coop = CHUNK.getBlockAt(CHICKEN_IN_CHUNK, floorY, CHICKEN_IN_CHUNK);
        this.sheep = Objects.requireNonNull(EntityTypes.SHEEP.create(this.level, EntitySpawnReason.COMMAND));
        this.sheep.snapTo(Vec3.atBottomCenterOf(this.pasture.above()), 0, 0);
        this.chicken = Objects.requireNonNull(EntityTypes.CHICKEN.create(this.level, EntitySpawnReason.COMMAND));
        this.chicken.snapTo(Vec3.atBottomCenterOf(this.coop.above()), 0, 0);
        this.trace = new ChoreTrace(Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server"),
                this.simulation());

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.trace.release());
    }

    /** After the checks that have a gate of their own, which this replaces. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("livestock: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("livestock: the chunk ticks entities", LIMIT,
                () -> this.level.isPositionEntityTicking(this.pasture));
        checks.then("livestock: add a sheep and a chicken", this::addAnimals);
        checks.await("livestock: both have turns of their own", LIMIT, () ->
                this.hasTurned(this.sheep) && this.hasTurned(this.chicken));

        this.scheduleEggs(checks);
        this.scheduleMeals(checks);

        checks.then("livestock: clear the pens and let the chunk go", () -> {
            this.simulation().mobs().setGate(TurnGate.OPEN);
            this.sheep.discard();
            this.chicken.discard();
            this.droppedItems().forEach(Entity::discard);
            this.buildPen(this.pasture, Blocks.AIR.defaultBlockState());
            this.buildPen(this.coop, Blocks.AIR.defaultBlockState());
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    private void scheduleEggs(TickedChecks checks) {
        checks.await("livestock: the chicken's turns lay an egg", LIMIT, () -> this.eggsLaid() > 0);
        checks.then("livestock: note the egg", () -> {
            check(this.trace.eggs(this.chicken) == 1, "vanilla laid the egg, not the chicken's turn");
            this.turnsBefore = this.trace.turns(this.chicken);
        });
        checks.await("livestock: the chicken has more turns", LIMIT, () -> this.hasTurned(this.chicken));
        checks.then("livestock: there is one egg, and the next comes later", () -> this.checkEggs(1));

        // A chicken in love is vanilla's.
        checks.then("livestock: put the chicken in love", () -> this.chicken.setInLove(null));
        checks.await("livestock: vanilla has the chicken", LIMIT, () -> !this.trace.isAdopted(this.chicken));
        checks.then("livestock: end its love", () -> {
            this.checkEggs(1);
            this.eggTimeBefore = this.chicken.eggTime;
            this.turnsBefore = this.trace.turns(this.chicken);
            this.chicken.resetLove();
        });
        checks.await("livestock: the chicken has its turns again, and its next egg is nearer", LIMIT, () ->
                this.trace.isAdopted(this.chicken) && this.hasTurned(this.chicken)
                        && this.chicken.eggTime < this.eggTimeBefore);
        checks.then("livestock: the save has the time until the egg, which a command then changes", () -> {
            this.checkEggs(1);
            check(saved(this.chicken).getIntOr("EggLayTime", 0) == this.chicken.eggTime, "the egg's time isn't saved");
            this.chicken.eggTime = SOON;
        });
        checks.await("livestock: the changed time counts", LIMIT, () -> this.eggsLaid() > 1);
        checks.then("livestock: there is one more egg", () -> this.checkEggs(2));
    }

    private void scheduleMeals(TickedChecks checks) {
        checks.await("livestock: the shorn sheep begins to eat", LIMIT, this::beginMeal);
        checks.await("livestock: its wool is back and the grass is gone", LIMIT, () ->
                !this.sheep.isSheared() && this.level.getBlockState(this.pasture).is(Blocks.DIRT));
        checks.then("livestock: that was one bite of its turns", () -> {
            check(this.trace.bites(this.sheep) == this.bitesBefore + 1, "the sheep's turns bit not once");
            check(!saved(this.sheep).getBooleanOr("Sheared", true), "the save has the sheep without wool");
        });

        checks.await("livestock: the sheep eats again", LIMIT, () -> {
            if (!this.beginMeal()) {
                return false;
            }
            this.trace.holdBite(this.sheep);
            return true;
        });
        checks.await("livestock: its bite is worked out and held", LIMIT, this.trace::isBiteHeld);
        checks.then("livestock: take the grass away under the bite", () -> {
            check(this.sheep.isSheared() && this.level.getBlockState(this.pasture).is(Blocks.GRASS_BLOCK),
                    "the level has the bite before it was published");
            this.place(this.pasture, Blocks.STONE);
            this.turnsBefore = this.trace.turns(this.sheep);
            this.trace.release();
        });
        checks.await("livestock: the meal is over", LIMIT, () ->
                this.hasTurned(this.sheep) && !this.trace.isEating(this.sheep));
        checks.then("livestock: the sheep got nothing", () -> {
            check(this.sheep.isSheared(), "the sheep has wool from grass that was gone");
            check(this.level.getBlockState(this.pasture).is(Blocks.STONE), "the sheep changed another block");
        });
    }

    private void addAnimals() {
        check(this.level.getBlockState(this.pasture).is(Blocks.GRASS_BLOCK), "no grass under the sheep");
        this.buildPen(this.pasture, Blocks.STONE.defaultBlockState());
        this.buildPen(this.coop, Blocks.STONE.defaultBlockState());
        this.trace.install();

        this.chicken.eggTime = SOON;
        check(this.level.addFreshEntity(this.sheep), "the sheep was not added");
        check(this.level.addFreshEntity(this.chicken), "the chicken was not added");
    }

    /** The walls around one block of the floor, which ends up as grass. */
    private void buildPen(BlockPos floor, BlockState wall) {
        for (BlockPos pos : BlockPos.betweenClosed(floor.offset(-1, 1, -1), floor.offset(1, WALL_HEIGHT, 1))) {
            if (pos.getX() != floor.getX() || pos.getZ() != floor.getZ()) {
                this.level.setBlockAndUpdate(pos, wall);
            }
        }
        this.level.setBlockAndUpdate(floor, Blocks.GRASS_BLOCK.defaultBlockState());
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), "a block could not be placed");
    }

    /** On fresh grass and without wool. False if that has to be tried again, as the sheep may eat by itself. */
    private boolean beginMeal() {
        this.level.setBlockAndUpdate(this.pasture, Blocks.GRASS_BLOCK.defaultBlockState());
        this.sheep.setSheared(true);
        if (!this.trace.isAdopted(this.sheep) || !this.trace.beginMeal(this.sheep)) {
            return false;
        }
        this.bitesBefore = this.trace.bites(this.sheep);
        return true;
    }

    private void checkEggs(int expected) {
        int laid = this.eggsLaid();
        check(laid == expected, () -> "there are " + laid + " eggs instead of " + expected);
        check(this.chicken.eggTime > LATER, () -> "the next egg comes in " + this.chicken.eggTime + " ticks");
    }

    private int eggsLaid() {
        int eggs = 0;
        for (ItemEntity item : this.droppedItems()) {
            check(item.getItem().is(Items.EGG), () -> "the chicken laid " + item.getItem());
            eggs += item.getItem().getCount();
        }
        return eggs;
    }

    private List<ItemEntity> droppedItems() {
        return this.level.getEntitiesOfClass(ItemEntity.class, new AABB(this.coop).inflate(WALL_HEIGHT));
    }

    private boolean hasTurned(Animal mob) {
        return this.trace.turns(mob) > this.turnsBefore;
    }

    private static CompoundTag saved(Entity entity) {
        TagValueOutput output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING,
                entity.registryAccess());
        entity.saveWithoutId(output);
        return output.buildResult();
    }

    private WorldSimulation simulation() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level");
    }
}
