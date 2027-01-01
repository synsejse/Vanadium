package com.synsenetwork.vanadium.savefailures;

import com.synsenetwork.vanadium.live.Reflection;
import com.synsenetwork.vanadium.live.SaveListener;
import com.synsenetwork.vanadium.live.TickedChecks;
import com.synsenetwork.vanadium.save.EntitySavesAccess;
import com.synsenetwork.vanadium.save.LevelEntitiesAccess;
import com.synsenetwork.vanadium.save.PointSavesAccess;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLevelEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import net.minecraft.world.level.storage.ValueOutput;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Consumer;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Points of interest and entities that throw when they are copied for the disk, and points of interest that can't be
 * encoded. The server goes on ticking, every save reports them until a copy works, and both outlast that their chunk
 * leaves. Until then the file keeps the last complete points of interest. Once they can be copied, they are in the
 * files. A server that stops closes all its levels although neither can be copied.
 */
final class PoiSaveChecks {
    /** How many layers of blocks the fixture's flat world has. */
    private static final int GROUND_LAYERS = 4;

    /** Far from what the other checks build. */
    private static final ChunkPos POINTS = new ChunkPos(-150, 400);
    private static final ChunkPos ENTITIES = new ChunkPos(-150, 430);

    private static final String CHUNKS_PART = "the chunks of minecraft:overworld";
    private static final String ENTITIES_PART = "the entities of minecraft:overworld";
    private static final Duration LIMIT = Duration.ofSeconds(30);

    /** Takes the place of Minecraft's own. Server thread. */
    private static final class UnsavableSection extends PoiSection {
        private final Runnable setDirty;
        private boolean isFailing = true;

        /** Whether a failing copy works and has a point of interest that can't be encoded, instead of throwing. */
        private boolean isUnencodable;

        /** Failed ones. */
        private int attempts;

        private UnsavableSection(Runnable setDirty) {
            super(setDirty);
            this.setDirty = setDirty;
        }

        @Override
        public PoiSection.Packed pack() {
            PoiSection.Packed packed = super.pack();
            if (!this.isFailing) {
                return packed;
            }
            this.attempts++;
            if (!this.isUnencodable) {
                throw new IllegalStateException("the checks fail these points of interest");
            }

            // The others can be encoded, so there is a part of the section that could be written.
            List<PoiRecord.Packed> records = new ArrayList<>(packed.records());
            PoiRecord.Packed first = records.getFirst();
            records.add(new PoiRecord.Packed(first.pos(), Holder.direct(first.poiType().value()),
                    first.freeTickets()));
            return new PoiSection.Packed(packed.isValid(), records);
        }
    }

    /** Its file has an ordinary armor stand. Server thread. */
    private static final class UnsavableStand extends ArmorStand {
        private final MinecraftServer server;
        private boolean isFailing = true;
        private boolean isStopping;

        /** Failed ones. */
        private int attempts;

