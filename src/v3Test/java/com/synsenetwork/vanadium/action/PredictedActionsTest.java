package com.synsenetwork.vanadium.action;

import com.synsenetwork.vanadium.action.ReadingClient.BlockSent;
import com.synsenetwork.vanadium.action.ReadingClient.LevelSent;
import com.synsenetwork.vanadium.live.Threads;
import com.synsenetwork.vanadium.publication.Image;
import com.synsenetwork.vanadium.publication.Kind;
import com.synsenetwork.vanadium.publication.Plan;
import com.synsenetwork.vanadium.publication.Publications;
import com.synsenetwork.vanadium.publication.PublishResult;
import com.synsenetwork.vanadium.publication.Slot;
import com.synsenetwork.vanadium.publication.SlotKey;
import com.synsenetwork.vanadium.session.OutputLimits;
import com.synsenetwork.vanadium.session.PacketGroup;
import com.synsenetwork.vanadium.session.PacketOutput;
import com.synsenetwork.vanadium.session.PredictedAction;
import com.synsenetwork.vanadium.session.SessionRoute;
import com.synsenetwork.vanadium.terrain.CollisionShape;
import com.synsenetwork.vanadium.terrain.ShapeDependence;
import com.synsenetwork.vanadium.terrain.TerrainBlock;
import com.synsenetwork.vanadium.terrain.TerrainSection;
import com.synsenetwork.vanadium.terrain.TerrainView;
import com.synsenetwork.vanadium.turn.TurnHandle;
import com.synsenetwork.vanadium.turn.TurnPool;
import com.synsenetwork.vanadium.turn.TurnPriority;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
import net.minecraft.network.protocol.game.ServerboundPunchPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemOnPacket;
import net.minecraft.network.protocol.game.ServerboundUseItemPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The test's thread is the host and every event loop. Its live level is a set of plants that are broken. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
final class PredictedActionsTest {
    private static final int WORKERS = 2;
    private static final int GRASS = 5;
    private static final TerrainBlock GRASS_BLOCK =
            new TerrainBlock(GRASS, CollisionShape.EMPTY, ShapeDependence.NONE);
    private static final Kind<TerrainSection> SECTION = Kind.inMemory(1, "test section");
    private static final Vec3 EYE = new Vec3(8.0, 1.6, 8.0);

    /** Grass that nobody at {@link #EYE} reaches. */
    private static final BlockPos FAR = new BlockPos(8, 15, 8);

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    private final AtomicReference<@Nullable Throwable> failure = new AtomicReference<>();
    private final Publications publications = new Publications(WORKERS + 1, 8, 16);
    private final TurnPool pool = new TurnPool(WORKERS, 64, 1, (_, thrown) -> this.failure.set(thrown));

    /** The server thread's, which looks at it between two things. */
    private final ReadyActions ready = new ReadyActions(Thread.currentThread());

    /** Lets the workers go that {@link #holdWorkers} keeps. */
    private final CountDownLatch release = new CountDownLatch(1);

    /** The live level, and how often a block of it was broken. */
    private final Set<BlockPos> broken = new HashSet<>();
    private final List<BlockPos> breaks = new ArrayList<>();
    private boolean loaded = true;

    /** Broken since the level sent its changes last. */
    private final List<BlockPos> unsent = new ArrayList<>();
    private final List<Player> players = new ArrayList<>();

    /** One connection with its player. */
    private final class Player implements ActionHost {
        final ReadingClient client = new ReadingClient();
        final PacketOutput output;
        final PredictedActions actions;

        /** Vanilla's, which the next tick empties. */
        final List<Packet<?>> queue = new ArrayList<>();

        /** What can't be handled before its tick. */
        Predicate<Packet<?>> waitsForTick = packet -> packet instanceof ServerboundUseItemPacket;
        final List<String> done = new ArrayList<>();
        int inventoriesSent;
        boolean teleporting;

        /** Moves that a turn has worked out and that are not handled yet. */
        int readyMoves;
        Runnable duringBreak = () -> { };

        Player(OutputLimits limits) {
            this.output = PacketOutput.open(this.client, limits);
            this.actions = new PredictedActions(this.output, Level.OVERWORLD, this,
                    new BreakTurn(publications, pool, 0), ready);
            players.add(this);
        }

        /** As the listener's handler does. Returns whether vanilla's ran. */
        boolean breakBlock(int sequence, BlockPos pos, boolean teleporting) {
            ServerboundPlayerActionPacket packet = packet(Action.START_DESTROY_BLOCK, pos, sequence);
            if (this.actions.receive(packet, teleporting)) {
                return false;
            }
            this.runVanilla(packet);
            return true;
        }

