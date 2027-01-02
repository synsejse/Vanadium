package com.synsenetwork.vanadium.live;

import com.synsenetwork.vanadium.live.Observation.ActionsAcknowledged;
import com.synsenetwork.vanadium.live.Observation.BlockChanged;
import com.synsenetwork.vanadium.live.Observation.CursorChanged;
import com.synsenetwork.vanadium.live.Observation.EntityMotion;
import com.synsenetwork.vanadium.live.Observation.EntityMoved;
import com.synsenetwork.vanadium.live.Observation.EntityRemoved;
import com.synsenetwork.vanadium.live.Observation.EntitySpawned;
import com.synsenetwork.vanadium.live.Observation.EntityTeleported;
import com.synsenetwork.vanadium.live.Observation.ItemTaken;
import com.synsenetwork.vanadium.live.Observation.MenuClosed;
import com.synsenetwork.vanadium.live.Observation.MenuContents;
import com.synsenetwork.vanadium.live.Observation.MenuOpened;
import com.synsenetwork.vanadium.live.Observation.MenuSlotChanged;
import com.synsenetwork.vanadium.live.Observation.PlayerPlaced;
import com.synsenetwork.vanadium.live.Observation.UnknownEntity;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundContainerClosePacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetContentPacket;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundLoginPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundOpenScreenPacket;
import net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundSectionBlocksUpdatePacket;
import net.minecraft.network.protocol.game.ClientboundSetCursorItemPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTeleportEntityPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.PositionMoveRotation;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

/**
 * What a {@link TestClient} knows: how its connection is, where its player and the entities in view are, and the last
 * {@value #CAPACITY} {@link Observation}s. The client's event loop writes it. Any thread may read and wait, and a wait
 * fails at once when the connection ends. Only a thread that the server can spare may wait: its tick has to ask
 * again later instead, with {@link #status} and {@link #find}.
 */
public final class ClientView {
    /** How many observations are kept. Who asks for older ones gets an error, never an incomplete answer. */
    public static final int CAPACITY = 1 << 16;

    /** How far a client has come. */
    public enum Status {
        CONNECTING, LOGIN,

        /** Before the game, and again whenever the server takes the client out of it. */
        CONFIGURATION,

        /** In the game, but without a place or chunks, as at first and after each respawn. */
        LOADING,

        /** It may act. */
        READY,

        /** The connection has ended, for the reason in {@link ClientView#failure} unless the test closed it. */
        CLOSED
    }

    /**
     * The open menu as the player sees it: what the server has sent, with the client's own clicks on top. Nobody
     * changes the stacks.
     *
     * @param state the number of the server's last change, which goes along with a click
     * @param slots none until the contents are there
     */
    public record Menu(int id, MenuType<?> type, int state, List<ItemStack> slots, ItemStack cursor) {
        private Menu withSlot(int state, int slot, ItemStack stack) {
            List<ItemStack> changed = new ArrayList<>(this.slots);
            changed.set(slot, stack);
            return new Menu(this.id, this.type, state, List.copyOf(changed), this.cursor);
        }

        private Menu withCursor(ItemStack stack) {
            return new Menu(this.id, this.type, this.state, this.slots, stack);
        }
    }

    /** The network ID in a relative move, which vanilla only gives to who has the level. */
    private static final Field MOVED_ENTITY;

