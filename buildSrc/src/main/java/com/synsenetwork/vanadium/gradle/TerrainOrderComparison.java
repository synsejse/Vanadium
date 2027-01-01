package com.synsenetwork.vanadium.gradle;

import com.synsenetwork.vanadium.gradle.TerrainOrderCapture.Chunk;
import com.synsenetwork.vanadium.gradle.TerrainOrderCapture.Key;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Two worlds of one seed whose chunks were generated in opposite orders. Everything before the features, and the
 * biomes after them, has to be the same. Minecraft's features read what neighbours have placed already, so the
 * differences after them are counted by category and don't fail the comparison.
 */
final class TerrainOrderComparison {
    private static final String TERRAIN = "terrain";
    private static final List<String> STEPS = List.of(TERRAIN, "features", "full");

    private static final int CHUNK_BLOCKS = 16;
    private static final int BIOME_BLOCKS = 4;

    /** Where a layer of ores has no change. */
    private static final String NO_ORE = "none";

    /** If one world has a tree where the other has air, the tree is what differs. The first of these counts. */
    private static final List<String> KINDS = List.of("trees", "plants", "fluids", "other blocks", "air");

    /** Of one table after one step, or of one category in it. */
    private static final class Tally {
        private long compared;
        private long different;
        private @Nullable String first;
        private final Map<String, Tally> categories = new TreeMap<>();

        private void note(String difference) {
            this.different++;
            if (this.first == null) {
                this.first = difference;
            }
        }
    }

    private final TerrainOrderCapture forward;
    private final TerrainOrderCapture reversed;

    /** By step and table, in the order of the files. */
    private final Map<String, Tally> tallies = new LinkedHashMap<>();

    /** Of the structures' pieces by the chunk that refers to them. Each has the lowest and the highest block. */
    private final Map<Chunk, List<int[]>> pieceBoxes = new HashMap<>();

    private @Nullable String first;
    private @Nullable String firstForbidden;

    TerrainOrderComparison(TerrainOrderCapture forward, TerrainOrderCapture reversed) {
        this.forward = forward;
        this.reversed = reversed;
        checkOrders(forward, reversed);
        checkComplete(forward, reversed);

        this.collectPieceBoxes(forward);
        this.collectPieceBoxes(reversed);
        Set<Key> keys = new LinkedHashSet<>(forward.rows().keySet());
        keys.addAll(reversed.rows().keySet());
        for (Key key : keys) {
            this.compare(key);
        }
    }

    /** The first difference that the order of generation must not make, or null. */
    @Nullable String firstForbidden() {
        return this.firstForbidden;
    }

    /** The chunks have to come from the same seed and versions, and to be finished in opposite orders. */
    private static void checkOrders(TerrainOrderCapture forward, TerrainOrderCapture reversed) {
        if (!forward.order().equals("forward") || !reversed.order().equals("reversed")) {
            throw new IllegalArgumentException("The runs have the orders '" + forward.order() + "' and '"
                    + reversed.order() + "' instead of 'forward' and 'reversed'");
        }
        if (!forward.world().equals(reversed.world())) {
            throw new IllegalArgumentException("The runs generated different worlds: '" + forward.world() + "' and '"
                    + reversed.world() + "'");
        }

        for (String step : STEPS) {
            List<Chunk> chunks = forward.finished().getOrDefault(step, List.of());
            List<Chunk> others = reversed.finished().getOrDefault(step, List.of());
            if (chunks.size() < 2 || !chunks.reversed().equals(others)) {
                throw new IllegalArgumentException("The chunks were not finished in opposite orders at the step "
                        + step + ": " + chunks + " and " + others);
            }
        }
    }

    /** Each chunk has the same layers in both runs, so that none is left out without a word. */
    private static void checkComplete(TerrainOrderCapture forward, TerrainOrderCapture reversed) {
        Set<Key> layers = layers(forward);
        if (!layers.equals(layers(reversed))) {
            throw new IllegalArgumentException("The runs did not write down the same layers");
        }

        for (String step : STEPS) {
            for (Chunk chunk : forward.finished().get(step)) {
                List<String> tables =
                        step.equals(TERRAIN) ? List.of("blocks", "biomes", "ores") : List.of("blocks", "biomes");
                for (String table : tables) {
                    if (layers.stream().noneMatch(key -> key.table().equals(table) && key.step().equals(step)
                            && key.chunk().equals(chunk))) {
                        throw new IllegalArgumentException(
                                "There are no " + table + " of the chunk " + chunk + " after the step " + step);
                    }
                }
            }
        }
    }

    private static Set<Key> layers(TerrainOrderCapture capture) {
        Set<Key> layers = new LinkedHashSet<>(capture.rows().keySet());
        layers.removeIf(key -> blocksPerCell(key.table()) == 0);
        return layers;
    }

    /** The width of what a layer has one value for, or 0 for a table without layers. */
    private static int blocksPerCell(String table) {
        return switch (table) {
            case "blocks", "ores" -> 1;
            case "biomes" -> BIOME_BLOCKS;
            case "pieces", "loot" -> 0;
            default -> throw new IllegalArgumentException("A terrain capture has no table '" + table + "'");
        };
    }

