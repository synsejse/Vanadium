package com.synsenetwork.vanadium.gradle;

import org.gradle.api.GradleException;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class TerrainOrderComparisonTest {
    private static final String STONE = "256*minecraft:stone";

    /** In the chunk [-1, 4], which begins at the block [-16, 64]. */
    private static final String FEATURES = "blocks\tfeatures\t-1\t4\t-64\t";

    /** The first two blocks of the layer have been decided to be ores. */
    private static final String ORES = "2*minecraft:iron_ore 254*none";

    @TempDir
    private Path directory;

    /** Two chunks beside x = 0 with one layer of each table after each step. */
    private static List<String> capture(String order) {
        List<String> lines = new ArrayList<>(List.of("world\tseed 1", "order\t" + order,
                "kind\tminecraft:stone\tother blocks", "kind\tminecraft:air\tair", "kind\tminecraft:oak_log\ttrees",
                "kind\tminecraft:iron_ore\tother blocks"));
        for (String step : List.of("terrain", "features", "full")) {
            for (int x : order.equals("forward") ? new int[] {-1, 0} : new int[] {0, -1}) {
                lines.add("finished\t" + step + "\t" + x + "\t4");
            }
            for (int x = -1; x <= 0; x++) {
                String chunk = "\t" + step + "\t" + x + "\t4\t";
                lines.add("blocks" + chunk + "-64\t" + STONE);
                lines.add("biomes" + chunk + "-64\t16*minecraft:plains");
                lines.add("pieces" + chunk + "village, piece 0\t-10 -64 70 -9 -60 71 {id:\"house\"}");
                if (step.equals("terrain")) {
                    lines.add("ores" + chunk + "-64\t" + ORES);
                }
            }
        }
        return lines;
    }

    private static TerrainOrderComparison compare(List<String> forward, List<String> reversed) {
        return new TerrainOrderComparison(TerrainOrderCapture.parse(forward), TerrainOrderCapture.parse(reversed));
    }

    /** Against a reversed world in which one row has another value. */
    private static TerrainOrderComparison compareChanged(String rowStart, String value) {
        List<String> reversed = capture("reversed");
        int row = 0;
        while (!reversed.get(row).startsWith(rowStart)) {
            row++;
        }
        reversed.set(row, rowStart + value);
        return compare(capture("forward"), reversed);
    }

    @Test
    void equalWorldsHaveNoDifference() {
        TerrainOrderComparison comparison = compare(capture("forward"), capture("reversed"));
        assertNull(comparison.firstForbidden());
        List<String> report = comparison.report();
        assertTrue(report.contains("First difference: none"), report::toString);
        assertTrue(report.contains("terrain blocks (must match): 0 of 512 differ"), report::toString);
        assertTrue(report.contains("features blocks (may depend on the order): 0 of 512 differ"), report::toString);
        assertTrue(report.contains("full biomes (must match): 0 of 32 differ"), report::toString);
    }

    @Test
    void theTerrainAndWhatIsDecidedWithItMustMatch() {
        // The 19th block of a layer is the third from the west in the second row.
        assertEquals("blocks after the step terrain, [-14, -64, 65]: minecraft:stone forward, minecraft:air reversed",
                compareChanged("blocks\tterrain\t-1\t4\t-64\t",
                        "18*minecraft:stone 1*minecraft:air 237*minecraft:stone").firstForbidden());
        assertEquals("ores after the step terrain, [1, -64, 64]: minecraft:iron_ore forward, none reversed",
                compareChanged("ores\tterrain\t0\t4\t-64\t", "1*minecraft:iron_ore 255*none").firstForbidden());
        assertEquals("pieces after the step terrain, village, piece 0 in the chunk [0, 4]: "
                        + "-10 -64 70 -9 -60 71 {id:\"house\"} forward, 0 0 0 1 1 1 {} reversed",
                compareChanged("pieces\tterrain\t0\t4\tvillage, piece 0\t", "0 0 0 1 1 1 {}").firstForbidden());

        List<String> reversed = capture("reversed");
        reversed.add("pieces\tterrain\t0\t4\tvillage, piece 1\t0 0 0 1 1 1 {}");
        assertEquals("pieces after the step terrain, village, piece 1 in the chunk [0, 4]: "
                + "nothing forward, 0 0 0 1 1 1 {} reversed", compare(capture("forward"), reversed).firstForbidden());
    }

    @Test
    void biomesMustMatchAfterEveryStep() {
        // The sixth cell is the second from the west in the second row, and each is 4 blocks wide.
        assertEquals("biomes after the step full, [-12, -64, 68]: minecraft:plains forward, minecraft:desert reversed",
                compareChanged("biomes\tfull\t-1\t4\t-64\t",
                        "5*minecraft:plains 1*minecraft:desert 10*minecraft:plains").firstForbidden());
    }

    @Test
    void differencesAfterTheFeaturesAreCountedByCategory() {
        // An ore at [-16, 64], a tree at [-15, 65], and one block that is in a piece of the village, at [-10, 70].
        TerrainOrderComparison comparison = compareChanged(FEATURES, "1*minecraft:air 16*minecraft:stone "
                + "1*minecraft:oak_log 84*minecraft:stone 1*minecraft:air 152*minecraft:stone "
                + "1*minecraft:air");
        assertNull(comparison.firstForbidden());

        List<String> report = comparison.report();
        assertTrue(report.contains("First difference: blocks after the step features, [-16, -64, 64]: "
                + "minecraft:stone forward, minecraft:air reversed"), report::toString);
        assertTrue(report.contains("features blocks (may depend on the order): 4 of 512 differ, first "
                + "[-16, -64, 64]: minecraft:stone forward, minecraft:air reversed"), report::toString);
        assertTrue(report.contains("  decided ores: 1, first [-16, -64, 64]: minecraft:stone forward, "
                + "minecraft:air reversed"), report::toString);
        assertTrue(report.contains("  trees: 1, first [-15, -64, 65]: minecraft:stone forward, "
                + "minecraft:oak_log reversed"), report::toString);
        assertTrue(report.contains("  inside structures: 1, first [-10, -64, 70]: minecraft:stone forward, "
                + "minecraft:air reversed"), report::toString);
        assertTrue(report.contains("  other blocks: 1, first [-1, -64, 79]: minecraft:stone forward, "
                + "minecraft:air reversed"), report::toString);
    }

    @Test
    void runsThatProveNothingAreRefused() {
        List<String> forward = capture("forward");
        assertThrows(IllegalArgumentException.class, () -> compare(forward, forward));

        // It says that it was reversed, but its chunks got their features in the same order.
        List<String> sameOrder = capture("reversed");
        int first = sameOrder.indexOf("finished\tfeatures\t0\t4");
        sameOrder.set(first, "finished\tfeatures\t-1\t4");
        sameOrder.set(first + 1, "finished\tfeatures\t0\t4");
        assertThrows(IllegalArgumentException.class, () -> compare(forward, sameOrder));

        List<String> otherSeed = capture("reversed");
        otherSeed.set(0, "world\tseed 2");
        assertThrows(IllegalArgumentException.class, () -> compare(forward, otherSeed));

        List<String> missingLayer = capture("reversed");
        missingLayer.removeIf(line -> line.startsWith(FEATURES));
        assertThrows(IllegalArgumentException.class, () -> compare(forward, missingLayer));

        List<String> forwardWithoutIt = capture("forward");
        forwardWithoutIt.removeIf(line -> line.startsWith(FEATURES));
        assertThrows(IllegalArgumentException.class, () -> compare(forwardWithoutIt, missingLayer));
    }

    @Test
    void theTaskReadsPassedRunsAndKeepsItsReportOfAFailure() throws IOException {
        Path forward = this.run("forward", capture("forward"));
        Path reversed = this.run("reversed", capture("reversed"));
        CompareTerrainOrder task = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build()
                .getTasks().register("compare", CompareTerrainOrder.class).get();
        Path report = this.directory.resolve("reports/terrain-order.txt");
        task.getForwardRun().set(forward.toFile());
        task.getReversedRun().set(reversed.toFile());
        task.getReport().set(report.toFile());
        task.compare();
        assertTrue(Files.readAllLines(report).contains("First difference: none"));

        List<String> changed = capture("reversed");
        changed.replaceAll(line -> line.startsWith("biomes\tterrain\t0") ? line.replace("plains", "desert") : line);
        Files.write(reversed.resolve("terrain-order.tsv"), changed);
        assertThrows(GradleException.class, task::compare);
        assertTrue(Files.readString(report).contains("terrain biomes (must match): 16 of 32 differ"));

        // A run that failed at its end has a capture, but didn't pass.
        Files.delete(reversed.resolve("vanadium-live-passed.txt"));
        assertThrows(IllegalStateException.class, task::compare);
    }

    private Path run(String name, List<String> capture) throws IOException {
        Path run = Files.createDirectory(this.directory.resolve(name));
        Files.writeString(run.resolve("vanadium-live-passed.txt"), "terrain");
        Files.write(run.resolve("terrain-order.tsv"), capture);
        return run;
    }
}
