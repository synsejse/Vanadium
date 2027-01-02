package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Action;
import org.gradle.api.Task;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

/**
 * Gives a prepared run a copy of the world that another run has saved, so that the other's evidence stays as it was.
 * Refuses a world with files that Minecraft doesn't know.
 */
public final class CopySavedWorld implements Action<Task> {
    private final Path savedRun;
    private final Path run;

    /**
     * @param savedRun the directory of the run that saved the world
     * @param run      a directory without a world
     */
    public CopySavedWorld(File savedRun, File run) {
        this.savedRun = savedRun.toPath();
        this.run = run.toPath();
    }

    @Override
    public void execute(Task task) {
        try {
            checkFiles(this.savedRun);
            copy(this.savedRun, this.run);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        task.getLogger().lifecycle("Opens a copy of the world of {}", this.savedRun);
    }

    static void checkFiles(Path savedRun) throws IOException {
        Path world = savedRun.resolve("world");
        List<String> foreign = PrepareVanillaRun.foreignFiles(world);
        if (!foreign.isEmpty()) {
            throw new IllegalStateException("The world has files that Minecraft doesn't know: " + foreign
                    + "; inspect " + world);
        }
    }

    static void copy(Path savedRun, Path run) throws IOException {
        Path savedWorld = savedRun.resolve("world");
        Path world = run.resolve("world");
        if (Files.exists(world)) {
            throw new IllegalStateException("Refusing to overwrite the world in " + run);
        }

        try (Stream<Path> files = Files.walk(savedWorld)) {
            for (Path file : files.toList()) {
                Files.copy(file, world.resolve(savedWorld.relativize(file)));
            }
        }
    }
}
