package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.concurrent.EntityOwnershipAccess;
import com.synsenetwork.vanadium.concurrent.OwnerLocks;
import com.synsenetwork.vanadium.config.VanadiumConfig;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.Threads;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.phys.Vec3;

import java.lang.reflect.Field;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static com.synsenetwork.vanadium.live.Checks.check;

/** What several of the live checks need, mostly on the server thread between waves. */
final class Fixtures {
    private static final Field ENTITY_MANAGER = Reflection.field(ServerLevel.class, "entityManager");

    private static final Field SECTION_STORAGE =
            Reflection.field(PersistentEntitySectionManager.class, "sectionStorage");

    private static final long LOADING_SECONDS = 60;

    private Fixtures() {
    }

    /** Runs the action once the chunk at the position ticks entities, and keeps it loaded until then. */
    static void withTickingChunk(ServerLevel level, BlockPos pos, Runnable action) {
        ChunkPos chunk = ChunkPos.containing(pos);
        level.setChunkForced(chunk.x(), chunk.z(), true);
        try {
            awaitChunks(level, () -> level.isPositionEntityTicking(pos), () -> "chunk " + chunk + " did not load");
            action.run();
        } finally {
            level.setChunkForced(chunk.x(), chunk.z(), false);
        }
    }

    /** Runs what the level's chunk system has to do until the condition holds, and fails if that takes a minute. */
    static void awaitChunks(ServerLevel level, BooleanSupplier condition, Supplier<String> failure) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(LOADING_SECONDS);
        level.getChunkSource().mainThreadProcessor.managedBlock(() ->
                System.nanoTime() >= deadline || condition.getAsBoolean());
        check(condition.getAsBoolean(), failure);
    }

    static boolean isLoaded(ServerLevel level, ChunkPos chunk) {
        return level.getChunkSource().getChunkNow(chunk.x(), chunk.z()) != null;
    }

    /** Fills a square, so many blocks around the one in its middle. */
    static void fillFloor(ServerLevel level, BlockPos middle, int radius, Block block) {
        for (BlockPos pos : BlockPos.betweenClosed(middle.offset(-radius, 0, -radius),
                middle.offset(radius, 0, radius))) {
            level.setBlockAndUpdate(pos, block.defaultBlockState());
        }
    }

    /** An entity that is not in the level yet. */
    static <T extends Entity> T create(ServerLevel level, EntityType<T> type) {
        return Objects.requireNonNull(type.create(level, EntitySpawnReason.COMMAND), () -> "no " + type);
    }

    /** An entity in the level that stays where it is, without gravity and AI. */
    static <T extends Entity> T floating(ServerLevel level, EntityType<T> type, Vec3 at) {
        T entity = create(level, type);
        entity.setPos(at);
        entity.setNoGravity(true);
        if (entity instanceof Mob mob) {
            mob.setNoAi(true);
        }
        check(level.addFreshEntity(entity), () -> type + " was not added");
        return entity;
    }

    /** A player without a connection, whom the level does not know. */
    static ServerPlayer player(ServerLevel level, String name) {
        return new ServerPlayer(level.getServer(), level, new GameProfile(UUID.randomUUID(), name),
                ClientInformation.createDefault());
    }

    /** Gives the player a connection that hands on what it is told to send. */
    static void connect(ServerPlayer player, Consumer<Packet<?>> onSend) {
        player.connection = new ServerGamePacketListenerImpl(player.level().getServer(),
                new Connection(PacketFlow.SERVERBOUND), player,
                CommonListenerCookie.createInitial(player.getGameProfile(), false)) {
            @Override
            public void send(Packet<?> packet) {
                onSend.accept(packet);
            }
        };
    }

    static PersistentEntitySectionManager<Entity> entityManager(ServerLevel level) {
        return Reflection.get(ENTITY_MANAGER, level);
    }

    static EntitySectionStorage<Entity> sectionStorage(ServerLevel level) {
        return Reflection.get(SECTION_STORAGE, entityManager(level));
    }

    /** Returns when another thread waits for the entity's tick to end. */
    static void awaitWriter(Entity entity) {
        OwnerLocks.Lock lock = ((EntityOwnershipAccess) entity).vanadium$tickLock();
        Threads.await(lock::hasQueuedThreads, () -> "nobody waited for the tick of " + entity);
    }

    /** What the calls give with {@code fastPaths} off, so vanilla's own methods: the reference for a fast path. */
    static <T> T withVanillaPaths(Supplier<T> calls) {
        VanadiumConfig config = Vanadium.config();
        check(config.fastPaths, "fastPaths is already off");
        config.fastPaths = false;
        try {
            return calls.get();
        } finally {
            config.fastPaths = true;
        }
    }
}
