package com.synsenetwork.vanadium.integration;

import com.mojang.authlib.GameProfile;
import com.synsenetwork.vanadium.live.LiveServer;
import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.TestPlayer;
import com.synsenetwork.vanadium.tick.SpareTime;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.animal.pig.Pig;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.storage.EntityStorage;
import net.minecraft.world.level.entity.ChunkEntities;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec3;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CompletableFuture;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * An autosave saves nothing in the tick it is due in and everything in the ticks after, unless saving is turned off.
 */
final class AutosaveChecks {
    private static final int EXPERIENCE = 4321;
    private static final Method AUTOSAVE = Reflection.method(MinecraftServer.class, "autoSave");

    private static final Field PERMANENT_STORAGE =
            Reflection.field(PersistentEntitySectionManager.class, "permanentStorage");

    /** Counts how often it is saved. Another thread writes the file, so that does not show when that happened. */
    private static final class Player extends ServerPlayer {
        private int saves;

        Player(MinecraftServer server, ServerLevel level, GameProfile profile, ClientInformation information) {
            super(server, level, profile, information);
        }

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            this.saves++;
            super.addAdditionalSaveData(output);
        }
    }

    private final ServerLevel level;
    private final SpareTime spareTime = LiveServer.vanadium().spareTime();
    private TestPlayer client;
    private Pig pig;

    /** What the disk has of the pig's chunk. */
    private CompletableFuture<ChunkEntities<Entity>> loaded;

    AutosaveChecks(ServerLevel level) {
        this.level = level;
    }

    void schedule(TickedChecks checks) {
        checks.then("autosave: a player and a pig", () -> {
            Vec3 position = Vec3.atBottomCenterOf(this.level.getRespawnData().pos().atY(200));
            this.client = TestPlayer.joinRecording(this.level, "Saved", position, Player::new);
            this.pig = new Pig(EntityTypes.PIG, this.level);
            this.pig.setPersistenceRequired();
            this.pig.setNoAi(true);
            this.pig.setNoGravity(true);
            this.pig.setPos(position);
            check(this.level.addFreshEntity(this.pig), "the pig was not added");
        });

        checks.then("autosave: saving is turned off halfway", () -> {
            this.pig.setCustomName(Component.literal("unsaved"));
            this.autosave();
            this.level.noSave = true;
        });

        this.scheduleRead(checks);

        checks.then("autosave: the rest was not saved", () -> {
            check(!"unsaved".equals(this.savedName()), "the pig was saved in spite of /save-off");
            this.level.noSave = false;
        });

        checks.then("autosave: the next one", () -> {
            Player player = (Player) this.client.player();
            player.totalExperience = EXPERIENCE;
            this.pig.setCustomName(Component.literal("saved"));
            int saves = player.saves;
            this.autosave();
            check(player.saves == saves, "the player was saved at once");
        });

        this.scheduleRead(checks);

        checks.then("autosave: all of it was saved", () -> {
            Integer experience = this.savedExperience();
            check(experience != null && experience == EXPERIENCE,
                    "the player was saved with " + experience + " experience");
            String name = this.savedName();
            check("saved".equals(name), "the pig was saved as " + name);
        });

        checks.then("autosave: a changed chunk", () -> {
            LevelChunk chunk = this.level.getChunkAt(this.pig.blockPosition());
            chunk.markUnsaved();
            this.autosave();
            check(chunk.isUnsaved(), "the chunk was saved at once");
            // Here and now: between ticks, changed chunks are saved without an autosave as well.
            while (!this.spareTime.isEmpty()) {
                this.spareTime.use(Long.MAX_VALUE);
            }
            check(!chunk.isUnsaved(), "the autosave left out a changed chunk");
            this.pig.discard();
            this.client.close();
            System.out.println("AUTOSAVE_CHECKS_PASSED");
        });
    }

    private void autosave() {
        Reflection.call(AUTOSAVE, this.level.getServer());
        check(!this.spareTime.isEmpty(), "the autosave left nothing for later");
    }

    private void scheduleRead(TickedChecks checks) {
        checks.awaitAsync("autosave: it ends", 100, this.spareTime::isEmpty);

        checks.then("autosave: the pig's chunk is read", () -> {
            EntityStorage storage = Reflection.get(PERMANENT_STORAGE, Fixtures.entityManager(this.level));
            this.loaded = storage.loadEntities(this.pig.chunkPosition());
        });

        checks.awaitAsync("autosave: the pig's chunk has been read", 100, () -> this.loaded.isDone());
    }

    /** Null if the pig was not saved, or without a name. */
    private @Nullable String savedName() {
        List<Entity> saved = this.loaded.join().getEntities()
                .filter(entity -> entity instanceof Pig && entity.getUUID().equals(this.pig.getUUID())).toList();
        if (saved.size() != 1) {
            return null;
        }

        Component name = saved.getFirst().getCustomName();
        return name == null ? null : name.getString();
    }

    /** Null if the player has no file. */
    private @Nullable Integer savedExperience() {
        Path file = this.level.getServer().getWorldPath(LevelResource.PLAYER_DATA_DIR)
                .resolve(this.client.player().getUUID() + ".dat");
        if (!Files.exists(file)) {
            return null;
        }

        try {
            return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap()).getIntOr("XpTotal", 0);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
