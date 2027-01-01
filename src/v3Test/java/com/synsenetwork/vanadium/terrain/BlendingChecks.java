package com.synsenetwork.vanadium.terrain;

import com.synsenetwork.vanadium.live.TickedChecks;
import net.minecraft.core.Holder;
import net.minecraft.core.QuartPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.TagType;
import net.minecraft.nbt.visitors.SkipAll;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkLevel;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.GenerationChunkHolder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * A new chunk is generated next to one with old terrain, which is in another region file. While that file is busy, the
 * new chunk waits for its biomes, and a chunk far away is generated to the end. Then the new one takes over biomes of
 * the old one, which vanilla's blending alone could have put there.
 */
final class BlendingChecks {
    /** The first chunk of a region, in both directions. Far from the spawn and from what the other checks look at. */
    private static final ChunkPos NEW = new ChunkPos(-60 * ChunkPos.REGION_SIZE, -60 * ChunkPos.REGION_SIZE);

    /** In the region to the west. */
    private static final ChunkPos OLD = new ChunkPos(NEW.x() - 1, NEW.z());

    /** In regions that the two above don't need. */
    private static final ChunkPos MODEL = new ChunkPos(NEW.x() + 10 * ChunkPos.REGION_SIZE, NEW.z());
    private static final ChunkPos FAR = new ChunkPos(NEW.x() + 20 * ChunkPos.REGION_SIZE, NEW.z());

    private static final TicketType TICKET = new TicketType(TicketType.NO_TIMEOUT, TicketType.FLAG_LOADING);

    /** As vanilla counts it from a full chunk. Negative, because the biomes come before. */
    private static final int BIOMES_RADIUS =
            ChunkLevel.byStatus(FullChunkStatus.FULL) - ChunkLevel.byStatus(ChunkStatus.BIOMES);

    private static final Duration GENERATION_LIMIT = Duration.ofSeconds(120);
    private static final Duration STORAGE_LIMIT = Duration.ofSeconds(60);

    /** Begins to look at a chunk, and then keeps its file until it is released. */
    private static final class HeldScan implements SkipAll {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch released = new CountDownLatch(1);

        @Override
        public ValueResult visitRootEntry(TagType<?> type) {
            this.entered.countDown();
            try {
                // Longer than the step that it is held for.
                check(this.released.await(2 * GENERATION_LIMIT.toSeconds(), TimeUnit.SECONDS),
                        "the held file was not released");
            } catch (InterruptedException e) {
                throw new AssertionError(e);
            }
            return ValueResult.HALT;
        }
    }

    private final ServerLevel level;
    private final ChunkMap chunkMap;
    private final RemoteChunk model;
    private final RemoteChunk far;
    private final RemoteChunk blended;
    private final HeldScan hold = new HeldScan();
    private @Nullable CompletableFuture<Void> written;
    private @Nullable CompletableFuture<Void> held;

    BlendingChecks(ServerLevel level) {
        this.level = level;
        this.chunkMap = level.getChunkSource().chunkMap;
        this.model = new RemoteChunk(level, MODEL);
        this.far = new RemoteChunk(level, FAR);
        this.blended = new RemoteChunk(level, NEW);
    }

    /** Lets go of the chunks and of the held file, also after a failure. */
    void release() {
        this.hold.released.countDown();
        this.level.getChunkSource().removeTicketWithRadius(TICKET, NEW, BIOMES_RADIUS);
        this.model.removeTickets();
        this.far.removeTickets();
        this.blended.removeTickets();
    }

