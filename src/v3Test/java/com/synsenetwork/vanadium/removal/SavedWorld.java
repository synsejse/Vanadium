package com.synsenetwork.vanadium.removal;

import org.jspecify.annotations.Nullable;

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

/**
 * The files of a world that no server has open, read without Minecraft. Vanilla drops much of what it doesn't know
 * without a word, so its log alone doesn't tell whether a mod has left something in them.
 */
public final class SavedWorld {
    private static final int SECTOR_BYTES = 4096;

    /** Of a region, along x and z. */
    private static final int REGION_CHUNKS = 32;

    /** In the byte for the compression: the chunk has a file of its own. */
    private static final int EXTERNAL = 128;
    private static final int GZIP = 1;
    private static final int DEFLATE = 2;
    private static final int UNCOMPRESSED = 3;

    private static final Pattern REGION_FILE = Pattern.compile("r\\.(-?\\d+)\\.(-?\\d+)\\.mca");

    /** An identifier, or a tag's. Text with spaces or capitals is none. */
    private static final Pattern IDENTIFIER = Pattern.compile("#?([a-z0-9_.-]+):[a-z0-9_./-]+");
    private static final Pattern JSON_STRING = Pattern.compile("\"([^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+)\"");

    /** What Minecraft 26.3 writes at the top of a chunk, by the folder that it is in. */
    private static final Map<String, Set<String>> CHUNK_TAGS = Map.of(
            "region", Set.of("DataVersion", "xPos", "yPos", "zPos", "LastUpdate", "InhabitedTime", "Status",
                    "blending_data", "below_zero_retrogen", "UpgradeData", "sections", "isLightOn", "block_entities",
                    "entities", "block_ticks", "fluid_ticks", "PostProcessing", "Heightmaps", "structures"),
            "entities", Set.of("DataVersion", "Entities", "Position"),
            "poi", Set.of("DataVersion", "Sections"));
    private static final Set<String> TICK_TAGS = Set.of("i", "x", "y", "z", "t", "p");

    private final Path folder;

    public SavedWorld(Path folder) {
        this.folder = folder;
    }

    /** @param file relative to the world */
    public Map<String, Object> read(String file) throws IOException {
        return readCompressed(this.folder.resolve(file));
    }

    /**
     * @param dimension the name of its folder
     * @param kind      region, entities or poi
     */
    public Map<String, Object> readChunk(String dimension, String kind, int chunkX, int chunkZ) throws IOException {
        Map<String, Object> chunk = this.findChunk(dimension, kind, chunkX, chunkZ);
        if (chunk == null) {
            throw new IOException("the chunk " + chunkX + ", " + chunkZ + " is not in " + kind + " of " + dimension);
        }
        return chunk;
    }

    /** {@link #readChunk}, or null if the world doesn't have it. A chunk without entities has none of that kind. */
    public @Nullable Map<String, Object> findChunk(String dimension, String kind, int chunkX, int chunkZ)
            throws IOException {
        Path region = this.folder.resolve("dimensions/minecraft").resolve(dimension).resolve(kind).resolve("r."
                + Math.floorDiv(chunkX, REGION_CHUNKS) + "." + Math.floorDiv(chunkZ, REGION_CHUNKS) + ".mca");
        return Files.exists(region) ? readChunk(region, Files.readAllBytes(region), chunkX, chunkZ) : null;
    }

    /** What is in the files that Minecraft would not have written, with its place. Reads the whole world. */
    public List<String> foreignContents() throws IOException {
        List<String> foreign = new ArrayList<>();
        try (Stream<Path> files = Files.walk(this.folder)) {
            for (Path file : files.filter(Files::isRegularFile).sorted().toList()) {
                String place = this.folder.relativize(file).toString();
                if (place.endsWith(".mca")) {
                    collectFromRegion(file, place, foreign);
                } else if (place.endsWith(".dat") || place.endsWith(".dat_old")) {
                    collect(readCompressed(file), place, foreign);
                } else if (place.endsWith(".json")) {
                    Matcher strings = JSON_STRING.matcher(Files.readString(file));
                    while (strings.find()) {
                        collect(strings.group(1), place, foreign);
                    }
                }
            }
        }
        return foreign;
    }

