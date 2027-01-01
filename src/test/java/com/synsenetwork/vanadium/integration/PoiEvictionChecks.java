package com.synsenetwork.vanadium.integration;

import com.synsenetwork.vanadium.live.Reflection;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.village.poi.PoiManager;
import net.minecraft.world.entity.ai.village.poi.PoiRecord;
import net.minecraft.world.entity.ai.village.poi.PoiSection;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SectionStorage;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Optional;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * POI column eviction and persistence through C2ME's own unload entry points, called directly (part of
 * {@link PoiChecks#run}): a column holding a village centre stays installed with its tickets; a released column unloads
 * and reloads with its saved free ticket. {@link PoiUnloadChecks} drives the same unloading through C2ME's real
 * downgrade over ticks.
 */
final class PoiEvictionChecks {
    private static final Field STORAGE = Reflection.field(SectionStorage.class, "storage");
    private static final Field LOAD_LOCK = Reflection.field(SectionStorage.class, "loadLock");
    private static final Field LOADED_CHUNKS = Reflection.field(SectionStorage.class, "loadedChunks");
    private static final Field PENDING_LOADS = Reflection.field(SectionStorage.class, "pendingLoads");

    /**
     * C2ME's POI unload entry points, merged into section storage; reflective, since C2ME is not on the compile path.
     */
    static final class C2meUnload {
        private static final String PREREQUISITES = "POI unload checks need the pinned C2ME (c2me_version in "
                + "gradle.properties, installed into the run's mods/ by prepareRuntimeMods) with its default "
                + "chunkSystem.allowPOIUnloading = true";

        private static final String CONFIG = "com.ishland.c2me.rewrites.chunksystem.common.Config";

        private final PoiManager poi;
        private final Method shouldUnloadPoi;
        private final Method unloadPoi;
        private final boolean enabled;

        private C2meUnload(PoiManager poi, Method shouldUnloadPoi, Method unloadPoi, boolean enabled) {
            this.poi = poi;
            this.shouldUnloadPoi = shouldUnloadPoi;
            this.unloadPoi = unloadPoi;
            this.enabled = enabled;
        }

        /**
         * Fails, rather than skipping, when the run lacks what default pinned runs have: C2ME's merged methods, POI
         * unloading on, and Vanadium's veto merged ({@code VanadiumMixinPlugin} fails the transformation when the
         * method exists without a call to it, so present here means bound).
         */
        static C2meUnload require(PoiManager poi) {
            Method shouldUnloadPoi = merged(PoiManager.class, "c2me$shouldUnloadPoi",
                    "PoiManager has no c2me$shouldUnloadPoi (C2ME or its chunk-system rewrite is missing)");
            Method unloadPoi = merged(SectionStorage.class, "c2me$unloadPoi", "SectionStorage has no c2me$unloadPoi");
            check(Arrays.stream(PoiManager.class.getDeclaredMethods())
                            .anyMatch(method -> method.getName().endsWith("keepResident")),
                    "Vanadium's PoiUnloadMixin handler (vanadium$keepResident) is not merged into PoiManager");
            boolean enabled = allowsUnloading();
            check(enabled, PREREQUISITES + ": chunkSystem.allowPOIUnloading is off in this run's config/c2me.toml");
            return new C2meUnload(poi, shouldUnloadPoi, unloadPoi, enabled);
        }

        /**
         * The method that C2ME merges into vanilla's class.
         *
         * @param absence what the run fails with if it isn't there
         */
        private static Method merged(Class<?> owner, String name, String absence) {
            return Arrays.stream(owner.getDeclaredMethods()).filter(method -> method.getName().equals(name))
                    .findFirst().orElseThrow(() -> new AssertionError(PREREQUISITES + ": " + absence));
        }

        /** C2ME's {@code chunkSystem.allowPOIUnloading} in this run. */
        private static boolean allowsUnloading() {
            try {
                Class<?> config = Class.forName(CONFIG, true, PoiManager.class.getClassLoader());
                return Reflection.get(Reflection.field(config, "allowPOIUnloading"), null);
            } catch (ClassNotFoundException e) {
                throw new AssertionError(PREREQUISITES, e);
            }
        }

        boolean enabled() {
            return this.enabled;
        }

        /** The merged answer, C2ME's own check and Vanadium's veto together: true when the column must stay. */
        boolean unloadVetoed(ChunkPos chunk) {
            return !Reflection.<Boolean>call(this.shouldUnloadPoi, this.poi, chunk);
        }

        void unload(ChunkPos chunk) {
            Reflection.call(this.unloadPoi, this.poi, chunk);
        }
    }

    private final ServerLevel level;
    private final PoiManager poi;
    private final C2meUnload c2me;

    PoiEvictionChecks(ServerLevel level, C2meUnload c2me) {
        this.level = level;
        this.poi = level.getPoiManager();
        this.c2me = c2me;
    }

    /**
     * Saving and reloading a column keeps its claimed tickets and its village centre: the column is flushed and its
     * sections dropped as C2ME's unload does (by hand, since that unload keeps occupied columns), then read back.
     */
    void checkReloadKeepsTicketsAndCentre(BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        long sectionPos = SectionPos.asLong(pos);
        PoiRecord record = PoiChecks.addArmorer(this.level, pos);
        try {
            check(this.take(pos).equals(Optional.of(pos)), "free job site not claimed");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0, "claimed job site is not a village centre");
            PoiSection before = PoiChecks.section(this.poi, sectionPos);
            check(this.c2me.unloadVetoed(chunk), "C2ME may unload a column holding a village centre");
            this.c2me.unload(chunk);
            check(PoiChecks.section(this.poi, sectionPos) == before, "C2ME unloaded a column holding a village centre");

            this.evictLikeC2me(chunk);
            check(PoiChecks.stored(this.poi, sectionPos) == null, "evicted column is still loaded");
            check(this.poi.getType(pos).filter(PoiChecks::isArmorer).isPresent(), "reloaded column lost its job site");
            PoiRecord reloaded = PoiChecks.currentRecord(this.poi, pos);
            check(reloaded != null, "reloaded job site has no record");
            check(reloaded != record && PoiChecks.section(this.poi, sectionPos) != before, "column was not read back");
            check(reloaded.pack().freeTickets() == 0, "reloaded job site lost its claimed ticket");
            check(this.take(pos).isEmpty(), "reloaded job site gave out its claimed ticket again");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0,
                    "reloaded occupied job site is not a village centre");
            check(this.poi.release(pos), "reloaded ticket not released");
        } finally {
            if (this.poi.getType(pos).isPresent()) {
                this.poi.remove(pos);
            }
        }
    }

    /** Claims the job site at the position; empty if it has no free ticket. */
    private Optional<BlockPos> take(BlockPos pos) {
        return this.poi.take(PoiChecks::isArmorer, (_, candidate) -> candidate.equals(pos), pos, 1);
    }

    /** Mirrors pinned C2ME's {@code c2me$unloadPoi} past its checks: flush, drop the sections, forget the column. */
    private void evictLikeC2me(ChunkPos chunk) {
        this.poi.flush(chunk);
        Long2ObjectMap<Optional<PoiSection>> storage = Reflection.get(STORAGE, this.poi);
        for (int y = this.level.getMinSectionY(); y <= this.level.getMaxSectionY(); y++) {
            storage.remove(SectionPos.asLong(chunk.x(), y, chunk.z()));
        }

        synchronized (Reflection.<Object>get(LOAD_LOCK, this.poi)) {
            Reflection.<LongSet>get(LOADED_CHUNKS, this.poi).remove(chunk.pack());
            Reflection.<Long2ObjectMap<?>>get(PENDING_LOADS, this.poi).remove(chunk.pack());
        }
    }

    /**
     * C2ME's unload, through its own entry points: refused while the column holds a village centre (through a save),
     * and done once the ticket is released, after which the column reloads with the saved free ticket.
     */
    void checkUnloadKeepsColumnsInUse(BlockPos pos) {
        ChunkPos chunk = ChunkPos.containing(pos);
        long sectionPos = SectionPos.asLong(pos);
        PoiRecord record = PoiChecks.addArmorer(this.level, pos);
        try {
            PoiSection before = PoiChecks.section(this.poi, sectionPos);
            check(!this.c2me.unloadVetoed(chunk), "C2ME would not unload a column with a free job site");
            check(this.take(pos).equals(Optional.of(pos)), "free job site not claimed");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0, "claimed job site is not a village centre");

            check(this.c2me.unloadVetoed(chunk), "C2ME may unload a column holding a village centre");
            this.c2me.unload(chunk);
            this.poi.flush(chunk);
            check(PoiChecks.section(this.poi, sectionPos) == before && record.pack().freeTickets() == 0,
                    "the occupied column was not kept with its ticket");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) == 0, "the kept column lost its village centre");

            check(this.poi.release(pos), "claimed ticket not released");
            check(!this.c2me.unloadVetoed(chunk), "a released column is still kept");
            this.c2me.unload(chunk);
            check(PoiChecks.stored(this.poi, sectionPos) == null, "C2ME did not unload the released column");
            PoiRecord reloaded = PoiChecks.currentRecord(this.poi, pos);
            check(reloaded != null, "unloaded job site did not reload");
            check(reloaded != record && reloaded.pack().freeTickets() == 1,
                    "reloaded job site did not keep its free ticket");
            check(this.poi.sectionsToVillage(SectionPos.of(pos)) >= PoiChecks.NOT_A_VILLAGE,
                    "a released, reloaded job site is a village centre");
        } finally {
            if (this.poi.getType(pos).isPresent()) {
                this.poi.remove(pos);
            }
        }
    }
}
