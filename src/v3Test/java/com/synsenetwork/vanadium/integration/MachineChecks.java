package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.machine.HopperAccess;
import com.synsenetwork.vanadium.world.WorldSimulation;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.HopperBlock;
import net.minecraft.world.level.block.state.BlockState;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Hoppers with turns of their own, between real barrels: one is switched off by redstone while its transfer is
 * on the way, one has its source changed then, and two want the last place in one barrel. No item is lost or doubled
 * at the end of any tick, and the level's count of installed transfers shows that turns moved all of them.
 *
 * <p>Steps run at the end of a tick, after hoppers have ticked. A hopper's first tick only tells its turn what the
 * containers have, and its next is the first that can install a transfer. So what a step changes after the first tick
 * always comes before the transfer, however fast the worker is.
 */
final class MachineChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Hoppers in blocks from the floor, in the chunk 3, 1. High enough for a cow to walk under their barrels. */
    private static final BlockPos POWERED = new BlockPos(50, 4, 20);
    private static final BlockPos CONTROL = new BlockPos(54, 4, 20);
    private static final BlockPos EDITED = new BlockPos(58, 4, 20);

    /** The barrel between two hoppers. */
    private static final BlockPos CONTESTED = new BlockPos(54, 4, 26);

    private static final Item ITEM = Items.CLAY_BALL;
    private static final Item OTHER_ITEM = Items.BRICK;
    private static final Item FILLER = Items.COBBLESTONE;
    private static final int MAX_STACK = 64;

    private static final int LINE_ITEMS = 3;

    /** The first only pulls and the last only pushes. Those between do both. */
    private static final int LINE_TRANSFERS = LINE_ITEMS + 1;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** A hopper from the barrel above it into the one below it. */
    private record Line(BlockPos source, BlockPos hopper, BlockPos destination) {
        static Line at(BlockPos hopper) {
            return new Line(hopper.above(), hopper, hopper.below());
        }

        /** Beside the hopper alone. */
        BlockPos power() {
            return this.hopper.east();
        }
    }

    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final Line powered;
    private final Line control;
    private final Line edited;
    private final BlockPos contested;

    /** Where there was air, for {@link #clear}. */
    private final List<BlockPos> placed = new ArrayList<>();

    /** The level's installed transfers before the current part. */
    private long installedBefore;

    /** @param independence has the players who keep the hoppers' chunk ticking */
    MachineChecks(MinecraftServer server, IndependenceChecks independence) {
        this.level = server.overworld();
        this.independence = independence;
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.powered = Line.at(POWERED.above(groundY));
        this.control = Line.at(CONTROL.above(groundY));
        this.edited = Line.at(EDITED.above(groundY));
        this.contested = CONTESTED.above(groundY);
    }

    void schedule(TickedChecks checks) {
        checks.await("the hoppers' chunk ticks", LIMIT, () -> {
            this.independence.clients().forEach(client -> client.view().checkConnected());
            return this.level.isPositionEntityTicking(this.contested);
        });
        this.schedulePower(checks);
        this.scheduleEdit(checks);
        this.scheduleContest(checks);
        checks.then("remove the hoppers and barrels", this::clear);
    }

    /**
     * A hopper is switched off between its first tick and its first transfer. An equal one beside it then moves all its
     * items, so there was time for that; the one that is off moves nothing until it is on again.
     */
    private void schedulePower(TickedChecks checks) {
        checks.then("switched hopper: place it", () -> {
            this.installedBefore = this.installed();
            this.place(this.powered, new ItemStack(ITEM, LINE_ITEMS));
        });
        checks.await("switched hopper: switch it off after its first tick", LIMIT, () -> {
            if (!this.hasTicked(this.powered.hopper())) {
                return false;
            }

            this.checkNothingMoved(this.powered);
            this.placeBlock(this.powered.power(), Blocks.REDSTONE_BLOCK.defaultBlockState());
            this.checkEnabled(this.powered.hopper(), false);
            this.place(this.control, new ItemStack(ITEM, LINE_ITEMS));
            return true;
        });
        checks.await("switched hopper: only the other one moves items", LIMIT, () -> {
            this.checkNothingMoved(this.powered);
            this.checkTotal(this.control, ITEM, LINE_ITEMS);
            return this.count(this.control.destination(), ITEM) == LINE_ITEMS;
        });

        checks.then("switched hopper: switch it on", () -> {
            this.checkInstalled(LINE_TRANSFERS);
            this.level.setBlockAndUpdate(this.powered.power(), Blocks.AIR.defaultBlockState());
            this.checkEnabled(this.powered.hopper(), true);
        });
        checks.await("switched hopper: it moves all items", LIMIT, () -> {
            this.checkTotal(this.powered, ITEM, LINE_ITEMS);
            return this.count(this.powered.destination(), ITEM) == LINE_ITEMS;
        });
        checks.then("switched hopper: turns moved everything", () -> this.checkInstalled(2 * LINE_TRANSFERS));
    }

    /** The only item is swapped for another while the hopper's turn may be moving it. The first must not come back. */
    private void scheduleEdit(TickedChecks checks) {
        checks.then("changed barrel: place a hopper under it", () -> {
            this.installedBefore = this.installed();
            this.place(this.edited, new ItemStack(ITEM));
        });
        checks.await("changed barrel: swap its item after the hopper's first tick", LIMIT, () -> {
            if (!this.hasTicked(this.edited.hopper())) {
                return false;
            }

            check(this.count(this.edited.source(), ITEM) == 1, "the item moved in the hopper's first tick");
            this.container(this.edited.source()).setItem(0, new ItemStack(OTHER_ITEM));
            return true;
        });
        checks.await("changed barrel: the hopper moves the other item", LIMIT, () -> {
            this.checkTotal(this.edited, ITEM, 0);
            this.checkTotal(this.edited, OTHER_ITEM, 1);
            return this.count(this.edited.destination(), OTHER_ITEM) == 1;
        });
        checks.then("changed barrel: turns moved it", () -> this.checkInstalled(2));
    }

    /** Two hoppers push into a barrel with room for one item. Either may win, and the other keeps its item. */
    private void scheduleContest(TickedChecks checks) {
        BlockPos west = this.contested.west();
        BlockPos east = this.contested.east();
        checks.then("one place for two: place two hoppers", () -> {
            this.installedBefore = this.installed();
            this.placeBlock(this.contested, Blocks.BARREL.defaultBlockState());
            Container barrel = this.container(this.contested);
            int last = barrel.getContainerSize() - 1;
            for (int i = 0; i < last; i++) {
                barrel.setItem(i, new ItemStack(FILLER, MAX_STACK));
            }
            barrel.setItem(last, new ItemStack(ITEM, MAX_STACK - 1));

            BlockState hopper = Blocks.HOPPER.defaultBlockState();
            this.placeBlock(west, hopper.setValue(HopperBlock.FACING, Direction.EAST));
            this.placeBlock(east, hopper.setValue(HopperBlock.FACING, Direction.WEST));
            this.container(west).setItem(0, new ItemStack(ITEM));
            this.container(east).setItem(0, new ItemStack(ITEM));
        });
        checks.await("one place for two: one item is in", LIMIT, () -> {
            this.checkContest();
            return this.count(this.contested, ITEM) == MAX_STACK;
        });

        // The loser still has its item, and is not stuck with what it had planned.
        checks.then("one place for two: make room for the other", () -> {
            this.checkContest();
            this.checkInstalled(1);
            check(this.count(west, ITEM) + this.count(east, ITEM) == 1, "the full barrel took another item");
            this.container(this.contested).setItem(0, ItemStack.EMPTY);
        });
        checks.await("one place for two: the other item is in", LIMIT, () -> {
            this.checkContest();
            return this.count(this.contested, ITEM) == MAX_STACK + 1;
        });
        checks.then("one place for two: turns moved both", () -> this.checkInstalled(2));
    }

    private void checkContest() {
        int total = this.count(this.contested, ITEM) + this.count(this.contested.west(), ITEM)
                + this.count(this.contested.east(), ITEM);
        check(total == MAX_STACK + 1, () -> "two hoppers and their barrel have " + total + " items of "
                + (MAX_STACK + 1));
    }

    /** The hopper comes last, and ticks for the first time in the next tick. */
    private void place(Line line, ItemStack items) {
        this.placeBlock(line.destination(), Blocks.BARREL.defaultBlockState());
        this.placeBlock(line.source(), Blocks.BARREL.defaultBlockState());
        this.container(line.source()).setItem(0, items);
        this.placeBlock(line.hopper(), Blocks.HOPPER.defaultBlockState());
        this.checkEnabled(line.hopper(), true);
    }

    private void placeBlock(BlockPos pos, BlockState state) {
        check(this.level.getBlockState(pos).isAir(), () -> "something is in the way at " + pos);
        check(this.level.setBlockAndUpdate(pos, state), () -> "nothing was placed at " + pos);
        this.placed.add(pos);
    }

    /** All contents first, or the blocks would drop them. */
    private void clear() {
        for (BlockPos pos : this.placed) {
            if (this.level.getBlockEntity(pos) instanceof Container container) {
                container.clearContent();
            }
        }
        for (BlockPos pos : this.placed) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        this.placed.clear();
    }

    /** Whether the hopper has ticked in the tick that ends. */
    private boolean hasTicked(BlockPos hopper) {
        return ((HopperAccess) this.container(hopper)).vanadium$tickedGameTime() == this.level.getGameTime();
    }

    private void checkEnabled(BlockPos hopper, boolean enabled) {
        check(this.level.getBlockState(hopper).getValue(HopperBlock.ENABLED) == enabled,
                () -> "the hopper at " + hopper + (enabled ? " is switched off" : " is switched on"));
    }

    private void checkNothingMoved(Line line) {
        this.checkTotal(line, ITEM, LINE_ITEMS);
        check(this.count(line.source(), ITEM) == LINE_ITEMS, "a hopper moved an item that it must not move yet");
    }

    private void checkTotal(Line line, Item item, int expected) {
        int total = this.count(line.source(), item) + this.count(line.hopper(), item)
                + this.count(line.destination(), item);
        check(total == expected, () -> "a hopper and its barrels have " + total + " of " + item + " instead of "
                + expected);
    }

    /** Exactly this many since {@link #installedBefore}: with fewer, vanilla's own tick has moved some. */
    private void checkInstalled(int expected) {
        long installed = this.installed() - this.installedBefore;
        check(installed == expected, () -> "turns moved items " + installed + " times instead of " + expected);
    }

    private long installed() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").machines()
                .installedTransfers();
    }

    private int count(BlockPos pos, Item item) {
        return this.container(pos).countItem(item);
    }

    private Container container(BlockPos pos) {
        if (this.level.getBlockEntity(pos) instanceof Container container) {
            return container;
        }
        throw new AssertionError("no container at " + pos);
    }
}