    private static void collectFromRegion(Path file, String place, List<String> foreign) throws IOException {
        Matcher name = REGION_FILE.matcher(file.getFileName().toString());
        if (!name.matches()) {
            throw new IOException("no name of a region: " + file);
        }

        String kind = file.getParent().getFileName().toString();
        int firstX = Integer.parseInt(name.group(1)) * REGION_CHUNKS;
        int firstZ = Integer.parseInt(name.group(2)) * REGION_CHUNKS;
        byte[] region = Files.readAllBytes(file);
        for (int i = 0; i < REGION_CHUNKS * REGION_CHUNKS; i++) {
            int chunkX = firstX + i % REGION_CHUNKS;
            int chunkZ = firstZ + i / REGION_CHUNKS;
            Map<String, Object> chunk = readChunk(file, region, chunkX, chunkZ);
            if (chunk != null) {
                collectFromChunk(chunk, kind, place + " chunk " + chunkX + ", " + chunkZ, foreign);
            }
        }
    }

    private static void collectFromChunk(Map<String, Object> chunk, String kind, String place, List<String> foreign) {
        for (String tag : chunk.keySet()) {
            if (!CHUNK_TAGS.get(kind).contains(tag)) {
                foreign.add(place + "/" + tag);
            }
        }
        for (String list : List.of("block_ticks", "fluid_ticks")) {
            for (Object entry : (List<?>) chunk.getOrDefault(list, List.of())) {
                Map<?, ?> tick = (Map<?, ?>) entry;
                // Vanadium saves dust that waits for its power as a tick. Vanilla never schedules one, and ignores it.
                if (!TICK_TAGS.containsAll(tick.keySet()) || "minecraft:redstone_wire".equals(tick.get("i"))) {
                    foreign.add(place + "/" + list + ": " + tick);
                }
            }
        }
        collect(chunk, place, foreign);
    }

    private static void collect(Object value, String place, List<String> foreign) {
        switch (value) {
            case Map<?, ?> compound -> compound.forEach((name, child) -> {
                if (isForeign((String) name)) {
                    foreign.add(place + "/" + name);
                }
                collect(child, place + "/" + name, foreign);
            });
            case List<?> list -> list.forEach(child -> collect(child, place, foreign));
            case String text when isForeign(text) -> foreign.add(place + ": " + text);
            default -> {
                // Numbers name nothing.
            }
        }
    }

    private static boolean isForeign(String text) {
        Matcher identifier = IDENTIFIER.matcher(text);
        return text.toLowerCase(Locale.ROOT).contains("vanadium")
                || identifier.matches() && !identifier.group(1).equals("minecraft");
    }

    private static Map<String, Object> readCompressed(Path file) throws IOException {
        try (InputStream input = new BufferedInputStream(new GZIPInputStream(Files.newInputStream(file)))) {
            return NbtReader.read(input);
        } catch (IOException e) {
            throw new IOException("can't read " + file, e);
        }
    }

    /**
     * @param file   where the region is from
     * @param region all of that file, which is empty if nothing was ever written to it
     * @return null if the region doesn't have the chunk
     */
    private static @Nullable Map<String, Object> readChunk(Path file, byte[] region, int chunkX, int chunkZ)
            throws IOException {
        if (region.length == 0) {
            return null;
        }

        ByteBuffer buffer = ByteBuffer.wrap(region);
        int index = Math.floorMod(chunkX, REGION_CHUNKS) + Math.floorMod(chunkZ, REGION_CHUNKS) * REGION_CHUNKS;
        // The first sector, and in the lowest byte how many there are.
        int location = buffer.getInt(index * Integer.BYTES);
        if (location == 0) {
            return null;
        }

        int start = (location >>> 8) * SECTOR_BYTES;
        // The length counts the byte for the compression, too.
        int length = buffer.getInt(start) - 1;
        int compression = buffer.get(start + Integer.BYTES) & 0xFF;
        InputStream stored = new ByteArrayInputStream(region, start + Integer.BYTES + 1, length);
        if ((compression & EXTERNAL) != 0) {
            stored = new ByteArrayInputStream(
                    Files.readAllBytes(file.resolveSibling("c." + chunkX + "." + chunkZ + ".mcc")));
        }

        try (InputStream input = new BufferedInputStream(decompress(stored, compression & ~EXTERNAL))) {
            return NbtReader.read(input);
        } catch (IOException e) {
            throw new IOException("can't read the chunk " + chunkX + ", " + chunkZ + " in " + file, e);
        }
    }

    private static InputStream decompress(InputStream stored, int compression) throws IOException {
        return switch (compression) {
            case GZIP -> new GZIPInputStream(stored);
            case DEFLATE -> new InflaterInputStream(stored);
            case UNCOMPRESSED -> stored;
            default -> throw new IOException("the fixture's server doesn't use the compression " + compression);
        };
    }
}
