package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestPlayer;
import net.minecraft.core.Holder;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundAddEntityPacket;
import net.minecraft.network.protocol.game.ClientboundAnimatePacket;
import net.minecraft.network.protocol.game.ClientboundDamageEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityEventPacket;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.network.protocol.game.ClientboundHurtAnimationPacket;
import net.minecraft.network.protocol.game.ClientboundMoveEntityPacket;
import net.minecraft.network.protocol.game.ClientboundRemoveEntitiesPacket;
import net.minecraft.network.protocol.game.ClientboundRotateHeadPacket;
import net.minecraft.network.protocol.game.ClientboundSetCameraPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityLinkPacket;
import net.minecraft.network.protocol.game.ClientboundSetEntityMotionPacket;
import net.minecraft.network.protocol.game.ClientboundSetEquipmentPacket;
import net.minecraft.network.protocol.game.ClientboundSetPassengersPacket;
import net.minecraft.network.protocol.game.ClientboundSoundEntityPacket;
import net.minecraft.network.protocol.game.ClientboundSoundPacket;
import net.minecraft.network.protocol.game.ClientboundTakeItemEntityPacket;
import net.minecraft.network.protocol.game.ClientboundTrackedWaypointPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateAttributesPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateMobEffectPacket;
import net.minecraft.network.protocol.game.VecDeltaCodec;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.waypoints.TrackedWaypoint;
import net.minecraft.world.waypoints.TrackedWaypointManager;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What a client knows about entities, going by the packets it received: which ones it has, where, which way they face,
 * who rides whom, what happened to them, and what its locator bar shows. A client ignores packets about entities it
 * does not have, which hides a server's mistakes; here they fail, except for the few that vanilla sends whether it has
 * them or not.
 */
final class ClientWorld implements TrackedWaypointManager {
    // These packets do not tell whose they are, except by looking the entity up in a level.
    private static final Field MOVED = Reflection.field(ClientboundMoveEntityPacket.class, "entityId");
    private static final Field TURNED = Reflection.field(ClientboundRotateHeadPacket.class, "entityId");
    private static final Field HAPPENED = Reflection.field(ClientboundEntityEventPacket.class, "entityId");
    private static final Field WATCHED = Reflection.field(ClientboundSetCameraPacket.class, "cameraId");

    /** One entity. */
    static final class Seen {
        private final EntityType<?> type;

        /** Its base is where the entity is. */
        private final VecDeltaCodec codec = new VecDeltaCodec();
        private float yRot;
        private float headRot;
        private Vec3 movement;
        private final List<Byte> events = new ArrayList<>();
        private final Set<Holder<MobEffect>> effects = new HashSet<>();

        /** What a mod has told of it ({@link TrackingPayload}). */
        private boolean announced;
        private boolean dismissed;

        /** How often it moved, and how many ticks that took by what the packets say. */
        private int moves;
        private int ticks;

        private Seen(ClientboundAddEntityPacket spawn) {
            this.type = spawn.getType();
            this.codec.setBase(new Vec3(spawn.getX(), spawn.getY(), spawn.getZ()));
            this.yRot = spawn.getYRot();
            this.headRot = spawn.getYHeadRot();
            this.movement = spawn.getMovement();
        }

        EntityType<?> type() {
            return this.type;
        }

        Vec3 position() {
            return this.codec.getBase();
        }

        float yRot() {
            return this.yRot;
        }

        float headRot() {
            return this.headRot;
        }

        Vec3 movement() {
            return this.movement;
        }

        List<Byte> events() {
            return this.events;
        }

        Set<Holder<MobEffect>> effects() {
            return this.effects;
        }

        boolean announced() {
            return this.announced;
        }

        boolean dismissed() {
            return this.dismissed;
        }

        int moves() {
            return this.moves;
        }

        int ticks() {
            return this.ticks;
        }

        private void move(PositionPath path) {
            this.codec.setBase(path.endPosition());
            this.moves++;
            if (path instanceof PositionPath.Stepped stepped) {
                for (PositionStep step : stepped.steps()) {
                    this.ticks += step.tickOffset();
                }
            }
        }
    }

    private final String name;
    private final TestPlayer client;
    private final Map<Integer, Seen> seen = new HashMap<>();

    /** What an entity rides, both by their IDs. */
    private final Map<Integer, Integer> vehicles = new HashMap<>();

    /** The locator bar, by the entity's UUID. */
    private final Map<UUID, TrackedWaypoint> waypoints = new HashMap<>();
    private long updates;
    private int camera;
    private final List<Vec3> sounds = new ArrayList<>();
    private final List<Integer> soundingEntities = new ArrayList<>();

    /** @param name what the failures call it */
    ClientWorld(String name, TestPlayer client) {
        this.name = name;
        this.client = client;
        this.camera = client.player().getId();
    }

    /** Takes in what arrived since the last call. */
    void read() {
        Queue<Packet<?>> packets = this.client.packets();
        for (Packet<?> packet = packets.poll(); packet != null; packet = packets.poll()) {
            this.apply(packet);
        }
    }

    /** Of the entities it has. */
    Set<Integer> ids() {
        return this.seen.keySet();
    }

    /** An entity that it has. */
    Seen get(int id) {
        return Objects.requireNonNull(this.seen.get(id), () -> this.name + " does not have entity " + id);
    }

    /** What the entity rides, or null. */
    @Nullable Integer vehicle(int id) {
        return this.vehicles.get(id);
    }

    /** The locator bar, by the entity's UUID. */
    Map<UUID, TrackedWaypoint> waypoints() {
        return this.waypoints;
    }

    /** Packets about entities so far. */
    long updates() {
        return this.updates;
    }

    /** Whom it looks through the eyes of, by the last packet that named an entity it has. */
    int camera() {
        return this.camera;
    }

