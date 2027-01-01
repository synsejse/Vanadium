package com.synsenetwork.vanadium.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/** Compares two passed runs of the terrain checks that generated the same chunks in opposite orders. */
@UntrackedTask(because = "It reports on the two runs each time it is asked")
public abstract class CompareTerrainOrder extends DefaultTask {
    /** The directory of the run with {@code -Pterrain.order=forward}. */
    @Internal
    public abstract DirectoryProperty getForwardRun();

    /** The directory of the run with {@code -Pterrain.order=reversed}. */
    @Internal
    public abstract DirectoryProperty getReversedRun();

    /** Also written if the comparison fails. */
    @OutputFile
    public abstract RegularFileProperty getReport();

    @TaskAction
    public void compare() throws IOException {
        TerrainOrderComparison comparison = new TerrainOrderComparison(
                TerrainOrderCapture.read(this.getForwardRun().get().getAsFile().toPath()),
                TerrainOrderCapture.read(this.getReversedRun().get().getAsFile().toPath()));

        List<String> lines = comparison.report();
        Path report = this.getReport().get().getAsFile().toPath();
        Files.createDirectories(report.getParent());
        Files.write(report, lines);
        lines.forEach(this.getLogger()::lifecycle);
        if (comparison.firstForbidden() != null) {
            throw new GradleException("The order of generation changed the " + comparison.firstForbidden()
                    + "; see " + report);
        }
        this.getLogger().lifecycle("Report written to {}", report);
    }
}
