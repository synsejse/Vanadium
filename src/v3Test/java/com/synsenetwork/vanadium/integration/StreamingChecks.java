package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.VanadiumMod;
import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.mixin.network.ConnectionChannelAccessor;
import com.synsenetwork.vanadium.streaming.StreamingGate;
import com.synsenetwork.vanadium.streaming.StreamingProgress;
import com.synsenetwork.vanadium.streaming.StreamingTurns;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import it.unimi.dsi.fastutil.ints.Int2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.network.Connection;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerCommonPacketListenerImpl;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntityTypes;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Two connected players come to a place where the turn that encodes one chunk is held. They are sent all others
 * meanwhile, and nothing of that one, not even the armor stand in it. The chunk changes before the release, so they get
 * it as it is by then, and the armor stand behind it. Then they leave while another chunk is held, and never get that.
 */
final class StreamingChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    private static final List<String> NAMES = List.of("Streamer", "Follower");

    /** Where the players go, far from everyone else and from each other. At negative coordinates, too. */
    private static final ChunkPos FIRST_PLACE = new ChunkPos(-150, 170);
    private static final ChunkPos SECOND_PLACE = new ChunkPos(-150, 230);

    /** More than the steps take that run meanwhile. After it the turn fails, and with it the server. */
    private static final long MAX_HOLD_SECONDS = 150;

    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final String TAP = "vanadium_streaming_checks";

    /** Before {@link VanadiumMod#STOP_TURNS}, which waits for the held turn. */
    private static final Identifier RELEASE = Identifier.fromNamespaceAndPath("vanadium_streaming_checks", "release");

    /** Holds the first copy of one chunk, and lets all others pass. */
    private static final class HeldChunk implements StreamingGate {
        private final long chunk;
        private final AtomicReference<@Nullable Thread> worker = new AtomicReference<>();
        private final AtomicBoolean isOver = new AtomicBoolean();
        private final CountDownLatch released = new CountDownLatch(1);

        private HeldChunk(ChunkPos chunk) {
            this.chunk = chunk.pack();
        }

        @Override
        public void encoding(long chunk) {
            if (chunk != this.chunk || !this.worker.compareAndSet(null, Thread.currentThread())) {
                return;
            }
            try {
                check(this.released.await(MAX_HOLD_SECONDS, TimeUnit.SECONDS), "the held chunk was not released");
            } catch (InterruptedException e) {
                throw new AssertionError("the held chunk was interrupted", e);
            }
            this.isOver.set(true);
        }
    }

    /**
     * Sees what is written to a player's connection, with the number of its place in that order. The connection's event
     * loop writes it and the server thread reads it.
     */
    private static final class ChunkTap extends ChannelOutboundHandlerAdapter {
        private final Long2ObjectOpenHashMap<ClientboundLevelChunkWithLightPacket> chunks =
                new Long2ObjectOpenHashMap<>();
        private final Long2IntOpenHashMap chunkPlaces = new Long2IntOpenHashMap();
        private final Int2IntOpenHashMap entityPlaces = new Int2IntOpenHashMap();
        private int written;

        private ChunkTap() {
            this.chunkPlaces.defaultReturnValue(-1);
            this.entityPlaces.defaultReturnValue(-1);
        }

        @Override
        public void write(ChannelHandlerContext context, Object message, ChannelPromise promise) throws Exception {
            if (message instanceof Packet<?> packet) {
                this.note(packet);
            }
            super.write(context, message, promise);
        }

        private synchronized void note(Packet<?> packet) {
            switch (packet) {
                // An entity comes in one with its metadata.
                case ClientboundBundlePacket bundle -> bundle.subPackets().forEach(this::note);
                case ClientboundLevelChunkWithLightPacket chunk -> {
                    long position = ChunkPos.pack(chunk.x(), chunk.z());
                    this.chunks.put(position, chunk);
                    this.chunkPlaces.put(position, this.written++);
                }
                case ClientboundAddEntityPacket entity -> this.entityPlaces.put(entity.getId(), this.written++);
                default -> {
                }
            }
        }

        /** The last one that was sent for the position, or null. */
        private synchronized @Nullable ClientboundLevelChunkWithLightPacket chunk(ChunkPos pos) {
            return this.chunks.get(pos.pack());
        }

        /** Negative if it wasn't sent. */
        private synchronized int placeOf(ChunkPos pos) {
            return this.chunkPlaces.get(pos.pack());
        }

        /** Negative if it wasn't sent. */
        private synchronized int placeOf(int entity) {
            return this.entityPlaces.get(entity);
        }
    }

    /** One player, from the connection on. */
    private record Viewer(ServerPlayer player, Channel channel, ChunkTap tap, Vec3 home) {
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final int groundY;

    /** Beside the chunks where the players are, so that others are both nearer and further. */
    private final ChunkPos firstHeld = new ChunkPos(FIRST_PLACE.x() + 1, FIRST_PLACE.z());
    private final ChunkPos secondHeld = new ChunkPos(SECOND_PLACE.x() + 1, SECOND_PLACE.z());

    /** What changes in the first held chunk. */
    private final BlockPos chest;

    private List<TestClient> clients = List.of();
    private List<Viewer> viewers = List.of();
    private HeldChunk hold = new HeldChunk(ChunkPos.ZERO);
    private StreamingProgress before = new StreamingProgress(0, 0, 0, 0);
    private @Nullable ArmorStand stand;

    StreamingChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.groundY = this.level.getMinY() + GROUND_LAYERS;
        this.chest = new BlockPos(this.firstHeld.getMinBlockX() + 3, this.groundY, this.firstHeld.getMinBlockZ() + 5);

        ServerLifecycleEvents.SERVER_STOPPING.addPhaseOrdering(RELEASE, VanadiumMod.STOP_TURNS);
        ServerLifecycleEvents.SERVER_STOPPING.register(RELEASE, _ -> this.hold.released.countDown());
    }

    void schedule(TickedChecks checks) {
        checks.then("streaming: connect two players", () -> this.clients = NAMES.stream().map(name ->
                TestClient.connect(name, this.server.getPort(), this.server.registryAccess())).toList());
        checks.await("streaming: the players may act", LIMIT, () -> this.clients.stream().allMatch(client -> {
            client.view().checkConnected();
            return client.view().status() == ClientView.Status.READY;
        }));
        checks.then("streaming: watch what they are sent", () ->
                this.viewers = NAMES.stream().map(this::watch).toList());

        this.scheduleStaleChunk(checks);
        this.scheduleDeparture(checks);

        checks.then("streaming: disconnect the players", () -> {
            this.streaming().setGate(StreamingGate.OPEN);
            this.viewers.forEach(viewer -> viewer.channel().pipeline().remove(TAP));
            this.clients.forEach(TestClient::close);
        });
        checks.await("streaming: the players are gone", LIMIT, () -> NAMES.stream().allMatch(name ->
                this.server.getPlayerList().getPlayerByName(name) == null));
    }

    /** The copy that the release lets through is older than the chest, so nobody may get it. */
    private void scheduleStaleChunk(TickedChecks checks) {
        checks.then("streaming: send the players to a chunk that is held", () -> {
            this.before = this.streaming().progress();
            this.hold(this.firstHeld);
            this.sendTo(FIRST_PLACE);
        });
        this.awaitHeld(checks, "stale chunk");
        checks.then("streaming: put an armor stand into the held chunk", () -> {
            ArmorStand added =
                    Objects.requireNonNull(EntityTypes.ARMOR_STAND.create(this.level, EntitySpawnReason.COMMAND));
            added.snapTo(this.chest.getX() + 4.5, this.groundY, this.chest.getZ() + 4.5, 0, 0);
            check(this.level.addFreshEntity(added), "the armor stand was not added");
            this.stand = added;
        });
        this.awaitOthers(checks, "stale chunk", this.firstHeld);
        checks.then("streaming: change the held chunk and release it", () -> {
            this.checkUnsent(this.firstHeld);
            check(this.allViewers(viewer -> viewer.tap().placeOf(this.standId()) < 0),
                    "an entity was sent without its chunk");
            check(this.level.setBlockAndUpdate(this.chest, Blocks.CHEST.defaultBlockState()), "no chest was placed");
            this.hold.released.countDown();
        });
        checks.await("streaming: the players get the chunk and then what is in it", LIMIT, () ->
                this.allViewers(viewer -> viewer.tap().placeOf(this.standId()) >= 0));
        checks.then("streaming: it was up to date", () -> {
            this.viewers.forEach(this::checkChanged);
            StreamingProgress now = this.streaming().progress();
            check(now.refused() > this.before.refused(), () -> "the copy without the chest was not refused: " + now);
            check(now.sent() - this.before.sent() > now.begun() - this.before.begun(),
                    () -> "the players did not share what was encoded: " + this.before + ", then " + now);
        });
    }

    /** The players are back before the turn ends, and its chunk is no longer theirs. */
    private void scheduleDeparture(TickedChecks checks) {
        checks.then("streaming: send the players to another chunk that is held", () -> {
            // While their chunk is still loaded.
            Objects.requireNonNull(this.stand).discard();
            this.level.setBlockAndUpdate(this.chest, Blocks.AIR.defaultBlockState());
            this.hold(this.secondHeld);
            this.sendTo(SECOND_PLACE);
        });
        this.awaitHeld(checks, "departure");
        this.awaitOthers(checks, "departure", this.secondHeld);
        checks.then("streaming: bring the players back", () -> this.viewers.forEach(viewer ->
                this.teleport(viewer.player(), viewer.home())));
        checks.await("streaming: they no longer need the held chunk", LIMIT, () -> this.allViewers(viewer ->
                !viewer.player().getChunkTrackingView().contains(this.secondHeld)));
        checks.then("streaming: release the chunk that nobody needs", () -> this.hold.released.countDown());
        checks.await("streaming: its turn is over and the players have all chunks at home", LIMIT, () ->
                this.hold.isOver.get() && this.allViewers(viewer -> this.hasAllBut(viewer, null)));
        checks.then("streaming: nobody got the chunk", () -> this.checkUnsent(this.secondHeld));
    }

    private void awaitHeld(TickedChecks checks, String part) {
        checks.await("streaming, " + part + ": a turn of the chunk is held", LIMIT, () ->
                this.hold.worker.get() != null);
        checks.then("streaming, " + part + ": that is a worker of Vanadium", () -> {
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "Vanadium has no server");
            check(vanadium.turns().runningTurns().stream().anyMatch(turn -> turn.thread() == this.hold.worker.get()),
                    "the chunk wasn't encoded in a turn");
        });
    }

    private void awaitOthers(TickedChecks checks, String part, ChunkPos held) {
        checks.await("streaming, " + part + ": the players get all other chunks meanwhile", LIMIT, () ->
                this.allViewers(viewer -> viewer.player().getChunkTrackingView().contains(held)
                        && this.hasAllBut(viewer, held)));
    }

    /** From now on. */
    private void hold(ChunkPos chunk) {
        this.hold = new HeldChunk(chunk);
        this.streaming().setGate(this.hold);
    }

    private Viewer watch(String name) {
        ServerPlayer player = Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), name);
        Connection connection = Reflection.get(
                Reflection.field(ServerCommonPacketListenerImpl.class, "connection"), player.connection);
        Channel channel = ((ConnectionChannelAccessor) connection).vanadium$channel();
        ChunkTap tap = new ChunkTap();
        channel.pipeline().addLast(TAP, tap);
        return new Viewer(player, channel, tap, player.position());
    }

    private void sendTo(ChunkPos place) {
        Vec3 middle = new Vec3(place.getMinBlockX() + 8.5, this.groundY, place.getMinBlockZ() + 8.5);
        this.viewers.forEach(viewer -> this.teleport(viewer.player(), middle));
    }

    private void teleport(ServerPlayer player, Vec3 to) {
        check(player.teleportTo(this.level, to.x, to.y, to.z, Set.of(), 0, 0, false), "a player was not teleported");
    }

    private boolean allViewers(Predicate<Viewer> condition) {
        this.clients.forEach(client -> client.view().checkConnected());
        return this.viewers.stream().allMatch(condition);
    }

    /**
     * Whether nothing in the player's view waits to be sent any more, apart from one chunk. Those at home were sent
     * before the tap was there, and again after each return.
     */
    private boolean hasAllBut(Viewer viewer, @Nullable ChunkPos missing) {
        AtomicBoolean hasAll = new AtomicBoolean(true);
        viewer.player().getChunkTrackingView().forEach(pos -> {
            if (!pos.equals(missing) && viewer.tap().chunk(pos) == null) {
                hasAll.set(false);
            }
        });
        return hasAll.get();
    }

    private void checkUnsent(ChunkPos held) {
        check(this.allViewers(viewer -> viewer.tap().chunk(held) == null), () -> "chunk " + held + " was sent");
    }

    /** What vanilla's client would make of the packet has the chest, as a block and as a block entity. */
    private void checkChanged(Viewer viewer) {
        ChunkTap tap = viewer.tap();
        check(tap.placeOf(this.firstHeld) >= 0 && tap.placeOf(this.firstHeld) < tap.placeOf(this.standId()),
                "the armor stand was sent before its chunk");

        ClientboundLevelChunkWithLightPacket packet = Objects.requireNonNull(tap.chunk(this.firstHeld));
        FriendlyByteBuf sections = packet.chunkData().getReadBuffer();
        BlockState sent = Blocks.AIR.defaultBlockState();
        for (int i = 0; i < this.level.getSectionsCount(); i++) {
            LevelChunkSection section = new LevelChunkSection(this.level.palettedContainerFactory());
            section.read(sections);
            if (i == this.level.getSectionIndex(this.chest.getY())) {
                sent = section.getBlockState(this.chest.getX() & SectionPos.SECTION_MASK,
                        this.chest.getY() & SectionPos.SECTION_MASK, this.chest.getZ() & SectionPos.SECTION_MASK);
            }
        }
        check(!sections.isReadable(), "the packet has more than the chunk's sections");
        check(sent.is(Blocks.CHEST), "the packet has " + sent + " in place of the chest");

        AtomicBoolean hasBlockEntity = new AtomicBoolean();
        packet.chunkData().forEachBlockEntityTag(packet.x(), packet.z(), (pos, type, _) -> {
            if (pos.equals(this.chest) && type == BlockEntityTypes.CHEST) {
                hasBlockEntity.set(true);
            }
        });
        check(hasBlockEntity.get(), "the packet lacks the chest's block entity");
    }

    private int standId() {
        return Objects.requireNonNull(this.stand, "there is no armor stand").getId();
    }

    private StreamingTurns streaming() {
        return Objects.requireNonNull(StreamingTurns.of(this.level), "no turns encode the level's chunks");
    }
}
