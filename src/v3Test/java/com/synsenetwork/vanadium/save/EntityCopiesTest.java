package com.synsenetwork.vanadium.save;

import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.SharedConstants;
import net.minecraft.server.Bootstrap;
import net.minecraft.util.datafix.DataFixTypes;
import net.minecraft.util.datafix.DataFixers;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** How a flush goes through chunks whose saved entities are still being read. */
@Timeout(60)
final class EntityCopiesTest {
    private static final int CHUNKS = 5;

    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    /** {@link #CHUNKS} chunks from 0 on. A test says which of them can be copied. */
    private static final class TestSaves implements EntitySavesAccess {
        private final LongSet ready = new LongOpenHashSet();
        private final LongSet unreadable = new LongOpenHashSet();
        private final LongSet failing = new LongOpenHashSet();

        /** In order, also those that failed. */
        private final LongList tried = new LongArrayList();
        private final SimpleRegionStorage files;

        private TestSaves(SimpleRegionStorage files) {
            this.files = files;
        }

        @Override
        public LongSet vanadium$chunksToSave() {
            LongSet chunks = new LongOpenHashSet();
            for (int chunk = 0; chunk < CHUNKS; chunk++) {
                chunks.add(chunk);
            }
            return chunks;
        }

        @Override
        public void vanadium$admitLoaded(long deadlineNanos) {
        }

        @Override
        public boolean vanadium$save(long chunk) {
            this.tried.add(chunk);
            if (this.failing.contains(chunk)) {
                throw new IllegalStateException("the test fails this copy");
            }
            return this.ready.contains(chunk);
        }

        @Override
        public boolean vanadium$isUnreadable(long chunk) {
            return this.unreadable.contains(chunk);
        }

        @Override
        public SimpleRegionStorage vanadium$files() {
            return this.files;
        }
    }

    @TempDir
    private Path folder;

    private SimpleRegionStorage openFiles() {
        return new SimpleRegionStorage(new RegionStorageInfo("test", Level.OVERWORLD, "entities"), this.folder,
                DataFixers.getDataFixer(), false, DataFixTypes.ENTITY_CHUNK);
    }

    private static long later() {
        return System.nanoTime() + TimeUnit.MINUTES.toNanos(1);
    }

    /** Thousands that all wait must not take a tick, and the first of them must not keep the others from their turn. */
    @Test
    void aCallWithoutTimeTriesOneChunkAndTheNextCallAnotherOne() throws IOException {
        try (SimpleRegionStorage files = this.openFiles()) {
            TestSaves saves = new TestSaves(files);
            EntityCopies copies = new EntityCopies("test", saves);
            copies.begin();
            assertEquals(saves.vanadium$chunksToSave(), new LongOpenHashSet(saves.tried));

            for (int round = 0; round < 3; round++) {
                saves.tried.clear();
                for (int call = 1; call <= CHUNKS; call++) {
                    assertFalse(copies.copyRest(System.nanoTime()));
                    assertEquals(call, saves.tried.size());
                }
                assertEquals(saves.vanadium$chunksToSave(), new LongOpenHashSet(saves.tried));
            }
        }
    }

    @Test
    void aCallWithTimeTriesEachWaitingChunkOnce() throws IOException {
        try (SimpleRegionStorage files = this.openFiles()) {
            TestSaves saves = new TestSaves(files);
            EntityCopies copies = new EntityCopies("test", saves);
            copies.begin();

            saves.tried.clear();
            assertFalse(copies.copyRest(later()));
            assertEquals(CHUNKS, saves.tried.size());
        }
    }

    @Test
    void theLastInTheQueueIsReachedWithoutTime() throws IOException {
        try (SimpleRegionStorage files = this.openFiles()) {
            TestSaves saves = new TestSaves(files);
            EntityCopies copies = new EntityCopies("test", saves);
            copies.begin();
            long last = saves.tried.getLong(CHUNKS - 1);
            saves.ready.add(last);

            for (int call = 0; call < CHUNKS; call++) {
                assertFalse(copies.copyRest(System.nanoTime()));
            }
            saves.tried.clear();
            copies.copyRest(later());
            assertEquals(CHUNKS - 1, saves.tried.size());
            assertFalse(saves.tried.contains(last), "the chunk was copied twice");

            saves.ready.addAll(saves.vanadium$chunksToSave());
            assertTrue(copies.copyRest(later()));
            copies.finishWrites().join();
        }
    }

    @Test
    void chunksThatCannotBeCopiedEndTheWaitAndFailTheFlush() throws IOException {
        try (SimpleRegionStorage files = this.openFiles()) {
            TestSaves saves = new TestSaves(files);
            saves.ready.addAll(LongList.of(0, 1, 2));
            saves.failing.add(3);
            EntityCopies copies = new EntityCopies("test", saves);
            copies.begin();
            assertFalse(copies.copyRest(later()), "the flush gave up a chunk that was still being read");

            // The read fails while the flush waits for it.
            saves.unreadable.add(4);
            assertTrue(copies.copyRest(later()));
            CompletionException failure = assertThrows(CompletionException.class,
                    () -> copies.finishWrites().join());
            assertTrue(failure.getCause().getMessage().contains("The entities of 2 chunks"), failure::toString);
        }
    }
}