        void breakBlock(int sequence, BlockPos pos) {
            this.breakBlock(sequence, pos, false);
        }

        void useItem(int sequence) {
            assertFalse(this.actions.receive(
                    new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, sequence, 0.0F, 0.0F), false));
            this.actions.noteHandled(sequence);
            this.done.add("use " + sequence);
        }

        /** On the event loop. */
        void arrive(Packet<?> packet) {
            this.actions.arrive(packet);
            this.queue.add(packet);
        }

        void arriveBreak(int sequence, BlockPos pos) {
            this.arrive(packet(Action.START_DESTROY_BLOCK, pos, sequence));
        }

        /** At the start of a tick. */
        void handleQueue() {
            for (Packet<?> packet : this.queue) {
                if (this.actions.begin(packet)) {
                    this.handle(packet);
                }
            }
            this.queue.clear();
        }

        /** Vanilla sends the packet past the output, whether the client reads or not. */
        void changeLevel(ResourceKey<Level> level) {
            this.actions.respawn(level, 0);
            this.client.sendVanilla(new LevelSent(level));
        }

        /** Vanilla's handler. */
        private void runVanilla(ServerboundPlayerActionPacket packet) {
            if (broken.add(packet.getPos())) {
                breaks.add(packet.getPos());
                unsent.add(packet.getPos());
            }
            this.done.add("break " + packet.getSequence());
            this.duringBreak.run();
            this.actions.noteHandled(packet.getSequence());
        }

        @Override
        public @Nullable BreakInput capture(ServerboundPlayerActionPacket packet) {
            if (packet.getAction() != Action.START_DESTROY_BLOCK || !loaded || broken.contains(packet.getPos())) {
                return null;
            }
            return new BreakInput(PredictedActionsTest.this::terrain, packet.getPos(), GRASS, EYE, 5.5);
        }

        @Override
        public boolean isLoaded(BlockPos pos) {
            return loaded;
        }

        @Override
        public boolean isUnchanged(BreakInput input) {
            return loaded && !broken.contains(input.pos());
        }

        @Override
        public boolean canHandleNow(Packet<?> packet) {
            return !this.waitsForTick.test(packet);
        }

        @Override
        public boolean hasReadyMove() {
            return this.readyMoves > 0;
        }

        @Override
        public void handle(Packet<?> packet) {
            switch (packet) {
                case ServerboundPlayerActionPacket action -> {
                    if (!this.actions.receive(action, this.teleporting)) {
                        this.runVanilla(action);
                    }
                }
                case ServerboundUseItemPacket use -> this.useItem(use.sequence());
                case ServerboundMovePlayerPacket move -> {
                    this.readyMoves--;
                    this.done.add("move " + move.getX(0.0));
                }
                default -> this.done.add(packet.type().id().getPath());
            }
        }

        @Override
        public void sendChanges(BlockPos pos) {
            if (unsent.remove(pos)) {
                players.forEach(player -> player.client.sendVanilla(gone(pos)));
            }
        }

        @Override
        public void correctBlock(BlockPos pos) {
            if (loaded) {
                this.client.sendVanilla(new BlockSent(pos, broken.contains(pos)));
            }
        }