    void schedule(TickedChecks checks) {
        checks.then("blending: ask for a chunk to copy", this.model::askForFull);
        checks.await("blending: the chunk to copy is there", GENERATION_LIMIT, () -> this.model.full() != null);
        checks.then("blending: write it as an old one", () ->
                this.written = this.chunkMap.write(OLD, this.oldCopy()));
        checks.await("blending: the old chunk is written", STORAGE_LIMIT, () -> isDone(this.written));

        // Loads all that the biomes need, or those loads would be what waits for the held file.
        checks.then("blending: ask for the new chunk", () ->
                this.level.getChunkSource().addTicketWithRadius(TICKET, NEW, BIOMES_RADIUS));
        checks.await("blending: the new chunk only needs its biomes", GENERATION_LIMIT, () ->
                this.newChunk(ChunkStatus.STRUCTURE_REFERENCES) != null);
        checks.then("blending: hold the file with the old chunk", () ->
                this.held = this.level.getChunkSource().chunkScanner().scanChunk(OLD, this.hold));
        checks.await("blending: the file is held", STORAGE_LIMIT, () -> this.hold.entered.getCount() == 0);

        checks.then("blending: ask for the biomes", () -> check(this.newChunk(ChunkStatus.BIOMES) == null,
                "the new chunk had biomes before its surroundings were searched"));
        checks.then("blending: ask for a chunk far away", this.far::askForFull);
        checks.await("blending: the chunk far away is there", GENERATION_LIMIT, () -> this.far.full() != null);
        checks.then("blending: the new chunk still waits", () -> {
            check(this.newChunk(ChunkStatus.BIOMES) == null, "the new chunk did not wait for the held file");
            this.hold.released.countDown();
        });
        checks.await("blending: the held file goes on", STORAGE_LIMIT, () -> isDone(this.held));

        checks.await("blending: the new chunk has biomes", GENERATION_LIMIT, () ->
                this.newChunk(ChunkStatus.BIOMES) != null);
        checks.then("blending: finish the new chunk", this.blended::askForFull);
        checks.await("blending: the new chunk is there", GENERATION_LIMIT, () -> this.blended.full() != null);
        checks.then("blending: it continues the old one", this::checkBlended);
        checks.then("blending: remove the tickets", this::release);
    }

    private static boolean isDone(@Nullable CompletableFuture<Void> running) {
        CompletableFuture<Void> current = Objects.requireNonNull(running, "nothing was started");
        if (!current.isDone()) {
            return false;
        }
        current.join();
        return true;
    }

    /** Null as long as the new chunk hasn't got this far. The first call asks vanilla to generate it. */
    private @Nullable ChunkAccess newChunk(ChunkStatus status) {
        ChunkHolder holder = this.chunkMap.getUpdatingChunkIfPresent(NEW.pack());
        if (holder == null || holder.getTicketLevel() > ChunkLevel.byStatus(status)) {
            return null;
        }
        return holder.scheduleChunkGenerationTask(status, this.chunkMap)
                .getNow(GenerationChunkHolder.UNLOADED_CHUNK).orElse(null);
    }

    /** The generated chunk at the place of the old one, with a biome that the Overworld never has. */
    private CompoundTag oldCopy() {
        CompoundTag copy = SerializableChunkData.copyOf(this.level, this.model.requireFull()).write();
        copy.putInt("xPos", OLD.x());
        copy.putInt("zPos", OLD.z());
        // These name positions in the chunk that it was copied from.
        for (String placed : new String[] {"structures", "block_entities", "block_ticks", "fluid_ticks"}) {
            copy.remove(placed);
        }

        CompoundTag blending = new CompoundTag();
        blending.putInt("min_section", this.level.getMinSectionY());
        blending.putInt("max_section", this.level.getMaxSectionY() + 1);
        copy.put("blending_data", blending);

        ListTag palette = new ListTag();
        palette.add(StringTag.valueOf(Biomes.THE_VOID.identifier().toString()));
        ListTag sections = copy.getListOrEmpty("sections");
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag section = sections.getCompoundOrEmpty(i);
            if (section.contains("biomes")) {
                CompoundTag biomes = new CompoundTag();
                biomes.put("palette", palette.copy());
                section.put("biomes", biomes);
            }
        }
        return copy;
    }

    /** Vanilla blurs the border by up to three chunks, but not as far as to spare the columns right next to it. */
    private void checkBlended() {
        ChunkAccess chunk = this.blended.requireFull();
        check(!chunk.isOldNoiseGeneration(), "the new chunk was not generated");

        int quartY = QuartPos.fromBlock(this.level.getSeaLevel());
        boolean continues = false;
        for (int z = 0; z < QuartPos.fromSection(1); z++) {
            Holder<Biome> biome = chunk.getNoiseBiome(QuartPos.fromSection(NEW.x()), quartY,
                    QuartPos.fromSection(NEW.z()) + z);
            continues |= biome.is(Biomes.THE_VOID);
        }
        check(continues, "the new chunk was generated as if there were no old terrain next to it");
    }
}
