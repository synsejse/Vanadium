package com.synsenetwork.vanadium.gradle;

import org.gradle.api.GradleException;
import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class InstallRuntimeModsTest {
    @TempDir
    private Path directory;

    /** The task with C2ME and Lithium in its cache. */
    private InstallRuntimeMods task() throws IOException {
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        InstallRuntimeMods task = project.getTasks().register("installRuntimeMods", InstallRuntimeMods.class).get();
        task.getRuntimeMods().from(this.jar("cache/c2me-pinned.jar", "c2me", "1").toFile(),
                this.jar("cache/lithium-pinned.jar", "lithium", "1").toFile());
        task.getModsDirectory().set(this.directory.resolve("run/mods").toFile());
        return task;
    }

    private Path jar(String name, String id, String version) throws IOException {
        Path jar = this.directory.resolve(name);
        Files.createDirectories(jar.getParent());
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(jar))) {
            zip.putNextEntry(new ZipEntry("fabric.mod.json"));
            String metadata = "{\"id\":\"" + id + "\",\"version\":\"" + version + "\"}";
            zip.write(metadata.getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
        }
        return jar;
    }

    @Test
    void installsVerifiedInputsAndKeepsUnrelatedModsOnRepeatedRuns() throws IOException {
        InstallRuntimeMods task = this.task();
        Path other = this.jar("run/mods/unrelated.jar", "other", "1");
        byte[] original = Files.readAllBytes(other);
        task.install();
        task.install();
        for (File source : task.getRuntimeMods().getFiles()) {
            assertArrayEquals(Files.readAllBytes(source.toPath()),
                    Files.readAllBytes(this.directory.resolve("run/mods").resolve(source.getName())));
        }
        assertArrayEquals(original, Files.readAllBytes(other));
        assertTrue(task.getOutputs().getFiles().isEmpty(),
                "Gradle cleanup must not own files in the user's mods directory");
    }

    @Test
    void detectsOtherVersionsByModIdBeforeWritingAnyFiles() throws IOException {
        InstallRuntimeMods task = this.task();
        Path conflict = this.jar("run/mods/renamed.jar", "c2me", "old");
        byte[] original = Files.readAllBytes(conflict);
        GradleException error = assertThrows(GradleException.class, task::install);
        assertTrue(error.getMessage().contains("renamed.jar"));
        assertArrayEquals(original, Files.readAllBytes(conflict));
        assertFalse(Files.exists(this.directory.resolve("run/mods/lithium-pinned.jar")));
        assertFalse(Files.exists(this.directory.resolve("run/mods/c2me-pinned.jar")));
    }

    @Test
    void refusesToOverwriteAnAlteredJarWithTheExpectedName() throws IOException {
        InstallRuntimeMods task = this.task();
        Path conflict = this.jar("run/mods/c2me-pinned.jar", "c2me", "modified");
        byte[] original = Files.readAllBytes(conflict);
        assertThrows(GradleException.class, task::install);
        assertArrayEquals(original, Files.readAllBytes(conflict));
    }

    @Test
    void refusesAConflictingFilenameEvenWhenItContainsAnotherMod() throws IOException {
        InstallRuntimeMods task = this.task();
        Path conflict = this.jar("run/mods/c2me-pinned.jar", "other", "1");
        byte[] original = Files.readAllBytes(conflict);
        assertThrows(GradleException.class, task::install);
        assertArrayEquals(original, Files.readAllBytes(conflict));
    }
}
