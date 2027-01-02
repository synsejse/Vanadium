package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.locate.LocateGate;
import com.synsenetwork.vanadium.locate.LocateRequests;
import com.synsenetwork.vanadium.locate.LocateRequestsAccess;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundChatCommandPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.entity.ai.village.poi.PoiTypes;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * {@code /locate biome} and {@code /locate poi}, entered through the same handlers as the console's and a player's. The
 * answers are vanilla's own, which still searches in one piece for all others. While one search is held on its worker,
 * ticks go on and other searches end. A search of a player who leaves ends without an answer.
 *
 * <p>No chunk is generated for a search. Vanilla's turn for points of interest comes after ours, when all records are
 * in memory, so it doesn't wait for the disk either.
 */
final class LocateChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Where the searches for biomes begin, in blocks. All biomes of both dimensions are around it. */
    private static final Vec3 BIOME_ORIGIN = new Vec3(1_500.5, 60, -2_300.5);

    /** So far out that the End's main island, with its own biome, is not within Minecraft's radius. */
    private static final Vec3 HELD_ORIGIN = new Vec3(200_000.5, 60, 0.5);

    /** Away from every other chunk of the fixture. */
    private static final ChunkPos CHUNK = new ChunkPos(-181, 260);
    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** From the origin of the searches, in blocks along x. Two are equally far, and the last is nearer. */
    private static final int STONE_DISTANCE = 6;
    private static final int NEAR_STONE_DISTANCE = 3;

    private static final String LODESTONE = "locate poi minecraft:lodestone";
    private static final Identifier STORAGE = Identifier.withDefaultNamespace("locate_check_results");
    private static final String NAME = "LocateLeaver";
    private static final Field CONNECTION = Reflection.field(ServerCommonPacketListenerImpl.class, "connection");

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 120;
    private static final Duration LIMIT = Duration.ofSeconds(60);

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_locate_checks", "release");

    /** Holds the search that begins at one place, and lets all others pass. */
    private static final class HeldSearch implements LocateGate {
        private final BlockPos origin = BlockPos.containing(HELD_ORIGIN);
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public void beginTurn(BlockPos origin) {
            if (!origin.equals(this.origin)) {
                return;
            }
            this.worker.compareAndSet(null, Thread.currentThread());
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held search was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held search was interrupted", e);
            }
        }
    }

    private final DedicatedServer server;
    private final ServerLevel level;
    private final ServerLevel nether;
    private final ServerLevel end;
    private final LocateRequests requests;
    private final HeldSearch hold = new HeldSearch();

    /** Of the searches for points of interest. */
    private final BlockPos origin;
    private final BlockPos west;
    private final BlockPos east;
    private final BlockPos near;

    /** Of the held search, and of all others. */
    private final Replies heldReplies = new Replies();
    private final Replies replies = new Replies();

    /** What vanilla said to the same command. */
    private List<String> expected = List.of();

    private int heldTick;
    private @Nullable TestClient client;

    LocateChecks(MinecraftServer server) {
        this.server = (DedicatedServer) server;
        this.level = server.overworld();
        this.nether = Objects.requireNonNull(server.getLevel(Level.NETHER), "the Nether");
        this.end = Objects.requireNonNull(server.getLevel(Level.END), "the End");
        this.requests = ((LocateRequestsAccess) server).vanadium$locateRequests();

        this.origin = CHUNK.getBlockAt(8, this.level.getMinY() + GROUND_LAYERS, 8);
        this.west = this.origin.west(STONE_DISTANCE);
        this.east = this.origin.east(STONE_DISTANCE);
        this.near = this.origin.east(NEAR_STONE_DISTANCE);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        for (ServerLevel dimension : List.of(this.nether, this.end)) {
            for (Holder<Biome> biome : dimension.getChunkSource().getGenerator().getBiomeSource().possibleBiomes()) {
                this.scheduleBiome(checks, dimension, biome.getRegisteredName());
            }
        }
        this.scheduleBiome(checks, this.nether, "#minecraft:is_nether");
        checks.then("locate: a biome of another dimension is refused at once", this::checkMissingBiome);

        this.scheduleStones(checks);
        this.scheduleHeld(checks);
        this.scheduleRemovedStone(checks);
        checks.then("locate: whoever uses the result has it at once", this::checkObservedResults);
        this.scheduleLeaver(checks);
        checks.then("locate: clear the stones and let their chunk go", this::end);
    }

    /** Ours begins first, in the same tick: vanilla's search leaves a hint for the next one on its thread. */
    private void scheduleBiome(TickedChecks checks, ServerLevel dimension, String biome) {
        String command = "locate biome " + biome;
        CommandSourceStack source = this.source(this.replies, dimension, BIOME_ORIGIN);
        checks.then("locate: " + biome + ", on workers and by vanilla", () -> {
            this.enter(command, source);
            check(this.requests.size() == 1 && this.replies.take().isEmpty(), "the search is not under way");
            this.expected = this.vanilla(command, source);
        });
        checks.await("locate: " + biome + " is where vanilla finds it", LIMIT, () -> this.isAnsweredAsExpected(0));
    }

    /** Without a search, for which the level can't have the biome. */
    private void checkMissingBiome() {
        this.enter("locate biome minecraft:plains", this.source(this.replies, this.end, BIOME_ORIGIN));
        check(this.requests.size() == 0, "the End is searched for plains");
        this.checkReply("commands.locate.biome.not_found[minecraft:plains]");
    }

    private void scheduleStones(TickedChecks checks) {
        checks.then("locate: ask for a chunk", () ->
                this.level.getChunkSource().addTicketWithRadius(TICKET, CHUNK, 0));
        checks.await("locate: place two lodestones once it is there", LIMIT, () -> {
            if (this.level.getChunkSource().getChunkNow(CHUNK.x(), CHUNK.z()) == null) {
                return false;
            }
            this.level.setBlockAndUpdate(this.west, Blocks.LODESTONE.defaultBlockState());
            this.level.setBlockAndUpdate(this.east, Blocks.LODESTONE.defaultBlockState());
            return true;
        });
        checks.await("locate: both have a record", LIMIT, () -> this.hasRecord(this.west) && this.hasRecord(this.east));
    }

    /** The long search would take the host seconds. It finds nothing, as the biome is only around the main island. */
    private void scheduleHeld(TickedChecks checks) {
        checks.then("held locate: begin a search of the whole radius", () -> {
            this.requests.setGate(this.hold);
            this.enter("locate biome minecraft:the_end", this.source(this.heldReplies, this.end, HELD_ORIGIN));
            check(this.requests.size() == 1, "the search is not under way");
            this.heldTick = this.server.getTickCount();
        });
        checks.await("held locate: a worker of Vanadium has it", LIMIT, () -> {
            Thread worker = this.hold.worker.get();
            if (worker == null) {
                return false;
            }
            check(vanadium().turns().runningTurns().stream().anyMatch(turn -> turn.thread() == worker),
                    "the search isn't in a turn");
            return true;
        });

        checks.then("held locate: look for a lodestone", () -> {
            this.enter(LODESTONE, this.stoneSource());
            check(this.requests.size() == 2 && this.replies.take().isEmpty(), "the second search is not under way");
        });
        checks.await("held locate: the lodestone is found meanwhile", LIMIT, () -> this.requests.size() == 1);
        checks.then("held locate: it is the one that vanilla finds", () -> {
            List<String> said = this.replies.take();
            List<String> byVanilla = this.vanilla(LODESTONE, this.stoneSource());
            check(said.equals(byVanilla), () -> "said " + said + " instead of " + byVanilla);
            check(said.getFirst().startsWith("commands.locate.poi.success["), () -> "no lodestone: " + said);
        });

        // On a small machine the held search has the only worker for such turns.
        checks.then("held locate: look for another biome", () -> {
            if (vanadium().turns().backgroundWorkerCount() > 1) {
                CommandSourceStack source = this.source(this.replies, this.nether, BIOME_ORIGIN);
                this.enter("locate biome minecraft:crimson_forest", source);
                this.expected = this.vanilla("locate biome minecraft:crimson_forest", source);
            } else {
                this.expected = List.of();
            }
        });
        checks.await("held locate: it is found meanwhile", LIMIT, () -> this.isAnsweredAsExpected(1));

        checks.then("held locate: release it", () -> {
            check(this.server.getTickCount() > this.heldTick, "no tick went by");
            check(this.heldReplies.take().isEmpty(), "the held search has an answer");
            this.hold.released.countDown();
        });
        checks.await("held locate: it ends", LIMIT, () -> this.requests.size() == 0);
        checks.then("held locate: it has looked everywhere", () -> {
            this.requests.setGate(LocateGate.OPEN);
            List<String> said = this.heldReplies.take();
            check(said.equals(List.of("commands.locate.biome.not_found[minecraft:the_end]")), () -> "said " + said);
        });
    }

    /** The search reads the live records, and has no copy from its beginning. */
    private void scheduleRemovedStone(TickedChecks checks) {
        checks.then("removed stone: place one that is nearer", () ->
                this.level.setBlockAndUpdate(this.near, Blocks.LODESTONE.defaultBlockState()));
        checks.await("removed stone: it has a record", LIMIT, () -> this.hasRecord(this.near));
        checks.then("removed stone: break it when the search has begun", () -> {
            this.enter(LODESTONE, this.stoneSource());
            check(this.requests.size() == 1, "the search is not under way");
            this.level.setBlockAndUpdate(this.near, Blocks.AIR.defaultBlockState());
        });
        checks.await("removed stone: the search ends", LIMIT, () -> this.requests.size() == 0);
        checks.then("removed stone: the answer is one that is there", () -> {
            check(!this.hasRecord(this.near), "the record is still there");
            List<String> said = this.replies.take();
            List<String> byVanilla = this.vanilla(LODESTONE, this.stoneSource());
            check(said.equals(byVanilla), () -> "said " + said + " instead of " + byVanilla);
        });
    }

    /** {@code /execute store} and the lines of a function may never see a search that isn't over. */
    private void checkObservedResults() {
        CommandSourceStack source = this.stoneSource();
        this.enter("execute store result storage " + STORAGE + " distance int 1 run " + LODESTONE, source);
        check(this.requests.size() == 0, "a search whose result is stored was put off");
        int stored = this.server.getCommandStorage().get(STORAGE).getIntOr("distance", -1);
        check(stored == STONE_DISTANCE, () -> "the stored distance is " + stored);
        check(this.replies.take().size() == 1, "the stored search has not one answer");

        this.enter("execute run " + LODESTONE, source);
        check(this.requests.size() == 0 && this.replies.take().size() == 1, "a search of /execute was put off");

        CommandFunction<CommandSourceStack> function = CommandFunction.fromLines(STORAGE,
                this.server.getFunctions().getDispatcher(), source, List.of(LODESTONE));
        this.server.getFunctions().execute(function, source);
        check(this.requests.size() == 0, "a search of a function was put off");
        this.replies.take();
    }

    /** A search of points of interest needs many visits, and has one in each tick. So it can't be over by itself. */
    private void scheduleLeaver(TickedChecks checks) {
        checks.then("leaver: connect a player", () ->
                this.client = TestClient.connect(NAME, this.server.getPort(), this.server.registryAccess()));
        checks.await("leaver: the player may act", LIMIT, () ->
                Objects.requireNonNull(this.client).view().status() == ClientView.Status.READY
                        && this.server.getPlayerList().getPlayerByName(NAME) != null);
        checks.then("leaver: search and leave", () -> {
            ServerPlayer player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(NAME), NAME);
            this.server.getPlayerList().op(player.nameAndId());
            player.connection.handleChatCommand(new ServerboundChatCommandPacket(LODESTONE));
            check(this.requests.size() == 1, "the player's search is not under way");
            this.server.getPlayerList().deop(player.nameAndId());
            // Not with a packet, after which the connection would stay open for a while.
            Connection connection = Reflection.get(CONNECTION, player.connection);
            connection.disconnect(Component.literal("The check is over"));
        });
        checks.then("leaver: the search has ended with the first visit after that", () ->
                check(this.requests.size() == 0, "a search goes on for a player who has left"));
        checks.await("leaver: the player is gone", LIMIT, () -> {
            Objects.requireNonNull(this.client).close();
            return this.server.getPlayerList().getPlayerByName(NAME) == null;
        });
    }

    private void end() {
        this.level.setBlockAndUpdate(this.west, Blocks.AIR.defaultBlockState());
        this.level.setBlockAndUpdate(this.east, Blocks.AIR.defaultBlockState());
        this.level.getChunkSource().removeTicketWithRadius(TICKET, CHUNK, 0);
    }

    /** @param others how many searches go on */
    private boolean isAnsweredAsExpected(int others) {
        if (this.requests.size() > others) {
            return false;
        }
        List<String> said = this.replies.take();
        check(said.equals(this.expected), () -> "said " + said + " instead of " + this.expected);
        return true;
    }

    private void checkReply(String expected) {
        List<String> said = this.replies.take();
        check(said.equals(List.of(expected)), () -> "said " + said);
    }

    private boolean hasRecord(BlockPos pos) {
        return this.level.getPoiManager().existsAtPosition(PoiTypes.LODESTONE, pos);
    }

    private static VanadiumServer vanadium() {
        return Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
    }

    private CommandSourceStack stoneSource() {
        return this.source(this.replies, this.level, Vec3.atBottomCenterOf(this.origin));
    }

    private CommandSourceStack source(Replies replies, ServerLevel level, Vec3 position) {
        return new CommandSourceStack(replies, position, Vec2.ZERO, level, LevelBasedPermissionSet.OWNER,
                Component.literal("Locate checks"), this.server);
    }

    /** As if typed into the console. */
    private void enter(String command, CommandSourceStack source) {
        this.server.handleConsoleInput(command, source);
        this.server.handleConsoleInputs();
    }

    /** Past the console, where vanilla searches at once. Returns what it said. */
    private List<String> vanilla(String command, CommandSourceStack source) {
        List<String> before = new ArrayList<>(this.replies.take());
        check(before.isEmpty(), () -> "nobody has looked at " + before);
        int underWay = this.requests.size();
        this.server.getCommands().performPrefixedCommand(source, command);
        check(this.requests.size() == underWay, "a command of somebody else was put off");
        return this.replies.take();
    }
}