    /** Placing a piece can move it, so this takes its boxes after every step. */
    private void collectPieceBoxes(TerrainOrderCapture capture) {
        for (Map.Entry<Key, String> row : capture.rows().entrySet()) {
            if (row.getKey().table().equals("pieces")) {
                String[] numbers = row.getValue().split(" ", 7);
                int[] box = Arrays.stream(numbers, 0, 6).mapToInt(Integer::parseInt).toArray();
                this.pieceBoxes.computeIfAbsent(row.getKey().chunk(), _ -> new ArrayList<>()).add(box);
            }
        }
    }

    private void compare(Key key) {
        Tally tally = this.tallies.computeIfAbsent(key.step() + " " + key.table(), _ -> new Tally());
        String one = this.forward.rows().get(key);
        String other = this.reversed.rows().get(key);
        if (blocksPerCell(key.table()) > 0) {
            this.compareLayer(key, tally, cells(one), cells(other));
            return;
        }

        tally.compared++;
        if (one == null || !one.equals(other)) {
            this.note(key, tally, key.place() + " in the chunk " + key.chunk(), one, other);
        }
    }

    private void compareLayer(Key key, Tally tally, String[] ones, String[] others) {
        int size = blocksPerCell(key.table());
        int width = CHUNK_BLOCKS / size;
        if (ones.length != width * width || others.length != ones.length) {
            throw new IllegalArgumentException("The layer " + key + " has " + ones.length + " and " + others.length
                    + " values instead of " + width * width);
        }

        tally.compared += ones.length;
        int y = Integer.parseInt(key.place());
        for (int i = 0; i < ones.length; i++) {
            if (ones[i].equals(others[i])) {
                continue;
            }

            int x = key.chunk().x() * CHUNK_BLOCKS + i % width * size;
            int z = key.chunk().z() * CHUNK_BLOCKS + i / width * size;
            String difference = this.note(key, tally, "[" + x + ", " + y + ", " + z + "]", ones[i], others[i]);
            if (key.table().equals("blocks") && !key.step().equals(TERRAIN)) {
                String category = this.category(key, i, x, y, z, ones[i], others[i]);
                tally.categories.computeIfAbsent(category, _ -> new Tally()).note(difference);
            }
        }
    }

    /** Returns the description of the difference. */
    private String note(Key key, Tally tally, String place, @Nullable String one, @Nullable String other) {
        String difference = place + ": " + (one == null ? "nothing" : one) + " forward, "
                + (other == null ? "nothing" : other) + " reversed";
        tally.note(difference);

        String located = key.table() + " after the step " + key.step() + ", " + difference;
        if (this.first == null) {
            this.first = located;
        }
        if (this.firstForbidden == null && mustMatch(key.step(), key.table())) {
            this.firstForbidden = located;
        }
        return difference;
    }

    private static boolean mustMatch(String step, String table) {
        return step.equals(TERRAIN) || table.equals("biomes");
    }

    /** What a block that depends on the order most likely belongs to. */
    private String category(Key key, int cell, int x, int y, int z, String one, String other) {
        for (int[] box : this.pieceBoxes.getOrDefault(key.chunk(), List.of())) {
            if (x >= box[0] && y >= box[1] && z >= box[2] && x <= box[3] && y <= box[4] && z <= box[5]) {
                return "inside structures";
            }
        }
        String ores = this.forward.rows().get(new Key("ores", TERRAIN, key.chunk(), key.place()));
        if (!cells(ores)[cell].equals(NO_ORE)) {
            return "decided ores";
        }

        String oneKind = kind(this.forward, one);
        String otherKind = kind(this.reversed, other);
        return KINDS.get(Math.min(KINDS.indexOf(oneKind), KINDS.indexOf(otherKind)));
    }

    private static String kind(TerrainOrderCapture capture, String block) {
        String kind = capture.kinds().get(block);
        if (kind == null || !KINDS.contains(kind)) {
            throw new IllegalArgumentException("The terrain capture says that " + block + " is " + kind);
        }
        return kind;
    }

    /** A layer's values by z and then x, from runs such as {@code 12*minecraft:stone}. */
    private static String[] cells(String layer) {
        List<String> cells = new ArrayList<>();
        for (String run : layer.split(" ")) {
            int end = run.indexOf('*');
            int length = Integer.parseInt(run.substring(0, end));
            String value = run.substring(end + 1);
            for (int i = 0; i < length; i++) {
                cells.add(value);
            }
        }
        return cells.toArray(String[]::new);
    }

    /** Every table after every step, also those without a difference. */
    List<String> report() {
        List<String> report = new ArrayList<>();
        report.add("World: " + this.forward.world());
        for (String step : STEPS) {
            report.add("Forward order of the step " + step + ": " + this.forward.finished().get(step));
        }
        report.add("First difference: " + (this.first == null ? "none" : this.first));
        this.tallies.forEach((name, tally) -> {
            String[] stepAndTable = name.split(" ");
            String rule = mustMatch(stepAndTable[0], stepAndTable[1]) ? "must match" : "may depend on the order";
            report.add(name + " (" + rule + "): " + tally.different + " of " + tally.compared + " differ"
                    + (tally.first == null ? "" : ", first " + tally.first));
            tally.categories.forEach((category, part) ->
                    report.add("  " + category + ": " + part.different + ", first " + part.first));
        });
        report.add("Not compared: entities, light, heightmaps, scheduled ticks and block entities "
                + "without a loot table");
        return report;
    }
}
