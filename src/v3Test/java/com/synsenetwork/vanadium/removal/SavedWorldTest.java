package com.synsenetwork.vanadium.removal;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionStorageInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Reads what Minecraft's own classes have written. */
final class SavedWorldTest {
    private static final String REGION = "dimensions/minecraft/overworld/region";
    private static final RegionStorageInfo INFO = new RegionStorageInfo("test", Level.OVERWORLD, "chunk");

    /** More than a region's 255 sectors hold, so that the chunk gets a file of its own. */
    private static final int LARGE_BYTES = 2_000_000;

    @TempDir
    private Path folder;
    private SavedWorld world;

    @BeforeEach
    void openWorld() {
        this.world = new SavedWorld(this.folder);
    }

    private void writeChunk(int chunkX, int chunkZ, CompoundTag chunk) throws IOException {
        try (RegionFileStorage storage = new RegionFileStorage(INFO, this.folder.resolve(REGION), false)) {
            storage.write(new ChunkPos(chunkX, chunkZ), chunk);
        }
    }

    private static CompoundTag tick(String type) {
        CompoundTag tick = new CompoundTag();
        tick.putString("i", type);
        tick.putInt("x", 1);
        tick.putInt("t", 20);
        return tick;
    }

    private static CompoundTag chunkWithTick(CompoundTag tick) {
        ListTag ticks = new ListTag();
        ticks.add(tick);
        CompoundTag chunk = new CompoundTag();
        chunk.put("block_ticks", ticks);
        return chunk;
    }

    @Test
    void filesKeepTheirValues() throws IOException {
        CompoundTag inner = new CompoundTag();
        inner.putString("name", "Kept blade");
        inner.putByte("byte", (byte) -1);
        inner.putShort("short", (short) 300);
        inner.putLong("long", Long.MIN_VALUE);
        inner.putFloat("float", 0.5F);
        inner.putDouble("double", -2.25);
        ListTag list = new ListTag();
        list.add(inner);
        CompoundTag data = new CompoundTag();
        data.put("list", list);
        data.putInt("int", 42);
        data.putByteArray("bytes", new byte[] {1, 2});
        data.putIntArray("ints", new int[] {3, 4});
        data.putLongArray("longs", new long[] {5, 6});
        NbtIo.writeCompressed(data, this.folder.resolve("level.dat"));

        Map<String, Object> read = this.world.read("level.dat");
        assertEquals(List.of(Map.of("name", "Kept blade", "byte", (byte) -1, "short", (short) 300, "long",
                Long.MIN_VALUE, "float", 0.5F, "double", -2.25)), read.get("list"));
        assertEquals(42, read.get("int"));
        assertArrayEquals(new byte[] {1, 2}, (byte[]) read.get("bytes"));
        assertArrayEquals(new int[] {3, 4}, (int[]) read.get("ints"));
        assertArrayEquals(new long[] {5, 6}, (long[]) read.get("longs"));
    }

    @Test
    void chunksAreFoundOnBothSidesOfZero() throws IOException {
        for (int chunk : new int[] {-33, -32, -1, 0, 31, 32}) {
            CompoundTag data = new CompoundTag();
            data.putInt("xPos", chunk);
            this.writeChunk(chunk, -chunk, data);
        }
        for (int chunk : new int[] {-33, -32, -1, 0, 31, 32}) {
            assertEquals(chunk, this.world.readChunk("overworld", "region", chunk, -chunk).get("xPos"));
        }
        assertThrows(IOException.class, () -> this.world.readChunk("overworld", "region", 1, 1));
        // Neither in a region that exists nor in one that doesn't.
        assertNull(this.world.findChunk("overworld", "region", 1, 1));
        assertNull(this.world.findChunk("overworld", "entities", 0, 0));
        assertEquals(List.of(), this.world.foreignContents());
    }

    @Test
    void aLargeChunkIsReadFromItsOwnFile() throws IOException {
        // Random, as anything else would become small.
        byte[] large = new byte[LARGE_BYTES];
        new Random(1).nextBytes(large);
        CompoundTag chunk = new CompoundTag();
        chunk.putByteArray("Heightmaps", large);
        this.writeChunk(-1, 2, chunk);

        assertTrue(Files.exists(this.folder.resolve(REGION).resolve("c.-1.2.mcc")));
        assertArrayEquals(large,
                (byte[]) this.world.readChunk("overworld", "region", -1, 2).get("Heightmaps"));
    }

    @Test
    void whatVanillaWritesIsNotForeign() throws IOException {
        this.writeChunk(0, 0, chunkWithTick(tick("minecraft:redstone_lamp")));
        CompoundTag data = new CompoundTag();
        data.putString("id", "minecraft:stone");
        data.putString("tag", "#minecraft:logs");
        data.putString("text", "Note: this is no identifier");
        NbtIo.writeCompressed(data, this.folder.resolve("level.dat"));
        Files.writeString(this.folder.resolve("stats.json"), "{\"minecraft:jump\": 3, \"text\": \"a \\\"b\\\"\"}");

        assertEquals(List.of(), this.world.foreignContents());
    }

    @Test
    void whatAModLeavesIsForeign() throws IOException {
        CompoundTag data = new CompoundTag();
        data.putString("id", "somemod:machine");
        data.putInt("VanadiumTurns", 1);
        NbtIo.writeCompressed(data, this.folder.resolve("level.dat"));
        Files.writeString(this.folder.resolve("stats.json"), "{\"somemod:jump\": 3}");

        List<String> foreign = this.world.foreignContents();
        assertEquals(3, foreign.size(), foreign::toString);
        assertEquals(List.of("level.dat/VanadiumTurns", "level.dat/id: somemod:machine"),
                foreign.subList(0, 2).stream().sorted().toList());
        assertEquals("stats.json: somemod:jump", foreign.get(2));
    }

    @Test
    void whatVanadiumCouldLeaveInAChunkIsForeign() throws IOException {
        CompoundTag marked = tick("minecraft:stone");
        marked.putInt("turn", 1);
        this.writeChunk(0, 0, chunkWithTick(marked));
        // Dust that waits for its power.
        this.writeChunk(1, 0, chunkWithTick(tick("minecraft:redstone_wire")));
        CompoundTag unknown = new CompoundTag();
        unknown.putInt("unfinished", 1);
        this.writeChunk(2, 0, unknown);

        List<String> foreign = this.world.foreignContents();
        assertEquals(3, foreign.size(), foreign::toString);
        String region = REGION + "/r.0.0.mca chunk ";
        assertTrue(foreign.get(0).startsWith(region + "0, 0/block_ticks: "));
        assertTrue(foreign.get(1).startsWith(region + "1, 0/block_ticks: "));
        assertEquals(region + "2, 0/unfinished", foreign.get(2));
    }
}
