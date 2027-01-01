package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.action.ReadyActions;
import com.synsenetwork.vanadium.action.ReadyActionsAccess;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Observation;
import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stats;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players break blocks between two ticks, and have their answers before the second one begins: a flower
 * each, one flower that both want, one that only a step brings into reach, and dirt that takes a while. A flower that
 * a stone replaces at once and one that its player is moved away from end as in vanilla.
 *
 * <p>The clients act at the end of a tick and are asked at the start of the next. Connections only acknowledge at the
 * end of a tick without {@link ReadyActions}, so an answer that is there by then needed none. On a busy machine it can
 * come later. Every try has to end well, and is repeated up to {@value #MAX_TRIES} times until both answers came early.
 */
final class ReceiptChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. All are in the chunk 2, 3, and the marker is away from everybody. */
    private static final BlockPos BLOCK = new BlockPos(41, 0, 56);
    private static final BlockPos OTHER_BLOCK = new BlockPos(42, 0, 56);
    private static final BlockPos MARKER = new BlockPos(36, 0, 56);

    /** In blocks from the floor. Both players reach both blocks, but pick no drop up. */
    private static final Vec3 MINER = new Vec3(41.5, 0, 53.5);
    private static final Vec3 RIVAL = new Vec3(44.5, 0, 59.5);

    /** Close enough to {@link #MINER} for one move. */
    private static final Vec3 OUT_OF_REACH = new Vec3(41.5, 0, 46.5);

    /** Further than a drop gets from its block, in blocks. */
    private static final double DROP_DISTANCE = 4;

    /** Coarse dirt takes a hand 15 ticks, like dirt, but grass cannot spread to it during the dig. */
    private static final int DIG_TICKS = 15;

    private static final int STONES = 2;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** How far a try is. */
    private enum Stage {
        /** The players are on their way, and the clients haven't heard of the blocks yet. */
        PREPARING,
        /** The blocks are there for everyone. */
        READY,
        /** The players have acted, and wait for their acknowledgements. */
        ACTING,
        /** All is acknowledged, and a last change is on its way behind whatever else there is to hear. */
        ENDING
    }

    /** A connected player, what a try is about for them, and what to give back at the end. */
    private static final class Miner {
        final TestClient client;
        final ServerPlayer player;
        final Vec3 home;

        /** Copies of all slots. */
        final List<ItemStack> items = new ArrayList<>();

        /** What the client is asked about came after it. */
        long mark;

        /** The number of the last action, or 0. Once that is acknowledged, the client knows of {@link #result}. */
        int sequence;
        BlockPos block = BlockPos.ZERO;
        Block result = Blocks.AIR;

        int minedBefore;

        /** The last action was acknowledged when the next tick began. */
        boolean early;

        Miner(MinecraftServer server, TestClient client) {
            this.client = client;
            int id = client.view().player();
            this.player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            this.home = this.player.position();
            for (int i = 0; i < this.player.getInventory().getContainerSize(); i++) {
                this.items.add(this.player.getInventory().getItem(i).copy());
            }
        }

        void goTo(Vec3 spot) {
            check(this.player.teleportTo(this.player.level(), spot.x, spot.y, spot.z, Set.of(),
                    this.player.getYRot(), this.player.getXRot(), false), () -> this.player + " was not placed");
        }

        boolean isAt(Vec3 spot) {
            ClientView view = this.client.view();
            view.checkConnected();
            return view.status() == ClientView.Status.READY
                    && view.placement().position().distanceTo(spot) < SAME_PLACE
                    && this.player.position().distanceTo(spot) < SAME_PLACE;
        }

        void expect(int sequence, BlockPos block, Block result) {
            this.sequence = sequence;
            this.block = block;
            this.result = result;
        }

        /** How many flowers and blocks of dirt they have broken, ever. */
        int mined() {
            return this.player.getStats().getValue(Stats.BLOCK_MINED, Blocks.POPPY)
                    + this.player.getStats().getValue(Stats.BLOCK_MINED, Blocks.COARSE_DIRT);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final ReadyActions ready;
    private final int groundY;
    private final BlockPos block;
    private final BlockPos otherBlock;
    private final BlockPos marker;

    /** From {@link #begin} on. */
    private Miner miner;
    private Miner rival;
    private List<Miner> miners = List.of();

    /** Of the current try. */
    private Stage stage = Stage.PREPARING;
    private Block material = Blocks.POPPY;
    private int tries;
    private long digStart;

    /** The clients acted at the end of the last tick, so the next one's start is when they are asked. */
    private boolean justActed;

    /** @param independence has the players */
    ReceiptChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.ready = ((ReadyActionsAccess) server).vanadium$readyActions();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.block = BLOCK.above(this.groundY);
        this.otherBlock = OTHER_BLOCK.above(this.groundY);
        this.marker = MARKER.above(this.groundY);

        ServerTickEvents.START_SERVER_TICK.register(this::startTick);
    }

    /**
     * Schedules checks that change the world between the arrival of an action and its tick. Without this, the action
     * would be over by then.
     */
    void scheduleWithoutEarlyBreaks(TickedChecks checks, Runnable others) {
        checks.then("leave the breaks to the ticks", () -> this.ready.setHeld(true));
        others.run();
        checks.then("break between the ticks again", () -> this.ready.setHeld(false));
    }

    void schedule(TickedChecks checks) {
        checks.then("bring the players to their blocks", this::begin);

        this.scheduleTrial(checks, "a flower each between two ticks", Blocks.POPPY, MINER, () -> {
            this.startBreaking(this.miner, this.block, Blocks.AIR);
            this.startBreaking(this.rival, this.otherBlock, Blocks.AIR);
        }, () -> this.checkEnd(Blocks.AIR, Blocks.AIR, 2));

        this.scheduleTrial(checks, "one flower for two between two ticks", Blocks.POPPY, MINER, () -> {
            this.startBreaking(this.miner, this.block, Blocks.AIR);
            this.startBreaking(this.rival, this.block, Blocks.AIR);
        }, () -> this.checkEnd(Blocks.AIR, Blocks.POPPY, 1));

        // The host only breaks it if it takes the step first, which came in front of it.
        this.scheduleTrial(checks, "a step and a break between two ticks", Blocks.POPPY, OUT_OF_REACH, () -> {
            this.miner.client.move(this.onGround(MINER), 0, 0, true);
            this.startBreaking(this.miner, this.block, Blocks.AIR);
        }, () -> this.checkEnd(Blocks.AIR, Blocks.POPPY, 1));

        // The player is elsewhere before the client knows, and too far away for what it does meanwhile.
        this.scheduleTrial(checks, "a break after a teleport", Blocks.POPPY, MINER, () -> {
            this.startBreaking(this.miner, this.block, Blocks.POPPY);
            this.miner.goTo(this.onGround(OUT_OF_REACH));
        }, () -> this.checkEnd(Blocks.POPPY, Blocks.POPPY, 0));

        this.scheduleDig(checks);
        this.scheduleReplacement(checks);

        checks.then("give the miners back what they had", this::end);
        checks.await("the miners are back", LIMIT, () -> this.miner.isAt(this.miner.home)
                && this.rival.isAt(this.rival.home));
    }

    /** A held break: the start is acknowledged while the block stays, and the end once it is gone. */
    private void scheduleDig(TickedChecks checks) {
        String name = "coarse dirt between two ticks";
        checks.then(name + ": begin", () -> {
            this.tries = 0;
            this.prepare(Blocks.COARSE_DIRT, MINER);
        });
        checks.await(name + ": a try is answered early", LIMIT, () -> {
            // Ticks are what the dig itself is measured in.
            if (this.stage == Stage.ACTING && this.digStart >= 0) {
                if (!this.isAnswered(this.miner) || this.level.getGameTime() - this.digStart < DIG_TICKS) {
                    return false;
                }
                check(this.level.getBlockState(this.block).is(Blocks.COARSE_DIRT), "the start alone broke the dirt");
                this.digStart = -1;
                this.miner.expect(this.miner.client.finishBreaking(this.block, Direction.UP), this.block, Blocks.AIR);
                this.justActed = true;
                return false;
            }
            return this.advance(MINER, () -> {
                // In the air, where a teleport leaves a player, digging takes five times as long.
                this.miner.client.move(this.onGround(MINER), 0, 0, true);
                this.startBreaking(this.miner, this.block, Blocks.COARSE_DIRT);
                this.digStart = this.level.getGameTime();
            }, () -> this.checkEnd(Blocks.AIR, Blocks.COARSE_DIRT, 1), true);
        });
    }

    /**
     * The stone is only acknowledged by the tick, as the server can't know which blocks an item changes. It has to be
     * there by then, whether the break in front of it came early or not.
     */
    private void scheduleReplacement(TickedChecks checks) {
        String name = "a stone in place of a flower";
        checks.then(name + ": begin", () -> {
            this.tries = 0;
            this.prepare(Blocks.POPPY, MINER);
        });
        checks.await(name + ": both are answered", LIMIT, () -> this.advance(MINER, () -> {
            this.miner.player.getInventory().setItem(this.miner.player.getInventory().getSelectedSlot(),
                    new ItemStack(Items.STONE, STONES));
            this.miner.client.startBreaking(this.block, Direction.UP);
            this.miner.expect(this.miner.client.useItemOn(this.block.below(), Direction.UP), this.block,
                    Blocks.STONE);
        }, () -> {
            this.checkEnd(Blocks.STONE, Blocks.POPPY, 1);
            int left = this.miner.player.getInventory().countItem(Items.STONE);
            check(left == STONES - 1, () -> "the miner has " + left + " stones after placing one of " + STONES);
        }, false));
    }

    private void scheduleTrial(TickedChecks checks, String name, Block material, Vec3 spot, Runnable act,
                               Runnable outcome) {
        checks.then(name + ": begin", () -> {
            this.tries = 0;
            this.prepare(material, spot);
        });
        checks.await(name + ": a try is answered early", LIMIT, () -> this.advance(spot, act, outcome, true));
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.miner = new Miner(this.server, clients.get(0));
        this.rival = new Miner(this.server, clients.get(1));
        this.miners = List.of(this.miner, this.rival);
        for (Miner each : this.miners) {
            check(each.player.level() == this.level && each.player.gameMode.isSurvival(),
                    () -> each.player + " is not in survival mode in the overworld");
        }
    }

    private void end() {
        for (BlockPos pos : List.of(this.block, this.otherBlock)) {
            // Under a stone or dirt it may have turned to dirt.
            this.level.setBlockAndUpdate(pos.below(), Blocks.GRASS_BLOCK.defaultBlockState());
        }
        for (Miner each : this.miners) {
            for (int i = 0; i < each.items.size(); i++) {
                each.player.getInventory().setItem(i, each.items.get(i));
            }
            each.goTo(each.home);
        }
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    /**
     * Takes the try a stage further if it is ready for that. At the end of a tick.
     *
     * @param mustBeEarly whether only a try counts whose last answers were there when the next tick began
     * @return true once a try counted
     */
    private boolean advance(Vec3 spot, Runnable act, Runnable outcome, boolean mustBeEarly) {
        switch (this.stage) {
            case PREPARING -> {
                if (this.arePlayersPlaced(spot)) {
                    this.placeBlocks();
                }
            }
            case READY -> {
                if (this.heardByAll(this.block, this.material) && this.heardByAll(this.otherBlock, this.material)) {
                    for (Miner each : this.miners) {
                        each.mark = each.client.view().mark();
                        each.minedBefore = each.mined();
                    }
                    this.stage = Stage.ACTING;
                    this.justActed = true;
                    act.run();
                }
            }
            case ACTING -> {
                if (this.isAnswered(this.miner) && this.isAnswered(this.rival)) {
                    this.level.setBlockAndUpdate(this.marker, Blocks.STONE.defaultBlockState());
                    this.stage = Stage.ENDING;
                }
            }
            case ENDING -> {
                if (this.heardByAll(this.marker, Blocks.STONE)) {
                    outcome.run();
                    this.clear();
                    this.tries++;
                    if (!mustBeEarly || this.miner.early && this.rival.early) {
                        return true;
                    }
                    check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was answered between ticks");
                    this.prepare(this.material, spot);
                }
            }
        }
        return false;
    }

    private void prepare(Block material, Vec3 spot) {
        this.stage = Stage.PREPARING;
        this.material = material;
        this.digStart = -1;
        for (Miner each : this.miners) {
            each.sequence = 0;
            each.early = false;
        }
        if (!this.miner.isAt(this.onGround(spot))) {
            this.miner.goTo(this.onGround(spot));
        }
        if (!this.rival.isAt(this.onGround(RIVAL))) {
            this.rival.goTo(this.onGround(RIVAL));
        }
    }

    /** The clients have the chunk, too, and so hear of its blocks. */
    private boolean arePlayersPlaced(Vec3 spot) {
        return this.miner.isAt(this.onGround(spot)) && this.rival.isAt(this.onGround(RIVAL))
                && this.level.isPositionEntityTicking(this.block)
                && this.level.getChunkSource().chunkMap.getPlayers(ChunkPos.containing(this.block), false)
                .containsAll(List.of(this.miner.player, this.rival.player));
    }

    private void placeBlocks() {
        for (Miner each : this.miners) {
            each.mark = each.client.view().mark();
            each.player.getInventory().clearContent();
        }
        for (BlockPos pos : List.of(this.block, this.otherBlock)) {
            check(this.level.getBlockState(pos).isAir(), () -> "something is left at " + pos);
            this.level.setBlockAndUpdate(pos, this.material.defaultBlockState());
        }
        this.stage = Stage.READY;
    }

    /** The level sends this in its next tick, and the next blocks come after that. */
    private void clear() {
        for (BlockPos pos : List.of(this.block, this.otherBlock, this.marker)) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        this.drops().forEach(ItemEntity::discard);
        this.miners.forEach(each -> each.player.getInventory().clearContent());
    }

    private void startBreaking(Miner each, BlockPos pos, Block result) {
        each.expect(each.client.startBreaking(pos, Direction.UP), pos, result);
    }

    /** Nothing of this tick has run yet but vanilla's queue of packets, and that acknowledges nothing. */
    private void startTick(MinecraftServer ticked) {
        if (ticked != this.server || !this.justActed) {
            return;
        }
        this.justActed = false;
        for (Miner each : this.miners) {
            each.early = this.isAnswered(each);
        }
    }

    /**
     * Whether the last action is acknowledged, which is trivial for who has done nothing. With an acknowledgement the
     * client shows what it was told, so that has to be right by then, and the world with it.
     */
    private boolean isAnswered(Miner each) {
        each.client.view().checkConnected();
        if (each.sequence == 0) {
            return true;
        }

        Block known = this.material;
        for (Observation observation : each.client.view().since(each.mark, Observation.class)) {
            if (observation instanceof BlockChanged change && change.block().equals(each.block)) {
                known = change.state().getBlock();
            } else if (observation instanceof ActionsAcknowledged ack && ack.sequence() >= each.sequence) {
                Block shown = known;
                BlockState live = this.level.getBlockState(each.block);
                check(ack.sequence() == each.sequence, () -> each.player + " got " + ack + " for " + each.sequence);
                check(shown == each.result && live.is(shown), () -> each.player + " got " + ack + " while it knew of "
                        + shown + " and the world had " + live + " instead of " + each.result);
                return true;
            }
        }
        return false;
    }

    private boolean heardByAll(BlockPos pos, Block wanted) {
        boolean heard = true;
        for (Miner each : this.miners) {
            each.client.view().checkConnected();
            heard &= each.client.view().find(each.mark, BlockChanged.class,
                    change -> change.block().equals(pos) && change.state().is(wanted)) != null;
        }
        return heard;
    }

    /** Both clients know the blocks as they are, and each broken one counts and drops once. */
    private void checkEnd(Block expected, Block expectedOther, int broken) {
        this.checkBlock(this.block, expected);
        this.checkBlock(this.otherBlock, expectedOther);

        int mined = 0;
        int items = 0;
        for (Miner each : this.miners) {
            mined += each.mined() - each.minedBefore;
            items += each.player.getInventory().countItem(this.material.asItem());
        }
        for (ItemEntity drop : this.drops()) {
            items += drop.getItem().getCount();
        }
        int minedByAll = mined;
        int itemsOfAll = items;
        check(minedByAll == broken && itemsOfAll == broken, () -> "the players broke " + minedByAll
                + " blocks that left " + itemsOfAll + " items, instead of " + broken);
    }

    private void checkBlock(BlockPos pos, Block expected) {
        BlockState live = this.level.getBlockState(pos);
        check(live.is(expected), () -> "there is " + live + " at " + pos + " instead of " + expected);
        for (Miner each : this.miners) {
            Block known = this.material;
            for (BlockChanged change : each.client.view().since(each.mark, BlockChanged.class)) {
                if (change.block().equals(pos)) {
                    known = change.state().getBlock();
                }
            }
            Block last = known;
            check(last == expected, () -> each.player + " knows of " + last + " at " + pos + " and not " + expected);
        }
    }

    private List<ItemEntity> drops() {
        AABB area = AABB.encapsulatingFullBlocks(this.block, this.otherBlock).inflate(DROP_DISTANCE);
        return this.level.getEntitiesOfClass(ItemEntity.class, area,
                drop -> drop.getItem().is(this.material.asItem()));
    }
}
