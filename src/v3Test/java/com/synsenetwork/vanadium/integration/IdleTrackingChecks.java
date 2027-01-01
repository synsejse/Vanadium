package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.ClientView;
import com.synsenetwork.vanadium.live.KnownEntity;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.EntitySpawned;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestClient;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.tracking.RoundAccess;
import com.synsenetwork.vanadium.tracking.RoundProgress;
import com.synsenetwork.vanadium.tracking.TrackingRounds;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import it.unimi.dsi.fastutil.ints.IntOpenHashSet;
import it.unimi.dsi.fastutil.ints.IntSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.SectionPos;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.VarInt;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketType;
import net.minecraft.network.protocol.game.ClientGamePacketListener;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.GamePacketTypes;
import net.minecraft.network.protocol.game.GameProtocols;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.animal.chicken.Chicken;
import net.minecraft.world.entity.animal.cow.Cow;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A cow with turns of its own rests in a pen, and vanilla's tracker leaves it out. Then one thing at a time changes
 * about it. The next tick has to take that up, as vanilla's does, and the client has to hear of it: of metadata, an
 * effect, its velocity, head and attributes, a helmet, pain, a rider, moves to other sections, and of its end.
 * Somebody who comes later gets the cow as it is by then.
 */
final class IdleTrackingChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Away from what the other checks build and from whoever stays with them. */
    private static final ChunkPos HOME = new ChunkPos(-12, -56);

    /** Another section that the client sees. */
    private static final ChunkPos ASIDE = new ChunkPos(HOME.x(), HOME.z() + 1);

    /** Out of the client's sight: the fixture's view distance is 4 chunks. */
    private static final ChunkPos AWAY = new ChunkPos(HOME.x() - 8, HOME.z());
    private static final int MIDDLE = 8;
    private static final int WALL_HEIGHT = 3;

    /** From the cow along x: in sight of it, and beyond vanilla's 32 blocks within which it can't become idle. */
    private static final int WATCH_DISTANCE = 40;

    /** An idle cow begins no stroll of its own. Vanilla's limit. */
    private static final int IDLE_TICKS = 100;
    private static final int EFFECT_TICKS = 1200;

    private static final Vec3 PUSH = new Vec3(0.1, 0, 0);
    private static final float HEAD_TURN = 90.0F;
    private static final double OTHER_SPEED = 0.15;

    /** Of positions in blocks and velocities in blocks per tick, which the packets round. */
    private static final double SAME = 0.01;

    /** Vanilla's {@code Entity.DATA_SHARED_FLAGS_ID} and two of its bits. */
    private static final int SHARED_FLAGS = 0;
    private static final int INVISIBLE = 1 << 5;
    private static final int GLOWING = 1 << 6;

    private static final String WATCHER = "IdleWatcher";
    private static final String JOINER = "IdleJoiner";
    private static final Duration LIMIT = Duration.ofSeconds(60);

    private static final Field TRACKERS = Reflection.field(ChunkMap.class, "entityMap");
    private static final Field LAST_PASSENGERS = Reflection.field(ServerEntity.class, "lastPassengers");

    /** A client with the packets about the cow that {@link ClientView} has no use for. */
    private record Watcher(TestClient client, CowPackets packets) {
        private ClientView view() {
            return this.client.view();
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final BlockPos floor;
    private final Vec3 home;
    private final Vec3 aside;
    private final Vec3 away;
    private final Cow cow;
    private final Chicken chicken;

    /** From the steps that connect them on. */
    private TestClient connecting;
    private Watcher watcher;
    private Watcher joiner;

    /** Of the watcher, from before the change that a step is about. */
    private long mark;

    /** Of the watcher, from before the cow was there. */
    private long firstMark;

    /** From before the change that a step is about, where it is needed. */
    private RoundProgress progress = new RoundProgress(0, 0);
    private Vec3 pushed = Vec3.ZERO;
    private float turnedHead;
    private double usualSpeed;
    private int damages;

    IdleTrackingChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.floor = HOME.getBlockAt(MIDDLE, this.level.getMinY() + GROUND_LAYERS - 1, MIDDLE);
        this.home = Vec3.atBottomCenterOf(this.floor.above());
        this.aside = this.inMiddleOf(ASIDE);
        this.away = this.inMiddleOf(AWAY);
        this.cow = Objects.requireNonNull(EntityTypes.COW.create(this.level, EntitySpawnReason.COMMAND));
        this.cow.snapTo(this.home, 0, 0);
        this.chicken = Objects.requireNonNull(EntityTypes.CHICKEN.create(this.level, EntitySpawnReason.COMMAND));
        this.chicken.snapTo(this.home, 0, 0);
    }

    private Vec3 inMiddleOf(ChunkPos chunk) {
        return Vec3.atBottomCenterOf(chunk.getBlockAt(MIDDLE, this.level.getMinY() + GROUND_LAYERS, MIDDLE));
    }

    /** Has clients of its own and sets no gate. */
    void schedule(TickedChecks checks) {
        checks.then("idle tracking: load the chunks and connect a player", () -> {
            this.forceChunks(true);
            this.connecting = this.connect(WATCHER);
        });
        checks.await("idle tracking: the player is in the game and the chunks tick entities", LIMIT, () ->
                this.isReady(this.connecting) && List.of(this.home, this.aside, this.away).stream()
                        .allMatch(spot -> this.level.isPositionEntityTicking(BlockPos.containing(spot))));
        checks.then("idle tracking: place the player and add a cow in a pen", () -> {
            this.watcher = this.watch(this.connecting, WATCHER);
            this.firstMark = this.watcher.view().mark();
            this.buildPen(Blocks.GLASS);
            check(this.level.addFreshEntity(this.cow), "the cow was not added");
        });

        this.scheduleRest(checks);
        this.scheduleMetadata(checks);
        this.scheduleRequests(checks);
        this.scheduleHeadAndAttributes(checks);
        this.scheduleHandbacks(checks);
        this.scheduleRider(checks);
        this.scheduleSections(checks);
        this.scheduleJoiner(checks);
        this.scheduleRemoval(checks);
    }

    /** Without this, all others would only show what vanilla does. */
    private void scheduleRest(TickedChecks checks) {
        this.awaitRest(checks);
        checks.then("idle tracking: count the visits", () ->
                this.progress = TrackingRounds.of(this.level).progress());
        checks.then("idle tracking: a round has left out somebody", () -> {
            RoundProgress now = TrackingRounds.of(this.level).progress();
            check(now.asked() > this.progress.asked(), "there was no round");
            check(now.passed() > this.progress.passed(), "vanilla has visited every entity");
        });
    }

    private void scheduleMetadata(TickedChecks checks) {
        this.change(checks, "light the cow up", () -> {
            this.cow.setGlowingTag(true);
            check(!this.passes(), "a glowing cow is taken for unchanged");
        }, () -> !this.cow.getEntityData().isDirty());
        checks.await("idle tracking: the client sees it glow", LIMIT, () -> this.watcher.packets().has(GLOWING));

        // An effect only gets into the metadata when the tracker asks for it.
        this.change(checks, "hide the cow", () ->
                this.cow.addEffect(new MobEffectInstance(MobEffects.INVISIBILITY, EFFECT_TICKS)),
                () -> this.cow.isInvisible() && !this.cow.getEntityData().isDirty());
        checks.await("idle tracking: the client has it invisible and glowing", LIMIT, () ->
                this.watcher.packets().has(INVISIBLE) && this.watcher.packets().has(GLOWING));
        checks.then("idle tracking: end the effect", this.cow::removeAllEffects);
        checks.await("idle tracking: the client sees it again", LIMIT, () -> !this.watcher.packets().has(INVISIBLE));
    }

    /** The public fields, which anybody may write without telling. */
    private void scheduleRequests(TickedChecks checks) {
        this.change(checks, "ask for an update", () -> {
            this.cow.needsSync = true;
            check(!this.passes(), "a request for an update is left out");
        }, () -> !this.cow.needsSync);
        this.change(checks, "ask for the position", () -> {
            this.cow.syncPosition = true;
            check(!this.passes(), "a request for the position is left out");
        }, () -> !this.cow.syncPosition);

        this.change(checks, "ask for the velocity", () -> {
            this.cow.syncVelocity = true;
            check(!this.passes(), "a request for the velocity is left out");
        }, () -> !this.cow.syncVelocity);
        this.awaitVelocity(checks, this.cow::getDeltaMovement);

        this.change(checks, "push the cow", () -> {
            this.cow.push(PUSH);
            this.pushed = this.cow.getDeltaMovement();
            check(!this.passes(), "a push is left out");
        }, () -> !this.cow.needsSync);
        this.awaitVelocity(checks, () -> this.pushed);
    }

    /** What vanilla only looks at once per update interval. */
    private void scheduleHeadAndAttributes(TickedChecks checks) {
        this.awaitRest(checks);
        checks.then("idle tracking: choose where the cow looks", () ->
                this.turnedHead = Mth.wrapDegrees(this.cow.getYHeadRot() + HEAD_TURN));
        checks.await("idle tracking: the client sees the cow's head turn", LIMIT, () -> {
            // The turns turn it back in each tick.
            this.cow.setYHeadRot(this.turnedHead);
            return this.watcher.packets().head() == Mth.packDegrees(this.turnedHead);
        });
        checks.await("idle tracking: the client sees it turn back", LIMIT, () ->
                this.watcher.packets().head() != Mth.packDegrees(this.turnedHead)
                        && this.watcher.packets().head() == Mth.packDegrees(this.cow.getYHeadRot()));

        this.awaitRest(checks);
        checks.then("idle tracking: make the cow slower", () -> {
            this.usualSpeed = this.speed().getBaseValue();
            this.speed().setBaseValue(OTHER_SPEED);
        });
        checks.await("idle tracking: the client knows the new speed", LIMIT, () ->
                Math.abs(this.watcher.packets().speed() - OTHER_SPEED) < SAME);
        checks.then("idle tracking: give the cow its speed back", () -> this.speed().setBaseValue(this.usualSpeed));
        checks.await("idle tracking: the client knows the old speed", LIMIT, () ->
                Math.abs(this.watcher.packets().speed() - this.usualSpeed) < SAME);
    }

    private AttributeInstance speed() {
        return Objects.requireNonNull(this.cow.getAttribute(Attributes.MOVEMENT_SPEED), "the cow has no speed");
    }

    /** What gives the cow back to vanilla, in the same tick as the tracker first sees it or right after. */
    private void scheduleHandbacks(TickedChecks checks) {
        this.awaitRest(checks);
        checks.then("idle tracking: give the cow a helmet", () ->
                this.cow.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.IRON_HELMET)));
        checks.await("idle tracking: the client sees the helmet", LIMIT, () -> this.watcher.packets().hasHelmet());
        checks.then("idle tracking: take the helmet", () ->
                this.cow.setItemSlot(EquipmentSlot.HEAD, ItemStack.EMPTY));
        checks.await("idle tracking: the client sees no helmet", LIMIT, () -> !this.watcher.packets().hasHelmet());

        this.change(checks, "hurt the cow", () -> {
            this.damages = this.watcher.packets().damages();
            check(this.cow.hurtServer(this.level, this.level.damageSources().generic(), 1.0F),
                    "the cow was not hurt");
        }, () -> !this.cow.syncVelocity && !this.cow.getEntityData().isDirty());
        checks.await("idle tracking: the client sees the cow's pain", LIMIT, () ->
                this.watcher.packets().damages() == this.damages + 1);
    }

    private void scheduleRider(TickedChecks checks) {
        this.change(checks, "put a chicken on the cow", () -> {
            check(this.level.addFreshEntity(this.chicken), "the chicken was not added");
            check(this.chicken.startRiding(this.cow, true, false), "the chicken does not ride");
            check(!this.passes(), "a rider is left out");
        }, () -> Reflection.<List<Entity>>get(LAST_PASSENGERS, this.trackerOfCow()).contains(this.chicken));
        checks.await("idle tracking: the client sees the rider", LIMIT, () ->
                this.watcher.packets().passengers().equals(List.of(this.chicken.getId()))
                        && this.watcher.view().entity(this.chicken.getId()) != null);

        checks.then("idle tracking: take the chicken away", this.chicken::discard);
        checks.await("idle tracking: the client sees no rider", LIMIT, () ->
                this.watcher.packets().passengers().isEmpty()
                        && this.watcher.view().entity(this.chicken.getId()) == null);
    }

    /** As a command does it, while the cow has turns. Vanilla tests all players for an entity in another section. */
    private void scheduleSections(TickedChecks checks) {
        this.change(checks, "put the cow into another chunk", () -> this.cow.teleportTo(this.aside.x, this.aside.y,
                this.aside.z), this::isSectionKnown);
        checks.await("idle tracking: the client sees it there", LIMIT, () -> this.isSeenAt(this.aside));
        checks.then("idle tracking: it was never gone", () ->
                check(this.watcher.view().find(this.mark, EntityRemoved.class, this::isCow) == null,
                        "the client lost a cow that it still sees"));

        this.change(checks, "put the cow out of sight", () -> this.cow.teleportTo(this.away.x, this.away.y,
                this.away.z), this::isSectionKnown);
        checks.await("idle tracking: the client has removed it", LIMIT, () ->
                this.watcher.view().entity(this.cow.getId()) == null);

        // Nobody is told, but whoever comes to see the cow is told of this.
        checks.await("idle tracking: the cow rests where nobody sees it", LIMIT, this::isAtRest);
        this.changeNow(checks, "put its light out", () -> this.cow.setGlowingTag(false),
                () -> !this.cow.getEntityData().isDirty());
        checks.await("idle tracking: the cow rests without its light", LIMIT, this::isAtRest);
        this.changeNow(checks, "put the cow back", () -> this.cow.teleportTo(this.home.x, this.home.y, this.home.z),
                this::isSectionKnown);
        checks.await("idle tracking: the client sees the cow back, without its light", LIMIT, () ->
                this.watcher.view().find(this.mark, EntitySpawned.class, spawn ->
                        spawn.entity() == this.cow.getId()) != null
                        && this.isSeenAt(this.home) && !this.watcher.packets().has(GLOWING));
    }

    /** A spectator who gets there while there is nothing to send about the cow. */
    private void scheduleJoiner(TickedChecks checks) {
        this.change(checks, "light the cow up again", () -> this.cow.setGlowingTag(true),
                () -> !this.cow.getEntityData().isDirty());
        checks.then("idle tracking: connect another player", () -> this.connecting = this.connect(JOINER));
        checks.await("idle tracking: the other player is in the game", LIMIT, () -> this.isReady(this.connecting));
        this.awaitRest(checks);
        checks.then("idle tracking: bring the other player as a spectator", () -> {
            ServerPlayer player = this.player(JOINER);
            check(player.setGameMode(GameType.SPECTATOR), "the player is a spectator already");
            this.joiner = this.watch(this.connecting, JOINER);
        });
        checks.await("idle tracking: the spectator sees the cow where it is, and its light", LIMIT, () -> {
            this.joiner.view().checkConnected();
            KnownEntity seen = this.joiner.view().entity(this.cow.getId());
            return seen != null && seen.position().distanceTo(this.cow.position()) < SAME
                    && this.joiner.packets().has(GLOWING);
        });

        this.change(checks, "put the light out for both", () -> this.cow.setGlowingTag(false),
                () -> !this.cow.getEntityData().isDirty());
        checks.await("idle tracking: both see that", LIMIT, () ->
                !this.watcher.packets().has(GLOWING) && !this.joiner.packets().has(GLOWING));
    }

    private void scheduleRemoval(TickedChecks checks) {
        this.awaitRest(checks);
        checks.then("idle tracking: remove the cow", this.cow::discard);
        checks.await("idle tracking: both clients have removed it", LIMIT, () ->
                this.watcher.view().entity(this.cow.getId()) == null
                        && this.joiner.view().entity(this.cow.getId()) == null);
        checks.then("idle tracking: nobody heard of a cow that they didn't have", () ->
                check(this.watcher.view().find(this.firstMark, UnknownEntity.class, unknown ->
                        unknown.entity() == this.cow.getId()) == null, "a client heard of the cow while it was gone"));

        checks.then("idle tracking: clear the pen and let the chunks go", () -> {
            this.watcher.client().close();
            this.joiner.client().close();
            this.buildPen(Blocks.AIR);
            this.forceChunks(false);
        });
    }

    /** Changes something about a resting cow, which the next tick has to take up. */
    private void change(TickedChecks checks, String label, Runnable change, BooleanSupplier isTakenUp) {
        this.awaitRest(checks);
        this.changeNow(checks, label, change, isTakenUp);
    }

    /** The tracker's round comes before the cow's own tick, which could give it back to vanilla. */
    private void changeNow(TickedChecks checks, String label, Runnable change, BooleanSupplier isTakenUp) {
        checks.then("idle tracking: " + label, () -> {
            this.mark = this.watcher.view().mark();
            change.run();
        });
        checks.then("idle tracking: the next tick took that up", () ->
                check(isTakenUp.getAsBoolean(), () -> "a tick left out a change: " + label));
    }

    /** The client gets the cow's velocity after the last change. */
    private void awaitVelocity(TickedChecks checks, Supplier<Vec3> expected) {
        checks.await("idle tracking: the client gets the cow's velocity", LIMIT, () ->
                this.watcher.view().find(this.mark, EntityMotion.class, motion -> motion.entity() == this.cow.getId()
                        && motion.movement().distanceTo(expected.get()) < SAME) != null);
    }

    private void awaitRest(TickedChecks checks) {
        checks.await("idle tracking: the cow rests, and the client sees it there", LIMIT, () ->
                this.isAtRest() && this.isSeenAt(this.cow.position()));
    }

    /** Whether the cow has turns of its own, and vanilla would be left out for a whole update interval. */
    private boolean isAtRest() {
        check(this.cow.isAlive(), "the cow is gone");
        // Pain makes it active again, and then it could stroll or look around.
        this.cow.setNoActionTime(IDLE_TICKS);
        for (int i = 0; i < this.cow.getType().updateInterval(); i++) {
            if (!this.passes()) {
                return false;
            }
        }
        return true;
    }

    /**
     * What the tracker's round asks, without the note of another section, which only the round may use up. It counts
     * one more tick of an unchanged cow, which shifts nothing but the update interval.
     */
    private boolean passes() {
        return ((RoundAccess) this.trackerOfCow()).vanadium$passUnchanged();
    }

    private ServerEntity trackerOfCow() {
        Object tracker = this.trackedCow();
        return Reflection.get(Reflection.field(tracker.getClass(), "serverEntity"), tracker);
    }

    /** Vanilla's {@code ChunkMap.TrackedEntity}, whose class is private. */
    private Object trackedCow() {
        Map<Integer, Object> trackers = Reflection.get(TRACKERS, this.level.getChunkSource().chunkMap);
        return Objects.requireNonNull(trackers.get(this.cow.getId()), "the cow is not tracked");
    }

    /** Whether vanilla's tracker has compared the sections since the cow's last move to another one. */
    private boolean isSectionKnown() {
        Object tracker = this.trackedCow();
        return SectionPos.of(this.cow).equals(
                Reflection.get(Reflection.field(tracker.getClass(), "lastSectionPos"), tracker));
    }

    private boolean isSeenAt(Vec3 position) {
        this.watcher.view().checkConnected();
        KnownEntity seen = this.watcher.view().entity(this.cow.getId());
        return seen != null && seen.position().distanceTo(position) < SAME;
    }

    private boolean isCow(EntityRemoved removal) {
        return removal.entity() == this.cow.getId();
    }

    private TestClient connect(String name) {
        return TestClient.connect(name, this.server.getPort(), this.server.registryAccess());
    }

    private boolean isReady(TestClient client) {
        client.view().checkConnected();
        return client.view().status() == ClientView.Status.READY;
    }

    private ServerPlayer player(String name) {
        return Objects.requireNonNull(this.server.getPlayerList().getPlayerByName(name), "no player");
    }

    /** Brings a client that is in the game to where it sees the cow, and listens to what it hears of it first. */
    private Watcher watch(TestClient client, String name) {
        CowPackets packets = CowPackets.listen(client, this.cow.getId(), this.server.registryAccess());
        ServerPlayer player = this.player(name);
        Vec3 spot = this.home.add(WATCH_DISTANCE, 0, 0);
        check(player.teleportTo(this.level, spot.x, spot.y, spot.z, Set.of(), 0, 0, false),
                "the player was not placed");
        return new Watcher(client, packets);
    }

    /** Not setChunkForced, which waits for the chunk. */
    private void forceChunks(boolean forced) {
        for (ChunkPos chunk : List.of(HOME, ASIDE, AWAY)) {
            this.level.getChunkSource().updateChunkForced(chunk, forced);
        }
    }

    /** The walls around one block of the floor. */
    private void buildPen(Block wall) {
        for (BlockPos pos : BlockPos.betweenClosed(this.floor.offset(-1, 1, -1),
                this.floor.offset(1, WALL_HEIGHT, 1))) {
            if (pos.getX() != this.floor.getX() || pos.getZ() != this.floor.getZ()) {
                this.level.setBlockAndUpdate(pos, wall.defaultBlockState());
            }
        }
    }

    /**
     * Listens in front of a client's session to what the server tells it about one entity, and keeps what a client
     * would have of it. The client's event loop writes it, and any thread may ask.
     */
    private static final class CowPackets extends ChannelInboundHandlerAdapter {
        private static final Field CONNECTING = Reflection.field(TestClient.class, "connecting");
        private static final Field SESSION = Reflection.field(TestClient.class, "session");

        /** Vanilla only gives the entity to who has the level. */
        private static final Field TURNED_ENTITY = Reflection.field(ClientboundRotateHeadPacket.class, "entityId");

        private static final Set<PacketType<?>> TYPES = Set.of(GamePacketTypes.CLIENTBOUND_ADD_ENTITY,
                GamePacketTypes.CLIENTBOUND_SET_ENTITY_DATA, GamePacketTypes.CLIENTBOUND_ROTATE_HEAD,
                GamePacketTypes.CLIENTBOUND_SET_PASSENGERS, GamePacketTypes.CLIENTBOUND_SET_EQUIPMENT,
                GamePacketTypes.CLIENTBOUND_DAMAGE_EVENT, GamePacketTypes.CLIENTBOUND_UPDATE_ATTRIBUTES);

        private final int entity;
        private final ProtocolInfo<ClientGamePacketListener> protocol;

        /** Network IDs of the {@link #TYPES}. */
        private final IntSet wanted = new IntOpenHashSet();

        private int flags;
        private byte head;
        private List<Integer> passengers = List.of();
        private boolean hasHelmet;
        private double speed;
        private int damages;

        private CowPackets(int entity, RegistryAccess registries) {
            this.entity = entity;
            this.protocol = GameProtocols.CLIENTBOUND_TEMPLATE.bind(RegistryFriendlyByteBuf.decorator(registries));
            GameProtocols.CLIENTBOUND_TEMPLATE.details().listPackets((type, id) -> {
                if (TYPES.contains(type)) {
                    this.wanted.add(id);
                }
            });
            check(this.wanted.size() == TYPES.size(), "the protocol lacks some packets about entities");
        }

        /** The client must be in the game. */
        static CowPackets listen(TestClient client, int entity, RegistryAccess registries) {
            CowPackets packets = new CowPackets(entity, registries);
            ChannelPipeline pipeline = Reflection.<ChannelFuture>get(CONNECTING, client).channel().pipeline();
            ChannelHandler session = Reflection.get(SESSION, client);
            pipeline.addBefore(pipeline.context(session).name(), "cow_packets", packets);
            return packets;
        }

        /** What this throws ends the client's session, which is the next handler. */
        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            ByteBuf body = ((ByteBuf) message).duplicate();
            if (this.wanted.contains(VarInt.read(body.duplicate()))) {
                this.observe(this.protocol.codec().decode(body));
            }
            context.fireChannelRead(message);
        }

        private synchronized void observe(Packet<?> packet) {
            switch (packet) {
                case ClientboundAddEntityPacket spawn when spawn.getId() == this.entity -> {
                    // A new one on the client. What isn't as usual about it follows.
                    this.flags = 0;
                    this.head = Mth.packDegrees(spawn.getYHeadRot());
                    this.passengers = List.of();
                    this.hasHelmet = false;
                }
                case ClientboundSetEntityDataPacket data when data.id() == this.entity -> {
                    for (SynchedEntityData.DataValue<?> value : data.packedItems()) {
                        if (value.id() == SHARED_FLAGS) {
                            this.flags = (Byte) value.value();
                        }
                    }
                }
                case ClientboundRotateHeadPacket turn
                        when Reflection.<Integer>get(TURNED_ENTITY, turn) == this.entity ->
                        this.head = Mth.packDegrees(turn.getYHeadRot());
                case ClientboundSetPassengersPacket seats when seats.getVehicle() == this.entity ->
                        this.passengers = Arrays.stream(seats.getPassengers()).boxed().toList();
                case ClientboundSetEquipmentPacket equipment when equipment.getEntity() == this.entity ->
                        equipment.getSlots().stream().filter(slot -> slot.getFirst() == EquipmentSlot.HEAD)
                                .forEach(slot -> this.hasHelmet = slot.getSecond().is(Items.IRON_HELMET));
                case ClientboundDamageEventPacket damage when damage.entityId() == this.entity -> this.damages++;
                case ClientboundUpdateAttributesPacket attributes when attributes.getEntityId() == this.entity ->
                        attributes.getValues().stream()
                                .filter(value -> value.attribute().equals(Attributes.MOVEMENT_SPEED))
                                .forEach(value -> this.speed = value.base());
                default -> {
                    // About another entity.
                }
            }
        }

        synchronized boolean has(int flag) {
            return (this.flags & flag) != 0;
        }

        /** In vanilla's 256 steps. */
        synchronized byte head() {
            return this.head;
        }

        synchronized List<Integer> passengers() {
            return this.passengers;
        }

        synchronized boolean hasHelmet() {
            return this.hasHelmet;
        }

        /** Without modifiers, or 0 before the client heard of it. */
        synchronized double speed() {
            return this.speed;
        }

        synchronized int damages() {
            return this.damages;
        }
    }
}
