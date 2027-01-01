package com.synsenetwork.vanadium.gradle;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What a run of the terrain checks with {@code -Pterrain.order} has written down about its chunks. The fixture's
 * {@code GenerationCapture} writes the file: a row per line, with tabs between its columns.
 *
 * @param world    the seed and the versions that the chunks come from
 * @param order    the value of the property
 * @param finished the chunks by the generation step that they were asked for, in the order in which they got there
 * @param kinds    what each block state is, for the report
 * @param rows     in the order of the file, which is the same for both orders of generation
 */
record TerrainOrderCapture(String world, String order, Map<String, List<Chunk>> finished, Map<String, String> kinds,
                           Map<Key, String> rows) {
    static final String FILE = "terrain-order.tsv";

    private static final int ROW_COLUMNS = 6;

    /** In chunks. */
    record Chunk(int x, int z) {
        @Override
        public String toString() {
            return "[" + this.x + ", " + this.z + "]";
        }
    }

    /**
     * @param table what the row is about: {@code blocks}, {@code biomes}, {@code ores}, {@code pieces} or {@code loot}
     * @param step  the generation step that the chunk had finished
     * @param place the height of a layer's lowest block, or what tells the row from others of its table and chunk
     */
    record Key(String table, String step, Chunk chunk, String place) {
    }

    /** @param run the directory of a run that has passed */
    static TerrainOrderCapture read(Path run) throws IOException {
        Path marker = run.resolve("vanadium-live-passed.txt");
        if (!Files.isRegularFile(marker)
                || !Files.readString(marker).strip().equals(LiveFixture.TERRAIN.runName())) {
            throw new IllegalStateException("This is not a passed run of the terrain checks: " + run);
        }
        Path file = run.resolve(FILE);
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("The run had no -Pterrain.order: " + run);
        }
        return parse(Files.readAllLines(file));
    }

    static TerrainOrderCapture parse(List<String> lines) {
        String world = "";
        String order = "";
        Map<String, List<Chunk>> finished = new LinkedHashMap<>();
        Map<String, String> kinds = new LinkedHashMap<>();
        Map<Key, String> rows = new LinkedHashMap<>();

        for (String line : lines) {
            String[] columns = line.split("\t", -1);
            switch (columns[0]) {
                case "world" -> world = columns[1];
                case "order" -> order = columns[1];
                case "kind" -> kinds.put(columns[1], columns[2]);
                case "finished" -> finished.computeIfAbsent(columns[1], _ -> new ArrayList<>())
                        .add(chunk(columns[2], columns[3]));
                default -> {
                    if (columns.length != ROW_COLUMNS) {
                        throw new IllegalArgumentException("Not a row of a terrain capture: " + line);
                    }
                    Key key = new Key(columns[0], columns[1], chunk(columns[2], columns[3]), columns[4]);
                    if (rows.put(key, columns[5]) != null) {
                        throw new IllegalArgumentException("The terrain capture has two rows for " + key);
                    }
                }
            }
        }
        return new TerrainOrderCapture(world, order, finished, kinds, rows);
    }

    private static Chunk chunk(String x, String z) {
        return new Chunk(Integer.parseInt(x), Integer.parseInt(z));
    }
}
