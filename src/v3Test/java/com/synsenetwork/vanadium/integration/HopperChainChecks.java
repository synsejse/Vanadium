package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.machine.HopperAccess;
import com.synsenetwork.vanadium.machine.MachineTurns;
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
import java.util.List;
import java.util.Objects;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Hoppers pass items on to each other while the server thread stands still at the end of a tick, for several of their
 * cooldowns. In the chain all items get from the barrel at one end to the one at the other: the next tick brings them
 * there at once. Then the same happens again, and the server thread switches the second hopper off before it looks at
 * what the turns have moved. In a net, where two hoppers empty a third, that one is replaced and the source changed.
 * No item is lost or doubled at the end of any tick.
 */
final class HopperChainChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Hoppers in blocks from the floor, in the chunk 3, 1. High enough for a cow to walk under what is there. */
    private static final BlockPos CHAIN = new BlockPos(50, 4, 20);
    private static final BlockPos NET = new BlockPos(54, 4, 20);

    private static final Item ITEM = Items.CLAY_BALL;

    private static final int CHAIN_ITEMS = 3;

    /** The first hopper pulls once before it can push. Each transfer after that takes one item further. */
    private static final int CHAIN_TRANSFERS = 2 * CHAIN_ITEMS + 1;

    private static final int NET_ITEMS = 4;

    /**
     * Each item is moved four times, and one transfer moves two at most, so there are at least that many. The three
     * hoppers can't have made them with two each.
     */
    private static final int NET_TRANSFERS = 2 * NET_ITEMS;

    private static final Duration LIMIT = Duration.ofSeconds(30);

    private final ServerLevel level;

    /** The barrel above the first hopper, which pushes into the second, which pushes into the barrel below. */
    private final BlockPos chainSource;
    private final BlockPos chainFirst;
    private final BlockPos chainSecond;
    private final BlockPos chainEnd;
    /** Beside the second hopper alone. */
    private final BlockPos power;

    /**
     * The barrel above the upper hopper, which pushes into the side barrel. The lower hopper pulls from the upper one
     * and pushes into the last, which also pulls from the side barrel and pushes into the one at the end.
     */
    private final BlockPos netSource;
    private final BlockPos netUpper;
    private final BlockPos netSide;
    private final BlockPos netLower;
    private final BlockPos netLast;
    private final BlockPos netEnd;

    /** The level's counts before the current part. */
    private long movedBefore;
    private long installedBefore;
    private long refusedBefore;

    HopperChainChecks(MinecraftServer server) {
        this.level = server.overworld();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.chainFirst = CHAIN.above(groundY);
        this.chainSource = this.chainFirst.above();
        this.chainSecond = this.chainFirst.east();
        this.chainEnd = this.chainSecond.below();
        this.power = this.chainSecond.east();

        this.netLower = NET.above(groundY);
        this.netUpper = this.netLower.above();
        this.netSource = this.netUpper.above();
        this.netSide = this.netUpper.east();
        this.netLast = this.netLower.east();
        this.netEnd = this.netLast.east();
    }

    /** After {@link MachineChecks}, which leaves its blocks' places empty and whose players are still there. */
    void schedule(TickedChecks checks) {
        checks.await("hopper chains: their chunk ticks", LIMIT, () ->
                this.level.isPositionEntityTicking(this.chainFirst) && this.level.isPositionEntityTicking(this.netEnd));
        this.scheduleChain(checks);
        this.scheduleSwitch(checks);
        this.scheduleReplacement(checks);
        this.scheduleEdit(checks);
        checks.then("hopper chains: remove them", this::clear);
    }

    private void scheduleChain(TickedChecks checks) {
        checks.then("hopper chain: place it", () -> {
            this.placeBlock(this.chainEnd, Blocks.BARREL.defaultBlockState());
            this.placeBlock(this.chainSource, Blocks.BARREL.defaultBlockState());
            this.placeBlock(this.chainSecond, hopper(Direction.DOWN));
            this.placeBlock(this.chainFirst, hopper(Direction.EAST));
            this.container(this.chainSource).setItem(0, new ItemStack(ITEM, CHAIN_ITEMS));
            this.startCounting();
        });
        checks.await("hopper chain: all items go through while the server thread stands still", LIMIT, () -> {
            if (!this.hasTicked(this.chainFirst) || !this.hasTicked(this.chainSecond)) {
                return false;
            }

            // The first tick only tells the turns what is there. So all of the way is still to come.
            check(this.count(this.chainSource) == CHAIN_ITEMS, "an item moved in the hoppers' first tick");
            this.awaitTransfers(CHAIN_TRANSFERS);
            return true;
        });
        // A chain that waits for the server thread has moved one item into the first hopper by now.
        checks.then("hopper chain: one tick brings all items to the end", () -> {
            this.checkTotal(this.chain(), CHAIN_ITEMS);
            check(this.count(this.chainEnd) == CHAIN_ITEMS, () -> "only " + this.count(this.chainEnd)
                    + " items got through the hoppers while the server thread stood still");
            long installed = this.machines().installedTransfers() - this.installedBefore;
            check(installed == CHAIN_TRANSFERS, () -> "turns moved items " + installed + " times instead of "
                    + CHAIN_TRANSFERS);
        });
    }

    /** The turns have brought everything to the end again, but the live hopper on the way is off by then. */
    private void scheduleSwitch(TickedChecks checks) {
        int total = 2 * CHAIN_ITEMS;
        this.refill(checks, "switched chain: fill it again", this.chainFirst, this.chainSource, CHAIN_ITEMS);
        checks.then("switched chain: switch the second hopper off after the pause", () -> {
            this.awaitTransfers(CHAIN_TRANSFERS);
            this.placeBlock(this.power, Blocks.REDSTONE_BLOCK.defaultBlockState());
            check(!this.level.getBlockState(this.chainSecond).getValue(HopperBlock.ENABLED), "the hopper is still on");
        });
        checks.await("switched chain: all items stay in the hopper that is off", LIMIT, () -> {
            this.checkTotal(this.chain(), total);
            check(this.count(this.chainEnd) == CHAIN_ITEMS, "a hopper that is off moved an item");
            return this.count(this.chainSecond) == CHAIN_ITEMS;
        });
        checks.then("switched chain: switch the hopper on", () -> {
            this.checkRefused();
            this.level.setBlockAndUpdate(this.power, Blocks.AIR.defaultBlockState());
        });
        checks.await("switched chain: the items get to the end", LIMIT, () -> {
            this.checkTotal(this.chain(), total);
            return this.count(this.chainEnd) == total;
        });
    }

    /** Everything that the turns have moved went through a hopper that is another one by then. */
    private void scheduleReplacement(TickedChecks checks) {
        checks.then("hopper net: place it", () -> {
            this.placeBlock(this.netEnd, Blocks.BARREL.defaultBlockState());
            this.placeBlock(this.netSide, Blocks.BARREL.defaultBlockState());
            this.placeBlock(this.netSource, Blocks.BARREL.defaultBlockState());
            this.placeBlock(this.netLast, hopper(Direction.EAST));
            this.placeBlock(this.netLower, hopper(Direction.EAST));
            this.placeBlock(this.netUpper, hopper(Direction.EAST));
            this.container(this.netSource).setItem(0, new ItemStack(ITEM, NET_ITEMS));
            this.startCounting();
        });
        checks.await("hopper net: replace the shared hopper after a pause", LIMIT, () -> {
            if (!this.hasTicked(this.netUpper) || !this.hasTicked(this.netLower) || !this.hasTicked(this.netLast)) {
                return false;
            }

            check(this.count(this.netSource) == NET_ITEMS, "an item moved in the hoppers' first tick");
            this.awaitTransfers(NET_TRANSFERS);
            this.level.setBlockAndUpdate(this.netUpper, Blocks.AIR.defaultBlockState());
            this.placeBlock(this.netUpper, hopper(Direction.EAST));
            return true;
        });
        this.awaitNetEnd(checks, "hopper net: all items get through the new hopper", NET_ITEMS);
    }

    /** A player takes an item that the turns have moved on already. */
    private void scheduleEdit(TickedChecks checks) {
        this.refill(checks, "hopper net: fill it again", this.netUpper, this.netSource, NET_ITEMS);
        checks.then("hopper net: take an item from the source after the pause", () -> {
            this.awaitTransfers(NET_TRANSFERS);
            check(this.container(this.netSource).removeItem(0, 1).is(ITEM), "the live source has lost its items");
        });
        this.awaitNetEnd(checks, "hopper net: the other items get to the end", 2 * NET_ITEMS - 1);
    }

    /**
     * Fills the source once the hopper under it has no cooldown left. Then its next tick looks at the source, and the
     * step after this one can rely on the turns knowing what is there.
     */
    private void refill(TickedChecks checks, String label, BlockPos hopper, BlockPos source, int items) {
        checks.await(label, LIMIT, () -> {
            if (((HopperAccess) this.container(hopper)).vanadium$cooldown() > 0) {
                return false;
            }

            this.startCounting();
            this.container(source).setItem(0, new ItemStack(ITEM, items));
            return true;
        });
    }

    private void awaitNetEnd(TickedChecks checks, String label, int total) {
        checks.await(label, LIMIT, () -> {
            this.checkTotal(List.of(this.netSource, this.netUpper, this.netSide, this.netLower, this.netLast,
                    this.netEnd), total);
            return this.count(this.netEnd) == total;
        });
        checks.then(label + ", and not with the transfers from before", this::checkRefused);
    }

    private static BlockState hopper(Direction facing) {
        return Blocks.HOPPER.defaultBlockState().setValue(HopperBlock.FACING, facing);
    }

    private void placeBlock(BlockPos pos, BlockState state) {
        check(this.level.getBlockState(pos).isAir(), () -> "something is in the way at " + pos);
        check(this.level.setBlockAndUpdate(pos, state), () -> "nothing was placed at " + pos);
    }

    /** All contents first, or the blocks would drop them. */
    private void clear() {
        List<BlockPos> blocks = List.of(this.chainSource, this.chainFirst, this.chainSecond, this.chainEnd,
                this.netSource, this.netUpper, this.netSide, this.netLower, this.netLast, this.netEnd);
        for (BlockPos pos : blocks) {
            this.container(pos).clearContent();
        }
        for (BlockPos pos : blocks) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
    }

    /** While no hopper of the level has anything on the way. */
    private void startCounting() {
        this.movedBefore = this.moved();
        this.installedBefore = this.machines().installedTransfers();
        this.refusedBefore = this.machines().refusedTransfers();
    }

    /** What turns have moved and the server thread hasn't refused. */
    private long moved() {
        return this.machines().completedTransfers() - this.machines().refusedTransfers();
    }

    /** Keeps the server thread here until turns have moved items so often since {@link #startCounting}. */
    private void awaitTransfers(int transfers) {
        Threads.await(() -> this.moved() - this.movedBefore >= transfers, () -> "turns moved items only "
                + (this.moved() - this.movedBefore) + " times while the server thread stood still");
    }

    private void checkRefused() {
        check(this.machines().refusedTransfers() > this.refusedBefore,
                "no transfer was refused although the live blocks had changed");
    }

    private List<BlockPos> chain() {
        return List.of(this.chainSource, this.chainFirst, this.chainSecond, this.chainEnd);
    }

    private void checkTotal(List<BlockPos> blocks, int expected) {
        int total = 0;
        for (BlockPos pos : blocks) {
            total += this.count(pos);
        }
        int found = total;
        check(found == expected, () -> "the hoppers and barrels have " + found + " items instead of " + expected);
    }

    private MachineTurns machines() {
        return Objects.requireNonNull(WorldSimulation.of(this.level), "the simulation").machines();
    }

    /** Whether the hopper has ticked in the tick that ends. */
    private boolean hasTicked(BlockPos hopper) {
        return ((HopperAccess) this.container(hopper)).vanadium$tickedGameTime() == this.level.getGameTime();
    }

    private int count(BlockPos pos) {
        return this.container(pos).countItem(ITEM);
    }

    private Container container(BlockPos pos) {
        if (this.level.getBlockEntity(pos) instanceof Container container) {
            return container;
        }
        throw new AssertionError("no container at " + pos);
    }
}
