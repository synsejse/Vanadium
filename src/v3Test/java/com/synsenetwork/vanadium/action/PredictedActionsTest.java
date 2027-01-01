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
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket.Action;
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
        final List<String> done = new ArrayList<>();
        int inventoriesSent;
        Runnable duringBreak = () -> { };

        Player(OutputLimits limits) {
            this.output = PacketOutput.open(this.client, limits);
            this.actions = new PredictedActions(this.output, this.client, Level.OVERWORLD, this,
                    new BreakTurn(publications, pool, 0));
            players.add(this);
        }

        /** As the listener's handler does. Returns whether vanilla's ran. */
        boolean breakBlock(int sequence, BlockPos pos, boolean teleporting) {
            ServerboundPlayerActionPacket packet = packet(Action.START_DESTROY_BLOCK, pos, sequence);
            if (this.actions.receive(packet, teleporting)) {
                return false;
            }
            this.handle(packet);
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

        /** Vanilla sends the packet past the output, whether the client reads or not. */
        void changeLevel(ResourceKey<Level> level) {
            this.actions.respawn(level, 0);
            this.client.sendVanilla(new LevelSent(level));
        }

        /** Vanilla's handler. */
        private void handle(ServerboundPlayerActionPacket packet) {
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
        public void replay(ServerboundPlayerActionPacket packet) {
            assertFalse(this.actions.receive(packet, false));
            this.handle(packet);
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

    /** Otherwise the server thread would do all of the player's breaks without a turn from then on. */
    @Test
    void settledBreaksLeaveAFullQueueThoughTheirTerrainNeverComes() {
        CountDownLatch asked = new CountDownLatch(1);
        TerrainSource missing = (_, _) -> (_, _, _) -> {
            asked.countDown();
            return null;
        };
        BreakTurn turn = new BreakTurn(this.publications, this.pool, 0);
        List<BreakRequest> requests = new ArrayList<>();
        // All of them share the one turn that asks for the terrain and then waits.
        this.holdWorkers();
        for (int i = 0; i < BreakTurn.MAX_QUEUED; i++) {
            BreakRequest request = request(missing, i);
            requests.add(request);
            assertTrue(turn.submit(request));
        }
        BreakRequest next = request(missing, 0);
        assertFalse(turn.submit(next));
        this.release.countDown();
        Threads.await(asked);

        requests.forEach(BreakRequest::markSettled);
        Threads.await(() -> turn.submit(next), "the settled breaks are still in the queue");
        turn.retire();
    }

    private static BreakRequest request(TerrainSource terrain, int index) {
        BlockPos pos = plant(index);
        return new BreakRequest(new BreakInput(terrain, pos, GRASS, EYE, 5.5),
                packet(Action.START_DESTROY_BLOCK, pos, index + 1),
                new PredictedAction(new SessionRoute(0, 1, 1), index + 1, List.of(pos)), 0);
    }
}