        private UnsavableStand(ServerLevel level, BlockPos pos) {
            super(EntityTypes.ARMOR_STAND, level);
            this.server = level.getServer();
            this.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
        }

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            // The server takes this for a save of its own only once the last flushed save has ended.
            if (this.isFailing || this.isStopping && this.server.isCurrentlySaving()) {
                this.attempts++;
                throw new IllegalStateException("the checks fail this entity");
            }
            super.addAdditionalSaveData(output);
        }
    }

    private final MinecraftServer server;
    private final ServerLevel level;
    private final PoiManager points;
    private final PointSavesAccess pointSaves;
    private final EntitySavesAccess entitySaves;
    private final BlockPos lectern;

    /** In the same section as the lectern. */
    private final BlockPos barrel;
    private final BlockPos standPos;

    private SaveListener listener = new SaveListener();
    private @Nullable UnsavableSection section;
    private @Nullable UnsavableStand stand;
    private @Nullable CompletableFuture<Optional<CompoundTag>> reading;

    /** What the file had before the copies failed. */
    private @Nullable CompoundTag completePoints;
    private int sectionAttemptsBefore;
    private int standAttemptsBefore;
    private boolean finished;

    PoiSaveChecks(MinecraftServer server) {
        this.server = server;
        this.level = server.overworld();
        this.points = this.level.getPoiManager();
        this.pointSaves = (PointSavesAccess) this.points;
        this.entitySaves = ((LevelEntitiesAccess) this.level).vanadium$entitySaves();
        int groundY = this.level.getMinY() + GROUND_LAYERS;
        this.lectern = POINTS.getBlockAt(4, groundY, 4);
        this.barrel = POINTS.getBlockAt(6, groundY, 4);
        this.standPos = ENTITIES.getBlockAt(8, groundY, 8);

        ServerLifecycleEvents.SERVER_STOPPING.register(_ -> this.beginStop());
        ServerLevelEvents.UNLOAD.register((_, unloaded) -> this.failLastPoints(unloaded));
        ServerLifecycleEvents.SERVER_STOPPED.register(_ -> this.checkStopped());
    }

    void schedule(TickedChecks checks) {
        this.schedulePoints(checks);
        this.scheduleEntities(checks);
        checks.then("unsaved entities: load the chunk for the stop", () -> this.force(ENTITIES, true));
        checks.await("unsaved entities: it ticks for the stop", LIMIT, () -> this.isTicking(ENTITIES));
        checks.then("unsaved entities: prepare one for the stop", () -> {
            this.addStand();
            this.stand().isFailing = false;
            this.finished = true;
        });
    }

    private void schedulePoints(TickedChecks checks) {
        checks.then("unsaved points: load a chunk", () -> this.force(POINTS, true));
        checks.await("unsaved points: it ticks", LIMIT, () -> this.isTicking(POINTS));
        checks.then("unsaved points: place a lectern", () -> check(
                this.level.setBlockAndUpdate(this.lectern, Blocks.LECTERN.defaultBlockState()),
                "the lectern was not placed"));
        checks.await("unsaved points: it is a point of interest", LIMIT,
                () -> this.points.getType(this.lectern).isPresent());
        checks.then("unsaved points: save while they can be copied", this::flush);
        checks.await("unsaved points: the first save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        this.scheduleRead(checks, "unsaved points: the file is complete", this.pointSaves.vanadium$files(), POINTS,
                tag -> {
                    checkContains(tag, "minecraft:librarian");
                    this.completePoints = tag;
                });

        // From here on the level's own tick tries to copy them.
        checks.then("unsaved points: change some that can't be copied", this::replaceSection);
        checks.await("unsaved points: the tick survives the attempt", LIMIT, () -> this.section().attempts > 0
                && this.pointSaves.vanadium$incomplete().contains(POINTS.pack()));
        checks.then("unsaved points: place a barrel", () -> check(
                this.level.setBlockAndUpdate(this.barrel, Blocks.BARREL.defaultBlockState()),
                "the barrel was not placed"));
        checks.await("unsaved points: it is one more point of interest", LIMIT,
                () -> this.points.getType(this.barrel).isPresent());
        checks.then("unsaved points: save", this::flush);
        checks.await("unsaved points: the save fails", LIMIT, () -> this.listener.hasFailed(CHUNKS_PART));
        this.scheduleUnchangedRead(checks, "unsaved points: a failed copy leaves the file as it was");

        checks.then("unsaved points: save some that can't be encoded", () -> {
            this.section().isUnencodable = true;
            this.sectionAttemptsBefore = this.section().attempts;
            this.flush();
        });
        checks.await("unsaved points: that save fails, too", LIMIT, () -> this.listener.hasFailed(CHUNKS_PART));
        checks.then("unsaved points: it has tried to encode them", () ->
                check(this.section().attempts > this.sectionAttemptsBefore, "the save did not try them again"));
        this.scheduleUnchangedRead(checks, "unsaved points: no part of them is in the file");

        checks.then("unsaved points: let the chunk go", () -> this.force(POINTS, false));
        checks.await("unsaved points: the chunk leaves", LIMIT, () -> !this.isLoaded(POINTS));
        // Nothing has changed them since, so they have to be known still.
        checks.then("unsaved points: save without the chunk", () -> {
            this.sectionAttemptsBefore = this.section().attempts;
            this.flush();
        });
        checks.await("unsaved points: the save fails for what has left", LIMIT,
                () -> this.listener.hasFailed(CHUNKS_PART));
        checks.then("unsaved points: that save has tried them", () ->
                check(this.section().attempts > this.sectionAttemptsBefore, "the save did not try them again"));
        checks.then("unsaved points: saves that wait or don't flush fail, too", this::checkOwnSavesFail);
        this.scheduleUnchangedRead(checks, "unsaved points: the file outlasts that the chunk has left");

        checks.then("unsaved points: save when they can be copied again", () -> {
            this.section().isFailing = false;
            this.flush();
        });
        checks.await("unsaved points: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        this.scheduleRead(checks, "unsaved points: they are in the file", this.pointSaves.vanadium$files(), POINTS,
                tag -> {
                    checkContains(tag, "minecraft:librarian");
                    checkContains(tag, "minecraft:fisherman");
                });
    }

    private void scheduleEntities(TickedChecks checks) {
        checks.then("unsaved entities: load a chunk", () -> this.force(ENTITIES, true));
        checks.await("unsaved entities: it ticks", LIMIT, () -> this.isTicking(ENTITIES));
        checks.then("unsaved entities: let it go with one that can't be copied", () -> {
            this.addStand();
            this.force(ENTITIES, false);
        });
        // The first attempt is the level's own, when the chunk has left.
        checks.await("unsaved entities: the tick survives the attempt", LIMIT,
                () -> !this.isLoaded(ENTITIES) && this.stand().attempts > 0);
        checks.then("unsaved entities: it stays in memory", () -> {
            check(!this.stand().isRemoved(), "the armor stand was unloaded without a copy");
            this.checkOwnSavesFail();
        });

        checks.then("unsaved entities: come back", () -> this.force(ENTITIES, true));
        checks.await("unsaved entities: the chunk ticks again", LIMIT, () -> this.isTicking(ENTITIES));
        checks.then("unsaved entities: it is the same one", () -> {
            check(this.level.getEntity(this.stand().getUUID()) == this.stand(), "the armor stand was replaced");
            this.flush();
        });
        checks.await("unsaved entities: the save fails", LIMIT, () -> this.listener.hasFailed(ENTITIES_PART));
        checks.then("unsaved entities: save again", this::flush);
        checks.await("unsaved entities: the next save fails, too", LIMIT,
                () -> this.listener.hasFailed(ENTITIES_PART));

        checks.then("unsaved entities: save when it can be copied", () -> {
            this.stand().isFailing = false;
            this.flush();
        });
        checks.await("unsaved entities: the save succeeds", LIMIT, () -> this.listener.hasSucceeded());
        this.scheduleRead(checks, "unsaved entities: it is in the file", this.entitySaves.vanadium$files(), ENTITIES,
                tag -> checkContains(tag, "minecraft:armor_stand"));
        checks.then("unsaved entities: let it go", () -> this.force(ENTITIES, false));
        checks.await("unsaved entities: it leaves", LIMIT, () -> this.stand().isRemoved());
    }

    /** Reads through the level's storage. After a flushed save nothing waits to be written, so this is the file. */
    private void scheduleRead(TickedChecks checks, String label, SimpleRegionStorage files, ChunkPos pos,
            Consumer<CompoundTag> checkContent) {
        checks.then(label + ": read it", () -> this.reading = files.read(pos));
        checks.await(label, LIMIT, () -> {
            CompletableFuture<Optional<CompoundTag>> read = Objects.requireNonNull(this.reading);
            if (!read.isDone()) {
                return false;
            }
            checkContent.accept(read.join().orElseThrow());
            return true;
        });
    }

    private void scheduleUnchangedRead(TickedChecks checks, String label) {
        this.scheduleRead(checks, label, this.pointSaves.vanadium$files(), POINTS, tag ->
                check(tag.equals(this.completePoints), () -> "the complete points of interest were replaced: " + tag));
    }

    private static void checkContains(CompoundTag tag, String content) {
        check(tag.toString().contains(content), () -> content + " is not in the file");
    }

    /** What an autosave, the management server and mods ask for. */
    private void checkOwnSavesFail() {
        check(!this.server.saveEverything(true, false, true), "a save without a flush has reported success");
        check(!this.server.saveEverything(true, true, true), "a save that waits has reported success");
    }

    private void flush() {
        this.listener = SaveListener.run(this.server, SaveListener.FLUSH);
    }

    private void force(ChunkPos pos, boolean forced) {
        this.level.setChunkForced(pos.x(), pos.z(), forced);
    }

    private boolean isTicking(ChunkPos pos) {
        // A failed copy can leave hidden entities loaded while the blocks already tick again.
        return this.level.areEntitiesActuallyLoadedAndTicking(pos);
    }

    private boolean isLoaded(ChunkPos pos) {
        return this.level.getChunkSource().getChunkNow(pos.x(), pos.z()) != null;
    }

    private UnsavableSection section() {
        return Objects.requireNonNull(this.section);
    }

    private UnsavableStand stand() {
        return Objects.requireNonNull(this.stand);
    }

    /** With the same point of interest as the one that the block has brought along. */
    private void replaceSection() {
        Long2ObjectMap<Optional<PoiSection>> sections = Reflection.get(
                Reflection.field(SectionStorage.class, "storage"), this.points);
        long key = SectionPos.asLong(this.lectern);
        PoiSection replaced = sections.get(key).orElseThrow();

        this.section = new UnsavableSection(Reflection.get(Reflection.field(PoiSection.class, "setDirty"), replaced));
        sections.put(key, Optional.of(this.section));
        check(this.section.add(this.lectern, replaced.getType(this.lectern).orElseThrow()) != null,
                "the lectern is no point of interest");
    }

    private void addStand() {
        this.stand = new UnsavableStand(this.level, this.standPos);
        check(this.level.addFreshEntity(this.stand), "the armor stand was not added");
    }

    /** From here on the flushed saves that are still running can copy everything, and the server's own can't. */
    private void beginStop() {
        if (this.section != null) {
            this.section.isFailing = false;
        }
        if (this.stand != null) {
            this.stand.isFailing = false;
        }
        if (this.finished) {
            this.stand().isStopping = true;
            this.standAttemptsBefore = this.stand().attempts;
        }
        // Also after a failure, so that the world doesn't keep them loaded.
        this.force(POINTS, false);
        this.force(ENTITIES, false);
    }

    /** The server has saved all levels and closes this one next, which saves it again. */
    private void failLastPoints(ServerLevel unloaded) {
        if (unloaded != this.level || !this.finished) {
            return;
        }
        check(this.stand().attempts > this.standAttemptsBefore, "the last save did not try the armor stand");
        this.standAttemptsBefore = this.stand().attempts;
        this.sectionAttemptsBefore = this.section().attempts;
        this.section().isFailing = true;
        this.section().isUnencodable = false;
        this.section().setDirty.run();
    }

    /** The server would not get here if one of them had ended its stop, or kept it waiting. */
    private void checkStopped() {
        if (!this.finished) {
            return;
        }
        check(this.section().attempts > this.sectionAttemptsBefore, "closing the level did not try its points");
        check(this.stand().attempts > this.standAttemptsBefore, "closing the level did not try its entities");
    }
}