    /** Where something sounded, until the caller clears them. */
    List<Vec3> sounds() {
        return this.sounds;
    }

    /** The entities that something sounded from, until the caller clears them. */
    List<Integer> soundingEntities() {
        return this.soundingEntities;
    }

    @Override
    public void trackWaypoint(TrackedWaypoint waypoint) {
        this.updates++;
        this.waypoints.put(waypoint.id().orThrow(), waypoint);
    }

    @Override
    public void updateWaypoint(TrackedWaypoint waypoint) {
        this.updates++;
        TrackedWaypoint known = this.waypoints.get(waypoint.id().orThrow());
        check(known != null, this.name + " got an update for a waypoint it does not have");
        known.update(waypoint);
    }

    @Override
    public void untrackWaypoint(TrackedWaypoint waypoint) {
        this.updates++;
        check(this.waypoints.remove(waypoint.id().orThrow()) != null,
                this.name + " lost a waypoint it does not have");
    }

    private void apply(Packet<?> packet) {
        switch (packet) {
            case ClientboundAddEntityPacket spawn -> {
                int id = spawn.getId();
                check(this.seen.put(id, new Seen(spawn)) == null,
                        () -> this.name + " got entity " + id + " (" + spawn.getType() + ") twice");
            }
            case ClientboundRemoveEntitiesPacket removal -> {
                for (int id : removal.entityIds().toIntArray()) {
                    Seen entity = this.seen.remove(id);
                    check(entity != null, () -> this.name + " lost entity " + id + ", which it does not have");
                    check(entity.announced && entity.dismissed,
                            () -> "no mod heard that " + this.name + " lost entity " + id);
                    this.vehicles.remove(id);
                    this.vehicles.values().removeIf(vehicle -> vehicle == id);
                }
            }
            case ClientboundMoveEntityPacket move -> {
                Seen entity = this.known(Reflection.get(MOVED, move), packet);
                if (entity == null) {
                    return;
                }

                if (move.hasPosition()) {
                    entity.move(move.getPositionDelta().decode(entity.codec));
                }
                if (move.hasRotation()) {
                    entity.yRot = move.getYRot();
                }
            }
            case ClientboundEntityPositionSyncPacket sync -> {
                Seen entity = this.known(sync.id(), packet);
                if (entity == null) {
                    return;
                }

                entity.move(sync.position());
                entity.yRot = sync.yRot();
            }
            case ClientboundRotateHeadPacket turn -> {
                Seen entity = this.known(Reflection.get(TURNED, turn), packet);
                if (entity != null) {
                    entity.headRot = turn.getYHeadRot();
                }
            }
            case ClientboundSetEntityMotionPacket motion -> {
                Seen entity = this.known(motion.id(), packet);
                if (entity != null) {
                    entity.movement = motion.movement();
                }
            }
            case ClientboundSetEntityDataPacket data -> this.known(data.id(), packet);
            case ClientboundEntityEventPacket event -> {
                Seen entity = this.known(Reflection.get(HAPPENED, event), packet);
                if (entity != null) {
                    entity.events.add(event.getEventId());
                }
            }
            case ClientboundSetEquipmentPacket equipment -> this.known(equipment.getEntity(), packet);
            case ClientboundUpdateAttributesPacket attributes -> this.known(attributes.getEntityId(), packet);
            case ClientboundSetEntityLinkPacket link -> this.known(link.getSourceId(), packet);
            case ClientboundTakeItemEntityPacket taken -> this.known(taken.getItemId(), packet);
            case ClientboundAnimatePacket animation -> this.known(animation.getId(), packet);
            case ClientboundHurtAnimationPacket hurt -> this.known(hurt.id(), packet);
            case ClientboundDamageEventPacket damage -> this.known(damage.entityId(), packet);
            case ClientboundUpdateMobEffectPacket effect -> {
                Seen entity = this.seen.get(effect.getEntityId());
                if (entity != null) {
                    entity.effects.add(effect.getEffect());
                }
            }
            case ClientboundSetCameraPacket _ -> {
                int id = Reflection.get(WATCHED, packet);
                if (id == this.client.player().getId() || this.seen.containsKey(id)) {
                    this.camera = id;
                }
            }
            case ClientboundSoundPacket sound -> this.sounds.add(new Vec3(sound.getX(), sound.getY(), sound.getZ()));
            case ClientboundSoundEntityPacket sound -> {
                this.known(sound.getId(), packet);
                this.soundingEntities.add(sound.getId());
            }
            case ClientboundCustomPayloadPacket(TrackingPayload told) -> {
                Seen entity = this.known(told.entity(), packet);
                if (entity == null) {
                    return;
                }

                if (told.starts()) {
                    entity.announced = true;
                } else {
                    entity.dismissed = true;
                }
            }
            case ClientboundSetPassengersPacket mount -> {
                // A passenger's spawn names its vehicle, which may only come after it; its own spawn seats them then.
                int ridden = mount.getVehicle();
                if (!this.seen.containsKey(ridden)) {
                    return;
                }

                this.vehicles.values().removeIf(vehicle -> vehicle == ridden);
                for (int id : mount.getPassengers()) {
                    if (this.seen.containsKey(id)) {
                        this.vehicles.put(id, ridden);
                    }
                }
            }
            case ClientboundTrackedWaypointPacket waypoint -> waypoint.apply(this);
            default -> {
            }
        }
    }

    /** Null for the player's own entity, which the client does not track. */
    private @Nullable Seen known(int id, Packet<?> packet) {
        this.updates++;
        if (id == this.client.player().getId()) {
            return null;
        }

        Seen entity = this.seen.get(id);
        check(entity != null,
                () -> this.name + " got " + packet.type() + " for entity " + id + ", which it does not have");
        return entity;
    }
}