        @Override
        public void correctInventory() {
            this.inventoriesSent++;
        }
    }

    private static ServerboundPlayerActionPacket packet(Action action, BlockPos pos, int sequence) {
        return new ServerboundPlayerActionPacket(action, pos, Direction.UP, sequence);
    }

    private static Packet<?> ack(int sequence) {
        return new ClientboundBlockChangedAckPacket(sequence);
    }

    private static Packet<?> gone(BlockPos pos) {
        return new BlockSent(pos, true);
    }

    private static Packet<?> there(BlockPos pos) {
        return new BlockSent(pos, false);
    }

    private static Packet<?> move(double x) {
        return new ServerboundMovePlayerPacket.Pos(x, 0.0, 0.0, true, false);
    }

    private static BlockPos plant(int index) {
        return new BlockPos(6 + index % 4, 0, 6 + index / 4 % 4);
    }

    private Slot<TerrainSection> sectionSlot() {
        return this.publications.slots().slot(new SlotKey<>(0, SECTION, 0));
    }

    private TerrainView terrain(Plan plan, TurnHandle owner) {
        return (_, _, _) -> plan.require(this.sectionSlot()).value();
    }

    private void publishSection(TerrainSection section) {
        Plan plan = this.publications.newPlan();
        Image<TerrainSection> image = plan.require(this.sectionSlot());
        plan.create(image, section);
        assertEquals(PublishResult.APPLIED, this.publications.publisher(WORKERS).publish(plan));
    }

    /** Grass at every {@link #plant} and at {@link #FAR}. */
    private void captureTerrain() {
        TerrainSection section =
                TerrainSection.air(0, 0, 0).withBlock(FAR.getX(), FAR.getY(), FAR.getZ(), GRASS_BLOCK);
        for (int i = 0; i < 16; i++) {
            BlockPos pos = plant(i);
            section = section.withBlock(pos.getX(), pos.getY(), pos.getZ(), GRASS_BLOCK);
        }
        this.publishSection(section);
    }

    private Player join() {
        return new Player(OutputLimits.DEFAULT);
    }

    /** No other turn begins before {@link #release}. */
    private void holdWorkers() {
        CountDownLatch held = new CountDownLatch(WORKERS);
        for (int i = 0; i < WORKERS; i++) {
            TurnHandle handle = this.pool.admit(TurnPriority.ORDINARY, i, (_, _) -> {
                held.countDown();
                Threads.await(this.release);
            });
            assertNotNull(handle);
            handle.signal();
        }
        Threads.await(held);
    }

    /** In the order of a server tick: checked breaks, the level's changes, connections. */
    private void tick() {
        for (Player player : this.players) {
            player.actions.settleChecked();
        }
        for (BlockPos pos : this.unsent) {
            for (Player player : this.players) {
                player.client.sendVanilla(gone(pos));
            }
        }
        this.unsent.clear();
        for (Player player : this.players) {
            player.actions.endTick(false);
            player.client.runEventLoop();
        }
    }

    /** Lets the server thread come between two things, without a tick, until the client has been sent so much. */
    private void awaitWritten(Player player, int count) {
        Threads.await(() -> {
            this.ready.runNext();
            player.client.runEventLoop();
            return player.client.written.size() >= count;
        }, "nothing was sent before the tick");
    }

    /** Settles breaks by their verdicts alone until so many of the player's are done. */
    private void awaitChecked(Player player, int count) {
        Threads.await(() -> {
            player.actions.settleChecked();
            return player.done.size() >= count;
        }, "the turn checked no break");
    }

    @AfterEach
    void noTurnFailed() {
        this.release.countDown();
        this.pool.close();
        assertNull(this.failure.get());
    }

    @Test
    void aCheckedBreakHappensOnceAndIsAcknowledgedBehindItsChange() {
        this.captureTerrain();
        Player player = this.join();
        assertFalse(player.breakBlock(1, plant(0), false));
        assertEquals(List.of(), this.breaks);

        this.awaitChecked(player, 1);
        // A turn of the output is queued before vanilla sends the change. The acknowledgement must not get into it.
        Packet<?> earlier = there(plant(9));
        player.output.tryAppend(PacketGroup.ofSmall(earlier));
        this.tick();
        this.tick();
        assertEquals(List.of(plant(0)), this.breaks);
        assertEquals(List.of(earlier, gone(plant(0)), ack(1)), player.client.written);
    }

    @Test
    void aBlockThatIsNoLongerThereIsCorrectedInsteadOfBroken() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.breakBlock(1, plant(0));
        this.broken.add(plant(0));

        player.actions.settleAll();
        this.tick();
        assertEquals(List.of(), this.breaks);
        assertEquals(List.of(), player.done);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);
    }

    @Test
    void aTurnRefusesWhatIsOutOfReachOrNotInTheTerrain() {
        this.captureTerrain();
        Player player = this.join();
        BlockPos unknown = new BlockPos(8, 1, 8);
        player.breakBlock(1, FAR);
        player.breakBlock(2, unknown);

        Threads.await(() -> {
            player.actions.settleChecked();
            player.client.runEventLoop();
            return player.client.written.size() == 2;
        }, "the turn refused nothing");
        this.tick();
        assertEquals(List.of(), this.breaks);
        assertEquals(List.of(there(FAR), there(unknown), ack(1), ack(2)), player.client.written);
    }

    @Test
    void theNextActionTakesAnOpenBreakBackAndALateVerdictDoesNothing() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.breakBlock(1, plant(0));
        player.breakBlock(2, plant(1));
        player.useItem(3);
        assertEquals(List.of("break 1", "break 2", "use 3"), player.done);

        // The turn goes through its requests in order: once it has checked the next one, it has passed those two.
        this.release.countDown();
        player.breakBlock(4, plant(2));
        this.awaitChecked(player, 4);
        this.tick();
        assertEquals(List.of(plant(0), plant(1), plant(2)), this.breaks);
        assertEquals(List.of(gone(plant(0)), gone(plant(1)), gone(plant(2)), ack(1), ack(2), ack(4)),
                player.client.written);
    }

    /** With nothing captured, the workers held or the queue full, the server thread goes on alone. */
    @Test
    void neitherAWorkerNorTerrainIsWaitedFor() {
        this.holdWorkers();
        Player player = this.join();
        player.breakBlock(1, plant(0));
        for (int i = 0; i <= PredictedActions.MAX_OPEN_TICKS; i++) {
            this.tick();
        }
        assertEquals(List.of(plant(0)), this.breaks);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);

        for (int i = 1; i < 16; i++) {
            player.breakBlock(i + 1, plant(i));
        }
        this.broken.clear();
        player.breakBlock(17, plant(0));
        player.breakBlock(18, plant(1));
        player.actions.settleAll();
        assertEquals(18, player.done.size());
    }

    @Test
    void missingTerrainEndsTheTurnAndNotTheBreak() {
        Player player = this.join();
        player.breakBlock(1, plant(0));
        for (int i = 0; i <= PredictedActions.MAX_OPEN_TICKS; i++) {
            this.tick();
        }
        assertEquals(List.of(plant(0)), this.breaks);
    }

    @Test
    void ofTwoPlayersOneBreaksTheBlockAndBothAreAnswered() {
        this.captureTerrain();
        Player first = this.join();
        Player second = this.join();
        first.breakBlock(1, plant(0));
        second.breakBlock(1, plant(0));

        Threads.await(() -> {
            this.tick();
            return first.client.written.contains(ack(1)) && second.client.written.contains(ack(1));
        }, "a player was not answered");
        assertEquals(List.of(plant(0)), this.breaks);
        for (Player player : List.of(first, second)) {
            int change = player.client.written.indexOf(gone(plant(0)));
            assertTrue(change >= 0 && change < player.client.written.indexOf(ack(1)));
            assertFalse(player.client.written.contains(there(plant(0))));
        }
    }

    @Test
    void anotherLevelEndsOpenBreaksAndBeginsANewCount() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.useItem(50);
        this.tick();
        player.breakBlock(51, plant(0));
        player.actions.respawn(Level.NETHER, 0);

        // Sent before the client knew. Vanilla would break the block at the same place in the new level.
        assertFalse(player.breakBlock(52, plant(1), true));
        this.release.countDown();
        this.tick();
        assertEquals(List.of(), this.breaks);

        player.useItem(1);
        this.tick();
        assertEquals(List.of(ack(50), ack(0), ack(1)), player.client.written);
    }

    /** As when an advancement's function teleports the player who earned it. */
    @Test
    void aBreakThatSendsThePlayerToAnotherLevelIsNotAcknowledgedThere() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.breakBlock(50, plant(0));
        player.breakBlock(51, plant(1));
        player.duringBreak = () -> player.actions.respawn(Level.NETHER, 0);
        player.actions.settleAll();

        assertEquals(List.of(plant(0)), this.breaks);
        this.tick();
        player.duringBreak = () -> { };
        player.useItem(1);
        this.tick();
        assertEquals(List.of(ack(0), gone(plant(0)), ack(1)), player.client.written);
    }

    /** Death and respawn: the client keeps its predictions, so they have to be ended. */
    @Test
    void aRespawnInTheSameLevelCorrectsOpenBreaks() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.breakBlock(1, plant(0));
        player.breakBlock(2, plant(1));
        player.actions.respawn(Level.OVERWORLD, 0);

        this.release.countDown();
        this.tick();
        player.useItem(3);
        this.tick();
        assertEquals(List.of(), this.breaks);
        assertEquals(List.of(there(plant(0)), there(plant(1)), ack(1), ack(2), ack(3)), player.client.written);
    }

    @Test
    void aPlayerWhoComesBackHasNothingOfTheirEarlierConnection() {
        this.captureTerrain();
        this.holdWorkers();
        Player earlier = this.join();
        earlier.breakBlock(7, plant(0));
        earlier.actions.close();
        earlier.actions.close();
        earlier.client.closeConnection();
        this.players.remove(earlier);

        Player later = this.join();
        later.breakBlock(1, plant(1));
        this.release.countDown();
        this.awaitChecked(later, 1);
        earlier.actions.settleChecked();
        earlier.actions.endTick(false);
        earlier.client.runEventLoop();
        this.tick();
        assertEquals(List.of(plant(1)), this.breaks);
        assertEquals(List.of(gone(plant(1)), ack(1)), later.client.written);
        assertEquals(List.of(), earlier.client.written);
    }

    @Test
    void aClientThatDoesNotReadHoldsNobodyUpAndGetsItsLastNumber() {
        int count = 3 * PredictedActions.MAX_UNSETTLED;
        Player slow = new Player(new OutputLimits(2, 1024, 2, 1024, Long.MAX_VALUE));
        Player other = this.join();
        slow.client.setReads(false);
        for (int i = 1; i <= count; i++) {
            slow.useItem(i);
            other.useItem(i);
            this.tick();
        }
        assertEquals(count, slow.done.size());
        assertEquals(List.of(), slow.client.written);
        assertEquals(ack(count), other.client.written.getLast());

        slow.client.setReads(true);
        this.tick();
        this.tick();
        int last = 0;
        for (Packet<?> packet : slow.client.written) {
            int sequence = ((ClientboundBlockChangedAckPacket) packet).sequence();
            assertTrue(sequence > last, () -> "after " + slow.client.written);
            last = sequence;
        }
        assertEquals(count, last);
    }

    @Test
    void twoNewLevelsWhileTheClientDoesNotReadEndInTheSecond() {
        Player player = new Player(new OutputLimits(1, 1024, 1, 1024, Long.MAX_VALUE));
        player.client.setReads(false);
        player.useItem(40);
        player.useItem(41);
        this.tick();
        player.actions.respawn(Level.NETHER, 0);
        player.actions.respawn(Level.OVERWORLD, 0);
        player.useItem(1);
        this.tick();

        player.client.setReads(true);
        for (int i = 0; i < 4; i++) {
            this.tick();
        }
        assertEquals(ack(1), player.client.written.getLast());
        player.useItem(2);
        this.tick();
        assertEquals(ack(2), player.client.written.getLast());
    }

    @Test
    void aClosedOutputStopsNoAction() {
        this.captureTerrain();
        Player player = this.join();
        player.output.close();
        assertTrue(player.breakBlock(1, plant(0), false));
        player.useItem(2);
        player.actions.respawn(Level.NETHER, 0);
        this.tick();
        assertEquals(List.of(plant(0)), this.breaks);
        assertEquals(List.of("break 1", "use 2"), player.done);
        assertFalse(player.client.written.contains(ack(2)));
    }

    @Test
    void aMissingChunkIsRefusedInsteadOfLoaded() {
        Player player = this.join();
        this.loaded = false;
        assertFalse(player.breakBlock(1, plant(0), false));
        assertTrue(player.actions.receive(new ServerboundUseItemOnPacket(InteractionHand.MAIN_HAND,
                new BlockHitResult(Vec3.atCenterOf(plant(0)), Direction.UP, plant(0), false), 2), false));
        this.tick();
        assertEquals(List.of(), player.done);
        assertEquals(1, player.inventoriesSent);
        assertEquals(List.of(ack(2)), player.client.written);
    }

    /** The client counts from 1 again in the new level, so a late 50 would end predictions that it just made. */
    @Test
    void anAcknowledgementThatWaitsForTheClientIsDroppedWithItsLevel() {
        Player player = this.join();
        player.client.setReads(false);
        player.useItem(50);
        this.tick();
        player.changeLevel(Level.NETHER);
        this.tick();
        assertEquals(List.of(new LevelSent(Level.NETHER)), player.client.written);

        player.useItem(1);
        this.tick();
        player.client.setReads(true);
        this.tick();
        assertEquals(List.of(new LevelSent(Level.NETHER), ack(0), ack(1)), player.client.written);
    }

    /** The level is the same one in the end, but the client made it anew. */
    @Test
    void comingBackToALevelDoesNotBringItsAcknowledgementsBack() {
        Player player = this.join();
        player.client.setReads(false);
        player.useItem(50);
        this.tick();
        player.changeLevel(Level.NETHER);
        player.useItem(30);
        this.tick();
        player.changeLevel(Level.OVERWORLD);
        player.useItem(1);
        this.tick();

        player.client.setReads(true);
        this.tick();
        assertEquals(List.of(new LevelSent(Level.NETHER), new LevelSent(Level.OVERWORLD), ack(0), ack(0), ack(1)),
                player.client.written);
    }

    /** Two changes in one tick, while the first still waits for room: the receipts only hear of the second later. */
    @Test
    void aChangeThatTheReceiptsHaveNotHeardOfDropsAcknowledgementsToo() {
        Player player = new Player(new OutputLimits(1, 1024, 1, 1024, Long.MAX_VALUE));
        player.client.setReads(false);
        player.useItem(50);
        this.tick();
        player.changeLevel(Level.NETHER);
        player.changeLevel(Level.OVERWORLD);

        player.client.setReads(true);
        this.tick();
        this.tick();
        player.useItem(1);
        this.tick();
        assertFalse(player.client.written.contains(ack(50)));
        assertEquals(ack(1), player.client.written.getLast());
    }

    /** Death and respawn: the client keeps its level and waits for the answer. */
    @Test
    void aWaitingAcknowledgementOutlivesARespawnInTheSameLevel() {
        Player player = this.join();
        player.client.setReads(false);
        player.useItem(50);
        this.tick();
        player.changeLevel(Level.OVERWORLD);
        this.tick();

        player.client.setReads(true);
        this.tick();
        assertEquals(List.of(new LevelSent(Level.OVERWORLD), ack(50)), player.client.written);
    }

    /** What counts is what the client is sent first, not what the server thread has decided meanwhile. */
    @Test
    void anAcknowledgementWrittenBeforeTheNewLevelStillCounts() {
        Player player = this.join();
        player.client.setReads(false);
        player.useItem(50);
        this.tick();
        // Puts a turn of the output in front of the respawn.
        player.client.setReads(true);
        player.changeLevel(Level.NETHER);
        this.tick();
        assertEquals(List.of(ack(50), ack(0), new LevelSent(Level.NETHER)), player.client.written);
    }

    /** The action came from the level that the open break took its player away from. */
    @Test
    void anActionIsDroppedIfTheBreaksBeforeItChangeTheLevel() {
        this.holdWorkers();
        Player player = this.join();
        player.duringBreak = () -> player.changeLevel(Level.NETHER);
        player.breakBlock(50, plant(0));
        assertTrue(player.actions.receive(
                new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 51, 0.0F, 0.0F), false));
        assertEquals(List.of("break 50"), player.done);
    }

    @Test
    void aBreakBeyondTheOpenOnesIsDroppedIfTheyChangeTheLevel() {
        this.holdWorkers();
        Player player = this.join();
        player.duringBreak = () -> player.changeLevel(Level.NETHER);
        for (int i = 0; i < PredictedActions.MAX_OPEN; i++) {
            player.breakBlock(50 + i, plant(i));
        }
        assertFalse(player.breakBlock(50 + PredictedActions.MAX_OPEN, FAR, false));
        player.actions.settleAll();
        assertEquals(List.of("break 50"), player.done);
    }

    /** A second teleport, such as from a command, outdates the confirmation that brings the client's first word. */
    @Test
    void theFirstConfirmationFromTheNewLevelLetsItsActionsThrough() {
        Player player = this.join();
        player.actions.respawn(Level.NETHER, 4);
        ServerboundUseItemPacket use = new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 1, 0.0F, 0.0F);
        player.actions.confirmTeleport(4);
        assertTrue(player.actions.receive(use, true));

        player.actions.confirmTeleport(5);
        assertFalse(player.actions.receive(use, true));
    }

    @Test
    void aBreakNeedsNoTick() {
        this.captureTerrain();
        Player player = this.join();
        player.arriveBreak(1, plant(0));
        this.awaitWritten(player, 2);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);

        // Vanilla's queue still has the packet, and the level its list of changes.
        player.handleQueue();
        this.tick();
        assertEquals(List.of(plant(0)), this.breaks);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);
    }

    /** What the first tick hands to a worker is not left for the end of that tick. */
    @Test
    void aBreakFromTheTicksOwnQueueIsAnsweredOnceItIsChecked() {
        this.captureTerrain();
        Player player = this.join();
        this.ready.setHeld(true);
        player.arriveBreak(1, plant(0));
        this.ready.runNext();
        assertEquals(List.of(), this.breaks);
        player.handleQueue();

        this.ready.setHeld(false);
        this.awaitWritten(player, 2);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);
    }

    @Test
    void terrainThatNobodyHasCopiedIsNotWaitedFor() {
        Player player = this.join();
        player.arriveBreak(1, plant(0));
        this.awaitWritten(player, 2);
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);
    }

    @Test
    void whatCameBeforeABreakIsHandledBeforeItAndNobodyElsesPackets() {
        this.captureTerrain();
        Player player = this.join();
        Player other = this.join();
        other.arrive(ServerboundPunchPacket.INSTANCE);
        player.arrive(ServerboundClientTickEndPacket.INSTANCE);
        player.arriveBreak(1, plant(0));
        player.arrive(ServerboundClientTickEndPacket.INSTANCE);
        this.awaitWritten(player, 2);
        assertEquals(List.of("client_tick_end", "break 1"), player.done);
        assertEquals(List.of(), other.done);

        player.handleQueue();
        other.handleQueue();
        assertEquals(List.of("client_tick_end", "break 1", "client_tick_end"), player.done);
        assertEquals(1, other.done.size());
    }

    @Test
    void aBreakDoesNotOvertakeWhatHasToWaitForTheTick() {
        this.captureTerrain();
        Player player = this.join();
        player.arrive(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 1, 0.0F, 0.0F));
        player.arriveBreak(2, plant(0));
        this.ready.runNext();
        assertEquals(List.of(), player.done);

        player.handleQueue();
        this.awaitChecked(player, 2);
        this.tick();
        assertEquals(List.of("use 1", "break 2"), player.done);
        assertEquals(List.of(gone(plant(0)), ack(2)), player.client.written);
    }

    /** The level has yet to send what the item did. An acknowledgement of the break would end that prediction, too. */
    @Test
    void anEarlyBreakDoesNotAcknowledgeAnItemUsedInTheSameTick() {
        this.captureTerrain();
        Player player = this.join();
        player.useItem(1);
        player.arriveBreak(2, plant(0));
        this.awaitWritten(player, 1);
        assertEquals(List.of(gone(plant(0))), player.client.written);

        this.ready.runNext();
        player.client.runEventLoop();
        assertEquals(1, player.client.written.size());
        this.tick();
        assertEquals(ack(2), player.client.written.getLast());
    }

    /** A held break: its end waits until vanilla would take it, and is not lost. */
    @Test
    void theEndOfADigWaitsUntilItIsTimeAndIsAnsweredBehindItsChange() {
        Player player = this.join();
        player.waitsForTick = packet -> packet instanceof ServerboundPlayerActionPacket action
                && action.getAction() == Action.STOP_DESTROY_BLOCK;
        player.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(0), 1));
        this.ready.runNext();
        assertEquals(List.of(), this.breaks);

        player.waitsForTick = _ -> false;
        player.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(1), 2));
        this.awaitWritten(player, 3);
        assertEquals(List.of(gone(plant(0)), gone(plant(1)), ack(2)), player.client.written);
    }

    @Test
    void ofTwoEarlyBreaksOfABlockOneHappensAndBothAreAnswered() {
        this.captureTerrain();
        Player first = this.join();
        Player second = this.join();
        first.arriveBreak(1, plant(0));
        second.arriveBreak(1, plant(0));
        Threads.await(() -> {
            this.ready.runNext();
            first.client.runEventLoop();
            second.client.runEventLoop();
            return first.client.written.contains(ack(1)) && second.client.written.contains(ack(1));
        }, "a player was not answered");
        assertEquals(List.of(plant(0)), this.breaks);
        for (Player player : List.of(first, second)) {
            assertEquals(gone(plant(0)), player.client.written.getFirst());
        }
    }

    @Test
    void anEarlyAcknowledgementWaitsForAClientThatDoesNotRead() {
        this.captureTerrain();
        Player player = this.join();
        player.client.setReads(false);
        player.arriveBreak(1, plant(0));
        this.awaitWritten(player, 1);
        this.ready.runNext();
        player.client.runEventLoop();
        assertEquals(List.of(gone(plant(0))), player.client.written);

        player.client.setReads(true);
        player.client.runEventLoop();
        assertEquals(List.of(gone(plant(0)), ack(1)), player.client.written);
    }

    @Test
    void aBreakFromTheLevelBeforeDoesNotHappenEarly() {
        this.captureTerrain();
        Player player = this.join();
        player.teleporting = true;
        player.arriveBreak(50, plant(0));
        player.changeLevel(Level.NETHER);
        this.ready.runNext();
        player.handleQueue();
        this.tick();
        assertEquals(List.of(), this.breaks);
        assertFalse(player.client.written.contains(ack(50)));
    }

    @Test
    void nothingHappensEarlyOnceThePlayerHasLeftOrTheServerStops() {
        this.captureTerrain();
        Player left = this.join();
        left.arriveBreak(1, plant(0));
        left.actions.close();
        this.ready.runNext();

        Player last = this.join();
        last.arriveBreak(1, plant(1));
        this.ready.close();
        this.ready.runNext();
        assertEquals(List.of(), this.breaks);
    }

    /** A break can have vanilla run its tasks, and get to the same place again. */
    @Test
    void anotherConnectionWaitsUntilABreakIsDone() {
        Player player = this.join();
        Player other = this.join();
        player.duringBreak = () -> {
            other.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(1), 1));
            this.ready.runNext();
            assertEquals(List.of(), other.done);
        };
        player.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(0), 1));
        this.ready.runNext();
        assertEquals(List.of("break 1"), player.done);
        this.ready.runNext();
        assertEquals(List.of("break 1"), other.done);
    }

    /** Fails by the time limit if the other thread doesn't wake this one. */
    @Test
    void whatArrivesWakesTheServerThread() {
        Player player = this.join();
        player.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(0), 1));
        ReadyActions sleeping = new ReadyActions(Thread.currentThread());
        ReadySession session = new ReadySession(sleeping, player.actions);
        Thread.ofPlatform().daemon().start(session::announce);

        while (player.done.isEmpty()) {
            LockSupport.park(this);
            sleeping.runNext();
        }
        assertEquals(List.of("break 1"), player.done);
    }

    /** Each in its own client tick, which vanilla insists on. The third isn't worked out, so its tick takes it. */
    @Test
    void movesThatAreWorkedOutNeedNoTick() {
        Player player = this.join();
        for (int x = 1; x <= 3; x++) {
            player.arrive(move(x));
            player.arrive(ServerboundClientTickEndPacket.INSTANCE);
        }
        player.readyMoves = 2;
        player.actions.readyMoves().announce();
        this.ready.runNext();
        List<String> early = List.of("move 1.0", "client_tick_end", "move 2.0");
        assertEquals(early, player.done);

        player.handleQueue();
        assertEquals(List.of("move 1.0", "client_tick_end", "move 2.0", "client_tick_end", "move 3.0",
                "client_tick_end"), player.done);
    }

    /** The worker that owes the one player an answer keeps neither the other nor the tick. */
    @Test
    void aPlayerWhoseMoveIsNotWorkedOutHoldsNobodyElse() {
        Player held = this.join();
        Player other = this.join();
        held.arrive(move(1));
        other.arrive(move(2));
        other.readyMoves = 1;
        other.actions.readyMoves().announce();
        this.ready.runNext();
        assertEquals(List.of(), held.done);
        assertEquals(List.of("move 2.0"), other.done);

        held.handleQueue();
        assertEquals(List.of("move 1.0"), held.done);
    }

    @Test
    void aMoveDoesNotOvertakeWhatHasToWaitForTheTick() {
        Player player = this.join();
        player.arrive(move(1));
        player.arrive(new ServerboundUseItemPacket(InteractionHand.MAIN_HAND, 1, 0.0F, 0.0F));
        player.arrive(move(2));
        player.readyMoves = 2;
        player.actions.readyMoves().announce();
        this.ready.runNext();
        assertEquals(List.of("move 1.0"), player.done);

        player.handleQueue();
        assertEquals(List.of("move 1.0", "use 1", "move 2.0"), player.done);
    }

    /** The break is checked against the live player once more, who must not have gone on by then. */
    @Test
    void aMoveWaitsForTheBreakBeforeItAndGoesOnWithItsVerdict() {
        this.captureTerrain();
        this.holdWorkers();
        Player player = this.join();
        player.arriveBreak(1, plant(0));
        player.arrive(move(1));
        player.readyMoves = 1;
        player.actions.readyMoves().announce();
        this.ready.runNext();
        assertEquals(List.of(), player.done);

        this.release.countDown();
        Threads.await(() -> {
            this.ready.runNext();
            return player.done.size() == 2;
        }, "the move did not go on behind the break");
        assertEquals(List.of("break 1", "move 1.0"), player.done);
    }

    /** The server thread must not be kept from its tick by one client. */
    @Test
    void oneConnectionDoesOnlySoMuchAtATime() {
        Player player = this.join();
        int count = PredictedActions.MAX_ADVANCED + 1;
        for (int i = 1; i <= count; i++) {
            player.arrive(packet(Action.STOP_DESTROY_BLOCK, plant(0), i));
        }
        this.ready.runNext();
        assertEquals(PredictedActions.MAX_ADVANCED, player.done.size());
        this.ready.runNext();
        assertEquals(count, player.done.size());
    }

    /** Otherwise the server thread would do all of the player's breaks without a turn from then on. */
    @Test
    void breaksLeaveAFullQueueThoughTheirTerrainNeverComes() {
        TerrainSource missing = (_, _) -> (_, _, _) -> null;
        BreakTurn turn = new BreakTurn(this.publications, this.pool, 0);
        List<BreakRequest> requests = new ArrayList<>();
        ReadySession session = new ReadySession(this.ready, this.join().actions);
        this.holdWorkers();
        for (int i = 0; i < BreakTurn.MAX_QUEUED; i++) {
            BreakRequest request = request(missing, i, session);
            requests.add(request);
            assertTrue(turn.submit(request));
        }
        BreakRequest next = request(missing, 0, session);
        assertFalse(turn.submit(next));
        this.release.countDown();

        Threads.await(() -> turn.submit(next), "the queue still has no room");
        // A single answer lets the next request in. Its own answer comes after all the earlier ones.
        Threads.await(() -> next.verdict() != null, "the last break was never checked");
        assertEquals(BreakRequest.Verdict.UNCHECKED, next.verdict());
        for (BreakRequest request : requests) {
            assertEquals(BreakRequest.Verdict.UNCHECKED, request.verdict());
        }
        turn.retire();
    }

    private static BreakRequest request(TerrainSource terrain, int index, ReadySession session) {
        BlockPos pos = plant(index);
        return new BreakRequest(new BreakInput(terrain, pos, GRASS, EYE, 5.5),
                packet(Action.START_DESTROY_BLOCK, pos, index + 1),
                new PredictedAction(new SessionRoute(0, 1, 1), index + 1, List.of(pos)), 0, session);
    }
}