    static {
        try {
            MOVED_ENTITY = ClientboundMoveEntityPacket.class.getDeclaredField("entityId");
            MOVED_ENTITY.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final String name;

    /** The observation with the number n is at n modulo {@link #CAPACITY}. */
    private final @Nullable Observation[] observations = new Observation[CAPACITY];

    /** How many observations there ever were, which is the next one's number. */
    private long recorded;

    /** Those in view, by network ID. */
    private final Int2ObjectOpenHashMap<KnownEntity> entities = new Int2ObjectOpenHashMap<>();

    private Status status = Status.CONNECTING;
    private @Nullable IOException failure;

    /** The own player's network ID, 0 outside the game. */
    private int player;
    private @Nullable ResourceKey<Level> dimension;
    private PositionMoveRotation placement = new PositionMoveRotation(Vec3.ZERO, Vec3.ZERO, 0, 0);

    /** Null if none is open, or the client doesn't {@linkplain TestClient#watchMenus watch} them. */
    private @Nullable Menu menu;

    ClientView(String name) {
        this.name = name;
    }

    public synchronized Status status() {
        return this.status;
    }

    /** Why the connection ended, or null while it lasts and after the test itself closed it. */
    public synchronized @Nullable IOException failure() {
        return this.failure;
    }

    /** Fails once the connection has ended. */
    public synchronized void checkConnected() {
        if (this.status == Status.CLOSED) {
            throw new AssertionError(this.name + " is not connected: "
                    + (this.failure == null ? "the test closed it" : this.failure.getMessage()), this.failure);
        }
    }

    /** The network ID of the client's own player. */
    public synchronized int player() {
        if (this.player == 0) {
            throw new IllegalStateException(this.name + " is not in the game");
        }
        return this.player;
    }

    /** Where the client's own player is: where the server placed it, or where it went from there. */
    public synchronized PositionMoveRotation placement() {
        return this.placement;
    }

    /** The entity with this network ID, or null if it isn't in view. */
    public synchronized @Nullable KnownEntity entity(int id) {
        return this.entities.get(id);
    }

    /** The open menu, or null if there is none or the client doesn't {@linkplain TestClient#watchMenus watch} them. */
    public synchronized @Nullable Menu menu() {
        return this.menu;
    }

    /** The number of the next observation. What is found from here on came after this call. */
    public synchronized long mark() {
        return this.recorded;
    }

    /** All observations of this type from the mark on, in their order. {@code Observation.class} gives every one. */
    public synchronized <T extends Observation> List<T> since(long mark, Class<T> type) {
        this.checkKept(mark);
        List<T> found = new ArrayList<>();
        for (long number = mark; number < this.recorded; number++) {
            Observation observation = this.observations[slot(number)];
            if (type.isInstance(observation)) {
                found.add(type.cast(observation));
            }
        }
        return found;
    }

    /** The first wanted observation from the mark on, or null if there is none yet. */
    public synchronized <T extends Observation> @Nullable T find(long mark, Class<T> type,
                                                                 Predicate<? super T> wanted) {
        this.checkKept(mark);
        for (long number = mark; number < this.recorded; number++) {
            Observation observation = this.observations[slot(number)];
            if (type.isInstance(observation) && wanted.test(type.cast(observation))) {
                return type.cast(observation);
            }
        }
        return null;
    }

    /** Waits for the first wanted observation from the mark on. Fails if the time or the connection ends before. */
    public synchronized <T extends Observation> T await(long mark, Class<T> type, Predicate<? super T> wanted,
                                                        Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        long next = mark;
        while (true) {
            T found = this.find(next, type, wanted);
            if (found != null) {
                return found;
            }

            next = this.recorded;
            this.awaitChange(deadline, "the wanted " + type.getSimpleName());
        }
    }

    /** Waits until the client is in the game and may act. */
    public synchronized void awaitReady(Duration limit) {
        long deadline = System.nanoTime() + limit.toNanos();
        while (this.status != Status.READY) {
            this.awaitChange(deadline, "its player and chunks");
        }
    }

    private void awaitChange(long deadline, String wanted) {
        this.checkConnected();
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new AssertionError(this.name + " did not get " + wanted + " in time, while " + this.status);
        }

        try {
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        } catch (InterruptedException e) {
            throw new AssertionError(this.name + " was interrupted while waiting for " + wanted, e);
        }
    }

    private void checkKept(long mark) {
        if (mark < 0 || mark > this.recorded) {
            throw new IllegalArgumentException("no mark of this client: " + mark);
        }
        if (this.recorded - mark > CAPACITY) {
            throw new IllegalStateException(this.name + " has made " + (this.recorded - mark)
                    + " observations since the mark and keeps only " + CAPACITY);
        }
    }

    private static int slot(long number) {
        return (int) (number % CAPACITY);
    }

    private void record(Observation observation) {
        this.observations[slot(this.recorded)] = observation;
        this.recorded++;
        this.notifyAll();
    }

    /** Nothing leads out of {@link Status#CLOSED}. */
    synchronized void enter(Status status) {
        if (this.status != Status.CLOSED) {
            this.status = status;
            this.notifyAll();
        }
    }

    /** The connection has ended. Only the first reason counts. */
    synchronized void fail(String reason, @Nullable Throwable cause) {
        if (this.status != Status.CLOSED) {
            this.failure = new IOException(reason, cause);
            this.enter(Status.CLOSED);
        }
    }

    /** The own player went here by itself. */
    synchronized void moveOwnPlayer(PositionMoveRotation placement) {
        this.placement = placement;
    }

    /** The own player clicked, and expects this of it. */
    synchronized void expectClick(int id, Int2ObjectMap<ItemStack> slots, ItemStack cursor) {
        if (this.menu == null || this.menu.id() != id) {
            return;
        }
        for (Int2ObjectMap.Entry<ItemStack> slot : slots.int2ObjectEntrySet()) {
            this.menu = this.menu.withSlot(this.menu.state(), slot.getIntKey(), slot.getValue());
        }
        this.menu = this.menu.withCursor(cursor);
    }

    /** The own player closed the menu, or doesn't watch it any more. */
    synchronized void forgetMenu() {
        this.menu = null;
    }

    /** The server takes the client back to the configuration. What was observed before is kept. */
    synchronized void leaveGame() {
        this.player = 0;
        this.dimension = null;
        this.menu = null;
        this.entities.clear();
    }

    /** Takes in a packet about the world, as vanilla's client does. */
    synchronized void observe(Packet<?> packet) {
        switch (packet) {
            case ClientboundLoginPacket login -> {
                this.player = login.playerId();
                this.dimension = login.commonPlayerSpawnInfo().dimension();
            }
            case ClientboundRespawnPacket respawn -> {
                this.menu = null;
                // A new life in the same dimension keeps the entities.
                if (respawn.commonPlayerSpawnInfo().dimension() != this.dimension) {
                    this.dimension = respawn.commonPlayerSpawnInfo().dimension();
                    this.entities.clear();
                }
            }
            case ClientboundPlayerPositionPacket place -> {
                this.placement = PositionMoveRotation.calculateAbsolute(this.placement, place.change(),
                        place.relatives());
                this.record(new PlayerPlaced(place.id(), this.placement));
            }
            case ClientboundAddEntityPacket spawn -> this.spawn(spawn);
            case ClientboundMoveEntityPacket move -> this.move(move);
            case ClientboundEntityPositionSyncPacket sync -> {
                KnownEntity entity = this.known(sync.id(), packet);
                if (entity != null) {
                    Vec3 position = sync.position().endPosition();
                    this.entities.put(sync.id(),
                            entity.movedTo(position, sync.yRot(), sync.xRot(), sync.onGround()));
                    this.record(new EntityMoved(sync.id(), position, sync.onGround(), true));
                }
            }
            case ClientboundTeleportEntityPacket teleport -> {
                KnownEntity entity = this.known(teleport.id(), packet);
                if (entity != null) {
                    PositionMoveRotation placed = PositionMoveRotation.calculateAbsolute(entity.placement(),
                            teleport.change(), teleport.relatives());
                    this.entities.put(teleport.id(), entity.placedAt(placed, teleport.onGround()));
                    this.record(new EntityTeleported(teleport.id(), placed.position(), placed.deltaMovement(),
                            teleport.onGround()));
                }
            }
            case ClientboundSetEntityMotionPacket motion -> this.push(motion);
            case ClientboundRemoveEntitiesPacket removal -> {
                for (int id : removal.entityIds().toIntArray()) {
                    if (this.known(id, packet) != null) {
                        this.entities.remove(id);
                        this.record(new EntityRemoved(id));
                    }
                }
            }
            case ClientboundTakeItemEntityPacket taken ->
                    this.record(new ItemTaken(taken.getItemId(), taken.getPlayerId(), taken.getAmount()));
            case ClientboundBlockUpdatePacket change ->
                    this.record(new BlockChanged(change.getPos().immutable(), change.getBlockState()));
            case ClientboundSectionBlocksUpdatePacket changes ->
                    changes.runUpdates((block, state) -> this.record(new BlockChanged(block.immutable(), state)));
            case ClientboundBlockChangedAckPacket acknowledgement ->
                    this.record(new ActionsAcknowledged(acknowledgement.sequence()));
            // Last, as they only come to who watches menus, and nobody else should pay for the comparisons.
            case ClientboundOpenScreenPacket open -> {
                this.menu = new Menu(open.getContainerId(), open.getType(), 0, List.of(), ItemStack.EMPTY);
                this.record(new MenuOpened(open.getContainerId(), open.getType()));
            }
            case ClientboundContainerSetContentPacket contents -> {
                List<ItemStack> slots = List.copyOf(contents.items());
                if (this.menu != null && this.menu.id() == contents.containerId()) {
                    this.menu = new Menu(this.menu.id(), this.menu.type(), contents.stateId(), slots,
                            contents.carriedItem());
                }
                this.record(new MenuContents(contents.containerId(), contents.stateId(), slots,
                        contents.carriedItem()));
            }
            case ClientboundContainerSetSlotPacket change -> {
                if (this.menu != null && this.menu.id() == change.getContainerId()) {
                    this.menu = this.menu.withSlot(change.getStateId(), change.getSlot(), change.getItem());
                }
                this.record(new MenuSlotChanged(change.getContainerId(), change.getStateId(), change.getSlot(),
                        change.getItem()));
            }
            case ClientboundSetCursorItemPacket cursor -> {
                if (this.menu != null) {
                    this.menu = this.menu.withCursor(cursor.contents());
                }
                this.record(new CursorChanged(cursor.contents()));
            }
            case ClientboundContainerClosePacket close -> {
                // Whichever it is about, as in vanilla's client.
                this.menu = null;
                this.record(new MenuClosed(close.getContainerId()));
            }
            default -> throw new IllegalArgumentException("no packet about the world: " + packet.type());
        }
    }

    private void spawn(ClientboundAddEntityPacket spawn) {
        Vec3 position = new Vec3(spawn.getX(), spawn.getY(), spawn.getZ());
        PositionMoveRotation placed =
                new PositionMoveRotation(position, spawn.getMovement(), spawn.getYRot(), spawn.getXRot());
        this.entities.put(spawn.getId(),
                new KnownEntity(spawn.getId(), spawn.getUUID(), spawn.getType(), placed, position, false));
        this.record(new EntitySpawned(spawn.getId(), spawn.getUUID(), spawn.getType(), position,
                spawn.getMovement()));
    }

    private void move(ClientboundMoveEntityPacket move) {
        KnownEntity entity = this.known(movedEntity(move), move);
        if (entity == null) {
            return;
        }

        PositionMoveRotation before = entity.placement();
        float yaw = move.hasRotation() ? move.getYRot() : before.yRot();
        float pitch = move.hasRotation() ? move.getXRot() : before.xRot();
        if (!move.hasPosition()) {
            this.entities.put(entity.id(), entity.placedAt(before.withRotation(yaw, pitch), move.isOnGround()));
            return;
        }

        VecDeltaCodec codec = new VecDeltaCodec();
        codec.setBase(entity.base());
        Vec3 position = move.getPositionDelta().decode(codec).endPosition();
        this.entities.put(entity.id(), entity.movedTo(position, yaw, pitch, move.isOnGround()));
        this.record(new EntityMoved(entity.id(), position, move.isOnGround(), false));
    }

    private static int movedEntity(ClientboundMoveEntityPacket move) {
        try {
            return MOVED_ENTITY.getInt(move);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private void push(ClientboundSetEntityMotionPacket motion) {
        if (motion.id() != this.player) {
            KnownEntity entity = this.known(motion.id(), motion);
            if (entity == null) {
                return;
            }

            PositionMoveRotation before = entity.placement();
            this.entities.put(motion.id(), entity.placedAt(new PositionMoveRotation(before.position(),
                    motion.movement(), before.yRot(), before.xRot()), entity.onGround()));
        }
        this.record(new EntityMotion(motion.id(), motion.movement()));
    }

    /** The entity that a packet is about, or null, which is an observation of its own. */
    private @Nullable KnownEntity known(int id, Packet<?> packet) {
        KnownEntity entity = this.entities.get(id);
        if (entity == null) {
            this.record(new UnknownEntity(id, packet.type().id().toString()));
        }
        return entity;
    }
}
