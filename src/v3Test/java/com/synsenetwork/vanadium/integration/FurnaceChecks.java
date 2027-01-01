package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.furnace.FurnaceGate;
import com.synsenetwork.vanadium.furnace.FurnaceTimers;
import com.synsenetwork.vanadium.furnace.FurnaceTurns;
import com.synsenetwork.vanadium.furnace.LiveFurnaceAccess;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.ExperienceOrb;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.AbstractFurnaceBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.ComparatorBlock;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ComparatorBlockEntity;
import net.minecraft.world.phys.AABB;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Furnaces with turns of their own, in a chunk without players. A worker is held with one furnace's work while another
 * one goes on, and while somebody swaps the ingredient, takes the fuel or breaks the block. No item is lost or doubled,
 * and what vanilla shows, saves and pays for a furnace fits what the turns did.
 *
 * <p>Steps run at the end of a tick, after the furnaces have ticked. So a furnace that a step fills has its first turn
 * in the next tick, and a gate that the same step sets comes before it.
 */
final class FurnaceChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from the players and from what the other checks build. */
    private static final ChunkPos CHUNK = new ChunkPos(-30, 90);

    /** In the chunk, and above the ground. Every part has its furnace at the first, and there is room around it. */
    private static final BlockPos FURNACE = new BlockPos(4, 2, 4);
    private static final BlockPos NEIGHBOUR = new BlockPos(10, 2, 10);

    private static final int INPUT = 0;
    private static final int FUEL = 1;
    private static final int OUTPUT = 2;

    private static final int MAX_STACK = 64;

    /** So many ingredients that the second follows from the first. */
    private static final int INGREDIENTS = 2;

    /** What {@link #hurry} leaves of an ingredient's time, in ticks. */
    private static final int HURRIED_TICKS = 5;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_furnace_checks", "release");

    /** Holds the first work that a turn is about to publish for one furnace, and lets everything else pass. */
    private static final class HeldWork implements FurnaceGate {
        private static final long MAX_HOLD_SECONDS = 120;

        /** Packed block position. */
        private final long furnace;
        private final AtomicReference<@Nullable Thread> held = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        HeldWork(long furnace) {
            this.furnace = furnace;
        }

        @Override
        public void planned(long position) {
            if (position != this.furnace || !this.held.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held furnace was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held furnace was interrupted", e);
            }
        }
    }

    private final ServerLevel level;
    private final FurnaceTurns turns;
    private final BlockPos furnace;
    private final BlockPos neighbour;

    /** The latest; the first holds nothing. */
    private HeldWork work = new HeldWork(Long.MIN_VALUE);

    /** The level's count before the current part. */
    private long smeltedBefore;

    /** What the comparator's furnace gave before its fire was lit. */
    private int firstSignal;

    /** Before the chunk unloads. */
    private @Nullable BlockEntity unloaded;

    FurnaceChecks(MinecraftServer server) {
        this.level = server.overworld();
        this.turns = Objects.requireNonNull(WorldSimulation.of(this.level), "Vanadium does not simulate the level")
                .furnaces();
        BlockPos corner = CHUNK.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS, 0);
        this.furnace = corner.offset(FURNACE);
        this.neighbour = corner.offset(NEIGHBOUR);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.work.released.countDown());
    }

    /** Needs no client. */
    void schedule(TickedChecks checks) {
        // Not setChunkForced, which waits for the chunk.
        checks.then("furnaces: load a chunk", () -> this.level.getChunkSource().updateChunkForced(CHUNK, true));
        checks.await("furnaces: the chunk ticks", LIMIT, () -> this.level.isPositionEntityTicking(this.furnace));

        this.scheduleIndependence(checks);
        this.scheduleSwappedIngredient(checks);
        this.scheduleTakenFuel(checks);
        this.scheduleBrokenBlock(checks);
        this.scheduleComparator(checks);
        this.scheduleHoppers(checks);
        this.scheduleSleep(checks);
        this.scheduleUnload(checks);

        checks.then("furnaces: let the chunk go", () -> {
            this.turns.setGate(FurnaceGate.OPEN);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
    }

    /** One furnace is held before its fire is lit. The other one cooks everything meanwhile, and then the first. */
    private void scheduleIndependence(TickedChecks checks) {
        checks.then("held furnace: fill two", () -> {
            this.smeltedBefore = this.turns.progress().smelted();
            this.hold();
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.place(this.neighbour, Blocks.SMOKER);
            this.fill(this.furnace, Items.RAW_IRON, INGREDIENTS, Items.COAL);
            this.fill(this.neighbour, Items.BEEF, INGREDIENTS, Items.COAL);
        });
        this.awaitHeld(checks, "held furnace");
        checks.await("held furnace: the other one cooks everything", LIMIT, () -> {
            this.checkContents(this.furnace, Items.RAW_IRON, INGREDIENTS, Items.COAL);
            check(!this.isLit(this.furnace), "a furnace burns that has not been lit yet");
            return this.count(this.neighbour, Items.COOKED_BEEF) == INGREDIENTS;
        });
        checks.then("held furnace: let it go on", () -> this.work.released.countDown());
        checks.await("held furnace: it cooks everything, too", LIMIT, () -> {
            this.checkTotal(Items.RAW_IRON, Items.IRON_INGOT, INGREDIENTS);
            return this.count(this.furnace, Items.IRON_INGOT) == INGREDIENTS;
        });
        checks.then("held furnace: turns cooked all of it", () -> {
            long smelted = this.turns.progress().smelted() - this.smeltedBefore;
            check(smelted == 2 * INGREDIENTS, () -> "turns cooked " + smelted + " ingredients instead of "
                    + 2 * INGREDIENTS);
            check(this.isLit(this.furnace) && this.isLit(this.neighbour), "a fire went out before its time");
            this.clear();
        });
    }

    /** The ingot of an ingredient that is no longer there must not appear, and the other ingredient begins anew. */
    private void scheduleSwappedIngredient(TickedChecks checks) {
        this.awaitBurning(checks, "swapped ingredient", 1);
        this.holdResult(checks, "swapped ingredient");
        checks.then("swapped ingredient: swap it and release the turn", () -> {
            this.container(this.furnace).setItem(INPUT, new ItemStack(Items.RAW_GOLD));
            this.work.released.countDown();
        });
        checks.await("swapped ingredient: the other one is done", LIMIT, () -> {
            check(this.count(this.furnace, Items.IRON_INGOT) == 0, "an ingredient was cooked after it was taken");
            this.checkTotal(Items.RAW_GOLD, Items.GOLD_INGOT, 1);
            return this.count(this.furnace, Items.GOLD_INGOT) == 1;
        });
        checks.then("swapped ingredient: remove the furnace", this::clear);
    }

    private void scheduleTakenFuel(TickedChecks checks) {
        checks.then("taken fuel: fill a furnace", () -> {
            this.hold();
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.fill(this.furnace, Items.RAW_IRON, 1, Items.COAL);
        });
        this.awaitHeld(checks, "taken fuel");
        checks.then("taken fuel: take it and release the turn", () -> {
            this.container(this.furnace).setItem(FUEL, ItemStack.EMPTY);
            this.work.released.countDown();
        });
        checks.await("taken fuel: the furnace sleeps", LIMIT, () -> {
            check(!this.isLit(this.furnace), "a fire burns on fuel that was taken");
            return !this.isHeldWorkerBusy() && this.access(this.furnace).vanadium$isAsleep();
        });
        checks.then("taken fuel: put it back", () -> {
            check(this.access(this.furnace).vanadium$timers().lit() == 0, "a fire burns on fuel that was taken");
            check(this.count(this.furnace, Items.RAW_IRON) == 1, "the ingredient is gone");
            this.container(this.furnace).setItem(FUEL, new ItemStack(Items.COAL));
        });
        checks.await("taken fuel: the fire is lit", LIMIT, () -> this.isLit(this.furnace));
        checks.then("taken fuel: it was used once", () -> {
            check(this.count(this.furnace, Items.COAL) == 0, "the fire took no fuel");
            this.clear();
        });
    }

    /** The late result belongs to neither what the block dropped nor the next furnace at the place. */
    private void scheduleBrokenBlock(TickedChecks checks) {
        this.awaitBurning(checks, "broken furnace", 1);
        this.holdResult(checks, "broken furnace");
        checks.then("broken furnace: break it, place another one and release the turn", () -> {
            this.level.setBlockAndUpdate(this.furnace, Blocks.AIR.defaultBlockState());
            check(!this.turns.hasTurns(this.furnace), "a furnace that is gone has turns");
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.work.released.countDown();
        });
        checks.await("broken furnace: the worker is done with it", LIMIT, () -> !this.isHeldWorkerBusy());
        checks.then("broken furnace: the ingredient is on the ground once", () -> {
            check(this.container(this.furnace).isEmpty(), "the next furnace got something of the one before");
            List<ItemEntity> drops = this.level.getEntitiesOfClass(ItemEntity.class, this.surroundings());
            check(drops.size() == 1 && drops.getFirst().getItem().is(Items.RAW_IRON)
                    && drops.getFirst().getItem().getCount() == 1, () -> "the furnace dropped " + drops);
            this.clear();
        });
    }

    /** Lava leaves its bucket, which the wet sponge fills. A comparator sees each of it. */
    private void scheduleComparator(TickedChecks checks) {
        BlockPos comparator = this.furnace.east();
        checks.then("comparator: fill a furnace beside it", () -> {
            this.hold();
            this.place(this.furnace, Blocks.FURNACE);
            this.place(comparator.below(), Blocks.STONE);
            check(this.level.setBlockAndUpdate(comparator, Blocks.COMPARATOR.defaultBlockState()
                    .setValue(ComparatorBlock.FACING, Direction.WEST)), "no comparator was placed");
            this.fill(this.furnace, Items.WET_SPONGE, 1, Items.LAVA_BUCKET);
            this.container(this.furnace).setChanged();
        });
        this.awaitHeld(checks, "comparator");
        checks.await("comparator: it sees the lava", LIMIT, () -> this.showsContents(comparator));
        checks.then("comparator: let the furnace go on", () -> {
            this.firstSignal = this.signal();
            this.work.released.countDown();
        });

        checks.await("comparator: the fire is lit", LIMIT, () -> this.isLit(this.furnace));
        checks.then("comparator: the lava left its bucket", () -> {
            this.checkContents(this.furnace, Items.WET_SPONGE, 1, Items.BUCKET);
            check(this.signal() < this.firstSignal, "an empty bucket gives the signal of a full one");
        });
        checks.await("comparator: it sees the bucket", LIMIT, () -> this.showsContents(comparator));

        checks.then("comparator: hurry", this::hurry);
        checks.await("comparator: the sponge is dry", LIMIT, () -> this.count(this.furnace, Items.SPONGE) == 1);
        checks.then("comparator: the bucket is full", () -> {
            check(this.container(this.furnace).getItem(FUEL).is(Items.WATER_BUCKET), "the sponge left no water");
            check(this.signal() == this.firstSignal, "a full bucket gives another signal than before");
        });
        checks.await("comparator: it sees the water", LIMIT, () -> this.showsContents(comparator));
        checks.then("comparator: remove everything", () -> {
            this.level.setBlockAndUpdate(comparator, Blocks.AIR.defaultBlockState());
            this.level.setBlockAndUpdate(comparator.below(), Blocks.AIR.defaultBlockState());
            this.clear();
        });
    }

    /** Ingredients come from above and results go below. What they are worth stays in the furnace until it breaks. */
    private void scheduleHoppers(TickedChecks checks) {
        BlockPos above = this.furnace.above();
        BlockPos below = this.furnace.below();
        checks.then("hoppers: place a furnace between two", () -> {
            this.turns.setGate(FurnaceGate.OPEN);
            this.place(below, Blocks.HOPPER);
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.place(above, Blocks.HOPPER);
            check(this.level.getBlockState(above).getValue(HopperBlock.FACING) == Direction.DOWN,
                    "the upper hopper does not lead into the furnace");
            this.container(this.furnace).setItem(FUEL, new ItemStack(Items.COAL));
            this.container(above).setItem(0, new ItemStack(Items.RAW_IRON, INGREDIENTS));
        });
        checks.await("hoppers: everything arrives below", LIMIT, () -> {
            int total = 0;
            for (BlockPos pos : List.of(above, this.furnace, below)) {
                total += this.count(pos, Items.RAW_IRON) + this.count(pos, Items.IRON_INGOT);
            }
            int found = total;
            check(found == INGREDIENTS, () -> "the furnace and its hoppers have " + found + " items instead of "
                    + INGREDIENTS);
            return this.count(below, Items.IRON_INGOT) == INGREDIENTS;
        });

        checks.then("save: a copy of the furnace has all of it", this::checkSaved);
        checks.then("experience: breaking the furnace pays for both", () -> {
            this.level.setBlockAndUpdate(this.furnace, Blocks.AIR.defaultBlockState());
            List<ExperienceOrb> orbs = this.level.getEntitiesOfClass(ExperienceOrb.class, this.surroundings());
            int value = orbs.stream().mapToInt(ExperienceOrb::getValue).sum();
            // 0.7 for each, of which the fraction is up to chance.
            check(value == 1 || value == 2, () -> "two ingots were worth " + value);

            for (BlockPos pos : List.of(above, below)) {
                this.container(pos).clearContent();
                this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
            }
            this.clear();
        });
    }

    private void checkSaved() {
        LiveFurnaceAccess live = this.access(this.furnace);
        CompoundTag tag = this.blockEntity(this.furnace).saveWithFullMetadata(this.level.registryAccess());
        CompoundTag recipes = tag.getCompoundOrEmpty("RecipesUsed");
        int uses = recipes.keySet().stream().mapToInt(recipe -> recipes.getIntOr(recipe, 0)).sum();
        check(uses == INGREDIENTS, () -> "the save knows of " + uses + " cooked ingredients instead of "
                + INGREDIENTS);

        BlockEntity copy = BlockEntity.loadStatic(this.furnace, this.level.getBlockState(this.furnace), tag,
                this.level.registryAccess());
        check(copy instanceof LiveFurnaceAccess, "the save is not one of a furnace");
        FurnaceTimers saved = ((LiveFurnaceAccess) copy).vanadium$timers();
        check(saved.lit() > 0 && saved.equals(live.vanadium$timers()),
                () -> "the save has " + saved + " instead of " + live.vanadium$timers());
    }

    /** A furnace that can do nothing isn't ticked, and begins as soon as it can. */
    private void scheduleSleep(TickedChecks checks) {
        checks.then("idle furnaces: place an empty and a full one", () -> {
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.place(this.neighbour, Blocks.BLAST_FURNACE);
            this.container(this.furnace).setItem(OUTPUT, new ItemStack(Items.IRON_INGOT, MAX_STACK));
            this.fill(this.furnace, Items.RAW_IRON, 1, Items.COAL);
        });
        checks.await("idle furnaces: both sleep", LIMIT, () -> this.access(this.furnace).vanadium$isAsleep()
                && this.access(this.neighbour).vanadium$isAsleep());
        checks.then("idle furnaces: make room in one and fill the other", () -> {
            check(!this.turns.hasTurns(this.furnace) && !this.turns.hasTurns(this.neighbour),
                    "a sleeping furnace has turns");
            this.checkContents(this.furnace, Items.RAW_IRON, 1, Items.COAL);
            this.container(this.furnace).removeItem(OUTPUT, 1);
            this.fill(this.neighbour, Items.RAW_GOLD, 1, Items.COAL);
        });
        checks.await("idle furnaces: both burn", LIMIT, () -> this.isLit(this.furnace) && this.isLit(this.neighbour));
        checks.then("idle furnaces: remove them", this::clear);
    }

    /** The turn that is held with the result ends after the chunk has gone. What it did was never in the save. */
    private void scheduleUnload(TickedChecks checks) {
        this.awaitBurning(checks, "unload", INGREDIENTS);
        this.holdResult(checks, "unload");
        checks.then("unload: let the chunk go", () -> {
            this.unloaded = this.blockEntity(this.furnace);
            this.level.getChunkSource().updateChunkForced(CHUNK, false);
        });
        checks.await("unload: the furnace is gone", LIMIT, () -> Objects.requireNonNull(this.unloaded).isRemoved()
                && this.level.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z()) == null);
        checks.then("unload: release the turn and load the chunk again", () -> {
            check(!this.turns.hasTurns(this.furnace), "a furnace that isn't loaded has turns");
            this.work.released.countDown();
            this.level.getChunkSource().updateChunkForced(CHUNK, true);
        });
        checks.await("unload: the furnace has turns again", LIMIT, () ->
                this.level.isPositionEntityTicking(this.furnace) && this.turns.hasTurns(this.furnace));
        checks.await("unload: it cooks everything", LIMIT, () -> {
            check(this.blockEntity(this.furnace) != this.unloaded, "the chunk never unloaded");
            this.checkTotal(Items.RAW_IRON, Items.IRON_INGOT, INGREDIENTS);
            return this.count(this.furnace, Items.IRON_INGOT) == INGREDIENTS;
        });
        checks.then("unload: remove the furnace", this::clear);
    }

    /** Afterwards the furnace has lit its only piece of coal, and nothing is held. */
    private void awaitBurning(TickedChecks checks, String part, int ingredients) {
        checks.then(part + ": fill a furnace", () -> {
            this.turns.setGate(FurnaceGate.OPEN);
            this.place(this.furnace, Blocks.BLAST_FURNACE);
            this.fill(this.furnace, Items.RAW_IRON, ingredients, Items.COAL);
        });
        checks.await(part + ": it burns", LIMIT, () -> this.isLit(this.furnace));
    }

    /** Afterwards a worker is held that has cooked the next ingredient and not published it. */
    private void holdResult(TickedChecks checks, String part) {
        checks.then(part + ": hold the next result", () -> {
            this.hold();
            this.hurry();
        });
        this.awaitHeld(checks, part);
        checks.then(part + ": nobody sees the result yet", () ->
                check(this.count(this.furnace, Items.IRON_INGOT) == 0, "the live furnace has a held result"));
    }

    private void hold() {
        this.work = new HeldWork(this.furnace.asLong());
        this.turns.setGate(this.work);
    }

    private void awaitHeld(TickedChecks checks, String part) {
        checks.await(part + ": a worker is held", LIMIT, () -> this.work.held.get() != null);
        checks.then(part + ": it is one of Vanadium's", () ->
                check(this.isHeldWorkerBusy(), "the furnace isn't worked out in a turn"));
    }

    /** Whether the worker that was held still runs a turn of a furnace. */
    private boolean isHeldWorkerBusy() {
        Thread worker = this.work.held.get();
        VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
        return vanadium.turns().runningTurns().stream()
                .anyMatch(turn -> turn.thread() == worker && turn.handle().turn().toString().startsWith("furnace "));
    }

    /** As if the ingredient had cooked for almost all of its time. */
    private void hurry() {
        LiveFurnaceAccess live = this.access(this.furnace);
        FurnaceTimers timers = live.vanadium$timers();
        live.vanadium$setTimers(new FurnaceTimers(timers.lit(), timers.litTotal(),
                timers.cookTotal() - HURRIED_TICKS, timers.cookTotal(), timers.speed()));
        live.vanadium$touch();
    }

    private void place(BlockPos pos, Block block) {
        check(this.level.getBlockState(pos).isAir(), () -> "something is in the way at " + pos);
        check(this.level.setBlockAndUpdate(pos, block.defaultBlockState()), () -> "nothing was placed at " + pos);
    }

    private void fill(BlockPos pos, Item ingredient, int count, Item fuel) {
        this.container(pos).setItem(INPUT, new ItemStack(ingredient, count));
        this.container(pos).setItem(FUEL, new ItemStack(fuel));
    }

    /** Removes both furnaces without their contents, and what lies or floats around them. */
    private void clear() {
        for (BlockPos pos : List.of(this.furnace, this.neighbour)) {
            if (this.level.getBlockEntity(pos) instanceof Container container) {
                container.clearContent();
            }
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        this.level.getEntities((Entity) null, this.surroundings()).forEach(Entity::discard);
    }

    /** From the ground on, as far as something can fall or roll. */
    private AABB surroundings() {
        return AABB.encapsulatingFullBlocks(CHUNK.getBlockAt(0, this.level.getMinY() + GROUND_LAYERS, 0),
                CHUNK.getBlockAt(15, this.furnace.getY() + 3, 15));
    }

    private boolean isLit(BlockPos pos) {
        return this.level.getBlockState(pos).getValue(AbstractFurnaceBlock.LIT);
    }

    private int signal() {
        return AbstractContainerMenu.getRedstoneSignalFromContainer(this.container(this.furnace));
    }

    private boolean showsContents(BlockPos comparator) {
        if (this.level.getBlockEntity(comparator) instanceof ComparatorBlockEntity entity) {
            return entity.getOutputSignal() == this.signal();
        }
        throw new AssertionError("no comparator at " + comparator);
    }

    /** One piece of fuel, and no result. */
    private void checkContents(BlockPos pos, Item ingredient, int count, Item fuel) {
        Container container = this.container(pos);
        check(container.getItem(INPUT).is(ingredient) && container.getItem(INPUT).getCount() == count
                && container.getItem(FUEL).is(fuel) && container.getItem(FUEL).getCount() == 1, () ->
                "the furnace at " + pos + " has " + container.getItem(INPUT) + " and " + container.getItem(FUEL));
    }

    private void checkTotal(Item ingredient, Item result, int expected) {
        int total = this.count(this.furnace, ingredient) + this.count(this.furnace, result);
        check(total == expected, () -> "the furnace has " + total + " ingredients and results instead of "
                + expected);
    }

    private int count(BlockPos pos, Item item) {
        return this.container(pos).countItem(item);
    }

    private LiveFurnaceAccess access(BlockPos pos) {
        return (LiveFurnaceAccess) this.blockEntity(pos);
    }

    private BlockEntity blockEntity(BlockPos pos) {
        return Objects.requireNonNull(this.level.getBlockEntity(pos), () -> "no block entity at " + pos);
    }

    private Container container(BlockPos pos) {
        return (Container) this.blockEntity(pos);
    }
}
