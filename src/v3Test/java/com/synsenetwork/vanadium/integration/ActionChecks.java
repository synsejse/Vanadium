package com.synsenetwork.vanadium.integration;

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
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players break flowers that a turn checks first: two in a row, one that both want, one out of reach,
 * one that changes meanwhile, one whose player is moved away meanwhile, and one that a stone replaces at once. Each
 * time the flowers, their drops and the statistics agree, and no client gets an acknowledgement before the change or
 * correction that it is for.
 *
 * <p>Packets arrive when they want, so a try can miss what it is about, such as two breaks that are open at the same
 * time. Every try has to end well, and is repeated up to {@value #MAX_TRIES} times until one was about it.
 *
 * <p>Between the start and the end of a level's tick, only breaks with an answer from their turn are settled. One that
 * goes on without waits for the connections' tick after it, and one that another action hurries for the next packets.
 * So a flower that goes during the level's tick was checked by a worker.
 */
final class ActionChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** In blocks from the floor. All are in the chunk 2, 3, and the marker is away from everybody. */
    private static final BlockPos FLOWER = new BlockPos(41, 0, 56);
    private static final BlockPos OTHER_FLOWER = new BlockPos(42, 0, 56);
    private static final BlockPos MARKER = new BlockPos(36, 0, 56);

    /** In blocks from the floor. Both players reach both flowers, but pick no drop up. */
    private static final Vec3 MINER = new Vec3(41.5, 0, 53.5);
    private static final Vec3 RIVAL = new Vec3(44.5, 0, 59.5);
    private static final Vec3 OUT_OF_REACH = new Vec3(41.5, 0, 46.5);

    /** Further than a drop gets from its flower, in blocks. */
    private static final double DROP_DISTANCE = 4;

    private static final int STONES = 2;

    /** In blocks. */
    private static final double SAME_PLACE = 0.01;

    private static final int MAX_TRIES = 40;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** How far a try is. */
    private enum Stage {
        /** The players are on their way. */
        PLACING,
        /** The clients haven't heard of the flowers yet. */
        PLANTING,
        /** The players have acted, and wait for their acknowledgements. */
        ACTING,
        /** All is acknowledged, and a last change is on its way behind whatever else there is to hear. */
        ENDING
    }

    /**
     * A connected player, and what to give back at the end.
     *
     * @param items copies of all slots
     */
    private record Gardener(TestClient client, ServerPlayer player, Vec3 home, List<ItemStack> items) {
        static Gardener of(MinecraftServer server, TestClient client) {
            int id = client.view().player();
            ServerPlayer player = server.getPlayerList().getPlayers().stream()
                    .filter(candidate -> candidate.getId() == id).findFirst().orElseThrow();
            List<ItemStack> items = new ArrayList<>();
            for (int i = 0; i < player.getInventory().getContainerSize(); i++) {
                items.add(player.getInventory().getItem(i).copy());
            }
            return new Gardener(client, player, player.position(), items);
        }

        ClientView view() {
            return this.client.view();
        }

        void restoreItems() {
            for (int i = 0; i < this.items.size(); i++) {
                this.player.getInventory().setItem(i, this.items.get(i));
            }
        }

        void goTo(Vec3 spot) {
            check(this.player.teleportTo(this.player.level(), spot.x, spot.y, spot.z, Set.of(),
                    this.player.getYRot(), this.player.getXRot(), false), () -> this.player + " was not placed");
        }

        boolean isAt(Vec3 spot) {
            this.view().checkConnected();
            return this.view().status() == ClientView.Status.READY
                    && this.view().placement().position().distanceTo(spot) < SAME_PLACE
                    && this.player.position().distanceTo(spot) < SAME_PLACE;
        }

        /** How many flowers they have broken, ever. */
        int mined() {
            return this.player.getStats().getValue(Stats.BLOCK_MINED, Blocks.POPPY);
        }
    }

    /**
     * What a client waits for.
     *
     * @param results what the client may know to be there once the action is acknowledged
     */
    private record Action(Gardener gardener, int sequence, BlockPos block, Set<Block> results) {
    }

    /**
     * @param miner   where the miner begins, in blocks from the floor
     * @param act     sends the actions and notes them in {@link #actions}
     * @param outcome checks the world once both clients know all of it. False if the try missed what it is about
     */
    private record Trial(String name, Vec3 miner, Runnable act, BooleanSupplier outcome) {
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final IndependenceChecks independence;
    private final int groundY;
    private final BlockPos flower;
    private final BlockPos otherFlower;
    private final BlockPos marker;
    private final List<BlockPos> flowers;

    /** From {@link #begin} on. */
    private Gardener miner;
    private Gardener rival;
    private List<Gardener> gardeners = List.of();

    /** Of the current try. */
    private Stage stage = Stage.PLACING;
    private int tries;
    private final List<Action> actions = new ArrayList<>();

    /** What the clients are asked about came after these, in the order of {@link #gardeners}. */
    private final long[] marks = new long[2];

    /** What the players had mined before, in the same order. */
    private final int[] minedBefore = new int[2];

    /** What happens at the start of the level's next tick, behind the packets and before any checked break, or null. */
    private @Nullable Runnable interference;

    /** The flowers at the start of the level's tick, and those that went during one. */
    private final List<BlockPos> standing = new ArrayList<>();
    private final Set<BlockPos> checkedByTurn = new HashSet<>();

    /** @param independence has the players */
    ActionChecks(MinecraftServer server, IndependenceChecks independence) {
        this.server = server;
        this.level = server.overworld();
        this.independence = independence;
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.flower = FLOWER.above(this.groundY);
        this.otherFlower = OTHER_FLOWER.above(this.groundY);
        this.marker = MARKER.above(this.groundY);
        this.flowers = List.of(this.flower, this.otherFlower);

        ServerTickEvents.START_LEVEL_TICK.register(this::startLevelTick);
        ServerTickEvents.END_LEVEL_TICK.register(this::endLevelTick);
    }

    void schedule(TickedChecks checks) {
        checks.then("bring the players to the flowers", this::begin);

        this.scheduleTrial(checks, new Trial("two breaks in a row", MINER, () -> {
            this.startBreaking(this.miner, this.flower, Blocks.AIR);
            this.startBreaking(this.miner, this.otherFlower, Blocks.AIR);
        }, this::bothBroken));
        this.scheduleTrial(checks, new Trial("one flower for two", MINER, () -> {
            this.startBreaking(this.miner, this.flower, Blocks.AIR);
            this.startBreaking(this.rival, this.flower, Blocks.AIR);
        }, this::oneWon));
        this.scheduleTrial(checks, new Trial("out of reach", OUT_OF_REACH, () ->
                this.startBreaking(this.miner, this.flower, Blocks.POPPY), this::refusedByTurn));
        this.scheduleTrial(checks, new Trial("changed flower", MINER, () -> {
            this.startBreaking(this.miner, this.flower, Blocks.STONE);
            this.interference = () -> this.level.setBlockAndUpdate(this.flower, Blocks.STONE.defaultBlockState());
        }, this::changeStayed));
        this.scheduleTrial(checks, new Trial("moved player", MINER, () -> {
            this.startBreaking(this.miner, this.flower, Blocks.POPPY);
            this.interference = () -> this.miner.goTo(this.onGround(OUT_OF_REACH));
        }, this::movedTooFar));
        this.scheduleTrial(checks, new Trial("stone for a flower", MINER, this::replaceFlower, this::stonePlaced));

        checks.then("give the players back what they had", this::end);
        checks.await("the players are back", LIMIT, () -> this.miner.isAt(this.miner.home())
                && this.rival.isAt(this.rival.home()));
    }

    private void begin() {
        List<TestClient> clients = this.independence.clients();
        this.miner = Gardener.of(this.server, clients.get(0));
        this.rival = Gardener.of(this.server, clients.get(1));
        this.gardeners = List.of(this.miner, this.rival);
        for (Gardener gardener : this.gardeners) {
            check(gardener.player().level() == this.level && gardener.player().gameMode.isSurvival(),
                    () -> gardener.player() + " is not in survival mode in the overworld");
        }
    }

    private void end() {
        for (BlockPos pos : this.flowers) {
            // Under a stone it may have turned to dirt.
            this.level.setBlockAndUpdate(pos.below(), Blocks.GRASS_BLOCK.defaultBlockState());
        }
        for (Gardener gardener : this.gardeners) {
            gardener.restoreItems();
            gardener.goTo(gardener.home());
        }
    }

    private Vec3 onGround(Vec3 spot) {
        return spot.add(0, this.groundY, 0);
    }

    private void scheduleTrial(TickedChecks checks, Trial trial) {
        checks.then(trial.name() + ": place the players", () -> {
            this.tries = 0;
            this.placePlayers(trial);
        });
        checks.await(trial.name() + ": a try that is about it ends well", LIMIT, () -> this.advance(trial));
    }

    /** Takes the try a stage further if it is ready for that. True once a try was about what it should be about. */
    private boolean advance(Trial trial) {
        switch (this.stage) {
            case PLACING -> {
                if (this.arePlayersPlaced(trial)) {
                    this.plant();
                }
            }
            case PLANTING -> {
                if (this.heardByAll(change -> change.block().equals(this.flower) && change.state().is(Blocks.POPPY))
                        && this.heardByAll(change -> change.block().equals(this.otherFlower)
                        && change.state().is(Blocks.POPPY))) {
                    this.act(trial);
                }
            }
            case ACTING -> {
                // Both each time, because each also checks the order of what came so far.
                if (this.isAnswered(this.miner) & this.isAnswered(this.rival)) {
                    this.level.setBlockAndUpdate(this.marker, Blocks.STONE.defaultBlockState());
                    this.stage = Stage.ENDING;
                }
            }
            case ENDING -> {
                if (this.heardByAll(change -> change.block().equals(this.marker))) {
                    return this.finish(trial);
                }
            }
        }
        return false;
    }

    private void placePlayers(Trial trial) {
        this.stage = Stage.PLACING;
        if (!this.miner.isAt(this.onGround(trial.miner()))) {
            this.miner.goTo(this.onGround(trial.miner()));
        }
        if (!this.rival.isAt(this.onGround(RIVAL))) {
            this.rival.goTo(this.onGround(RIVAL));
        }
    }

    /** The clients have the chunk, too, and so hear of its blocks. */
    private boolean arePlayersPlaced(Trial trial) {
        return this.miner.isAt(this.onGround(trial.miner())) && this.rival.isAt(this.onGround(RIVAL))
                && this.level.isPositionEntityTicking(this.flower)
                && this.level.getChunkSource().chunkMap.getPlayers(ChunkPos.containing(this.flower), false)
                .containsAll(List.of(this.miner.player(), this.rival.player()));
    }

    private void plant() {
        this.mark();
        for (BlockPos pos : this.flowers) {
            check(this.level.getBlockState(pos).isAir(), () -> "something is left at " + pos);
            this.level.setBlockAndUpdate(pos, Blocks.POPPY.defaultBlockState());
        }
        this.gardeners.forEach(gardener -> gardener.player().getInventory().clearContent());
        this.stage = Stage.PLANTING;
    }

    private void act(Trial trial) {
        this.mark();
        for (int i = 0; i < this.minedBefore.length; i++) {
            this.minedBefore[i] = this.gardeners.get(i).mined();
        }
        this.actions.clear();
        this.checkedByTurn.clear();
        this.stage = Stage.ACTING;
        trial.act().run();
    }

    private boolean finish(Trial trial) {
        for (Gardener gardener : this.gardeners) {
            check(this.isAnswered(gardener), "an acknowledgement was taken back");
            for (BlockPos pos : this.flowers) {
                BlockState known = this.lastKnown(gardener, pos);
                BlockState live = this.level.getBlockState(pos);
                check(known == live, () -> gardener.player() + " has " + known + " at " + pos + " instead of " + live);
            }
        }
        boolean wasAboutIt = trial.outcome().getAsBoolean();

        // The level sends this in its next tick, and the next flowers come after that.
        for (BlockPos pos : this.flowers) {
            this.level.setBlockAndUpdate(pos, Blocks.AIR.defaultBlockState());
        }
        this.level.setBlockAndUpdate(this.marker, Blocks.AIR.defaultBlockState());
        this.drops().forEach(ItemEntity::discard);
        this.gardeners.forEach(gardener -> gardener.player().getInventory().clearContent());

        this.tries++;
        if (!wasAboutIt) {
            check(this.tries < MAX_TRIES, () -> "none of " + MAX_TRIES + " tries was about '" + trial.name() + "'");
            this.placePlayers(trial);
        }
        return wasAboutIt;
    }

    private void startBreaking(Gardener gardener, BlockPos block, Block result) {
        int sequence = gardener.client().startBreaking(block, Direction.UP);
        this.actions.add(new Action(gardener, sequence, block, Set.of(result)));
    }

    /** The stone only fits once the flower is gone, so the break can't be left for later. */
    private void replaceFlower() {
        this.miner.player().getInventory().setItem(this.miner.player().getInventory().getSelectedSlot(),
                new ItemStack(Items.STONE, STONES));
        int breaking = this.miner.client().startBreaking(this.flower, Direction.UP);
        int placing = this.miner.client().useItemOn(this.flower.below(), Direction.UP);
        this.actions.add(new Action(this.miner, breaking, this.flower, Set.of(Blocks.AIR, Blocks.STONE)));
        this.actions.add(new Action(this.miner, placing, this.flower, Set.of(Blocks.STONE)));
    }

    /** About the turns if both breaks were checked. */
    private boolean bothBroken() {
        this.checkFlowers(Blocks.AIR, Blocks.AIR);
        this.checkMined(2, 0);
        return this.checkedByTurn.containsAll(this.flowers);
    }

    /**
     * About a race if the loser's break was open when the winner's happened: then it gets a correction of its own
     * besides the level's change. A break that comes later finds no flower, and vanilla corrects nothing.
     */
    private boolean oneWon() {
        this.checkFlowers(Blocks.AIR, Blocks.POPPY);
        boolean minerWon = this.miner.mined() > this.minedBefore[0];
        this.checkMined(minerWon ? 1 : 0, minerWon ? 0 : 1);

        Gardener winner = minerWon ? this.miner : this.rival;
        Gardener loser = minerWon ? this.rival : this.miner;
        check(this.changes(winner, Blocks.AIR) == 1, "the winner heard of the break more than once");
        return this.changes(loser, Blocks.AIR) == 2;
    }

    /** About the turns if the client got a correction: without an answer vanilla refuses it, and sends none. */
    private boolean refusedByTurn() {
        this.checkFlowers(Blocks.POPPY, Blocks.POPPY);
        this.checkMined(0, 0);
        return this.changes(this.miner, Blocks.POPPY) == 1;
    }

    /** About an open break if it was corrected, besides the level's change. A later one only begins to dig. */
    private boolean changeStayed() {
        this.checkFlowers(Blocks.STONE, Blocks.POPPY);
        this.checkMined(0, 0);
        return this.changes(this.miner, Blocks.STONE) == 2;
    }

    /** About an open break if vanilla refused it, which sends nothing. A turn corrects one from out of reach. */
    private boolean movedTooFar() {
        this.checkFlowers(Blocks.POPPY, Blocks.POPPY);
        this.checkMined(0, 0);
        return this.changes(this.miner, Blocks.POPPY) == 0;
    }

    /** About an open break if the stone came before the level could send that the flower is gone. */
    private boolean stonePlaced() {
        this.checkFlowers(Blocks.STONE, Blocks.POPPY);
        this.checkMined(1, 0);
        int left = this.miner.player().getInventory().countItem(Items.STONE);
        check(left == STONES - 1, () -> "the miner has " + left + " stones after placing one of " + STONES);
        return this.changes(this.miner, Blocks.AIR) == 0;
    }

    private void checkFlowers(Block expected, Block expectedOther) {
        BlockState state = this.level.getBlockState(this.flower);
        BlockState other = this.level.getBlockState(this.otherFlower);
        check(state.is(expected) && other.is(expectedOther), () -> "there are " + state + " and " + other
                + " instead of " + expected + " and " + expectedOther);
    }

    /** Each broken flower counts for who broke it, and has dropped once. */
    private void checkMined(int byMiner, int byRival) {
        int miner = this.miner.mined() - this.minedBefore[0];
        int rival = this.rival.mined() - this.minedBefore[1];
        check(miner == byMiner && rival == byRival, () -> "the miner broke " + miner + " flowers and the rival "
                + rival + " instead of " + byMiner + " and " + byRival);

        int dropped = 0;
        for (ItemEntity drop : this.drops()) {
            dropped += drop.getItem().getCount();
        }
        for (Gardener gardener : this.gardeners) {
            dropped += gardener.player().getInventory().countItem(Items.POPPY);
        }
        int items = dropped;
        check(items == byMiner + byRival, () -> (byMiner + byRival) + " broken flowers left " + items + " items");
    }

    private List<ItemEntity> drops() {
        AABB area = AABB.encapsulatingFullBlocks(this.flower, this.otherFlower).inflate(DROP_DISTANCE);
        return this.level.getEntitiesOfClass(ItemEntity.class, area, drop -> drop.getItem().is(Items.POPPY));
    }

    /**
     * Whether all actions of a client are acknowledged. With an acknowledgement the client gives up its predictions up
     * to that number and shows what it was told, so that has to be right by then.
     */
    private boolean isAnswered(Gardener gardener) {
        Map<BlockPos, Block> known = new HashMap<>();
        this.flowers.forEach(pos -> known.put(pos, Blocks.POPPY));
        List<Action> waiting = new ArrayList<>(this.actions);
        waiting.removeIf(action -> action.gardener() != gardener);
        int last = waiting.isEmpty() ? 0 : waiting.getLast().sequence();

        int acknowledged = 0;
        for (Observation observation : gardener.view().since(this.markOf(gardener), Observation.class)) {
            if (observation instanceof BlockChanged change && known.containsKey(change.block())) {
                Block before = known.put(change.block(), change.state().getBlock());
                check(before == Blocks.POPPY || !change.state().is(Blocks.POPPY),
                        () -> gardener.player() + " saw the flower at " + change.block() + " come back");
            } else if (observation instanceof ActionsAcknowledged ack) {
                int previous = acknowledged;
                check(ack.sequence() > previous && ack.sequence() <= last, () -> gardener.player() + " got " + ack
                        + " after " + previous + ", and the last action was " + last);
                acknowledged = ack.sequence();
                while (!waiting.isEmpty() && waiting.getFirst().sequence() <= acknowledged) {
                    Action action = waiting.removeFirst();
                    Block block = known.get(action.block());
                    check(action.results().contains(block), () -> gardener.player() + " got " + ack + " for " + action
                            + " while it knew of " + block);
                }
            }
        }
        gardener.view().checkConnected();
        return waiting.isEmpty();
    }

    private BlockState lastKnown(Gardener gardener, BlockPos block) {
        BlockState known = Blocks.POPPY.defaultBlockState();
        for (BlockChanged change : gardener.view().since(this.markOf(gardener), BlockChanged.class)) {
            if (change.block().equals(block)) {
                known = change.state();
            }
        }
        return known;
    }

    /** How often a client was told that this is where the first flower was. */
    private int changes(Gardener gardener, Block block) {
        int count = 0;
        for (BlockChanged change : gardener.view().since(this.markOf(gardener), BlockChanged.class)) {
            if (change.block().equals(this.flower) && change.state().is(block)) {
                count++;
            }
        }
        return count;
    }

    private boolean heardByAll(Predicate<BlockChanged> wanted) {
        boolean heard = true;
        for (Gardener gardener : this.gardeners) {
            gardener.view().checkConnected();
            heard &= gardener.view().find(this.markOf(gardener), BlockChanged.class, wanted) != null;
        }
        return heard;
    }

    private void mark() {
        for (int i = 0; i < this.marks.length; i++) {
            this.marks[i] = this.gardeners.get(i).view().mark();
        }
    }

    private long markOf(Gardener gardener) {
        return this.marks[this.gardeners.indexOf(gardener)];
    }

    private void startLevelTick(ServerLevel ticked) {
        if (ticked != this.level || this.stage != Stage.ACTING) {
            return;
        }
        if (this.interference != null) {
            this.interference.run();
            this.interference = null;
        }

        this.standing.clear();
        for (BlockPos pos : this.flowers) {
            if (this.level.getBlockState(pos).is(Blocks.POPPY)) {
                this.standing.add(pos);
            }
        }
    }

    private void endLevelTick(ServerLevel ticked) {
        if (ticked != this.level || this.stage != Stage.ACTING) {
            return;
        }
        for (BlockPos pos : this.standing) {
            if (this.level.getBlockState(pos).isAir()) {
                this.checkedByTurn.add(pos);
            }
        }
    }
}
