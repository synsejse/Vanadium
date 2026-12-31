package com.synsenetwork.vanadium.gradle;

import groovy.json.JsonSlurper;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.DirectoryProperty;
import org.gradle.api.tasks.InputFiles;
import org.gradle.api.tasks.Internal;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;
import org.jspecify.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/** Installs verified release jars without replacing the developer's mods or removing other versions. */
@UntrackedTask(because = "The interactive mods directory is user-owned; installation checks conflicts on every run")
public abstract class InstallRuntimeMods extends DefaultTask {
    @InputFiles
    @PathSensitive(PathSensitivity.NAME_ONLY)
    public abstract ConfigurableFileCollection getRuntimeMods();

    @Internal
    public abstract DirectoryProperty getModsDirectory();

    @TaskAction
    public void install() throws IOException {
        Map<String, Path> byId = new LinkedHashMap<>();
        Map<String, Path> byName = new LinkedHashMap<>();
        for (File jar : this.getRuntimeMods().getFiles()) {
            String id = modId(jar);
            if (id == null) {
                throw new IllegalArgumentException("Runtime jar has no Fabric metadata: " + jar);
            }
            if (byId.put(id, jar.toPath()) != null) {
                throw new IllegalArgumentException("Runtime jars must have distinct Fabric mod IDs");
            }

            byName.put(jar.getName(), jar.toPath());
        }

        Path directory = this.getModsDirectory().get().getAsFile().toPath();
        // The entire installation is checked before either jar is written.
        checkConflicts(directory, byId, byName);
        for (Path source : byId.values()) {
            this.install(source, directory.resolve(source.getFileName()));
        }
    }

    /** Filenames alone do not identify a mod. */
    private static void checkConflicts(Path directory, Map<String, Path> byId, Map<String, Path> byName)
            throws IOException {
        if (!Files.exists(directory)) {
            return;
        }

        try (DirectoryStream<Path> installed = Files.newDirectoryStream(directory, "*.jar")) {
            for (Path jar : installed) {
                if (!Files.isRegularFile(jar)) {
                    continue;
                }

                Path name = jar.getFileName();
                Path source = byId.getOrDefault(modId(jar.toFile()), byName.get(name.toString()));
                if (source != null && (!name.equals(source.getFileName()) || Files.mismatch(jar, source) != -1)) {
                    throw new GradleException("Conflicting runtime mod: " + jar + ". Move it aside before installing "
                            + source.getFileName() + ".");
                }
            }
        }
    }

    private void install(Path source, Path target) throws IOException {
        if (Files.exists(target)) {
            return;
        }

        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "runtime-mod-", ".install");
        try {
            Files.copy(source, temporary, StandardCopyOption.REPLACE_EXISTING);
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
        this.getLogger().lifecycle("Installed runtime mod: {}", target);
    }

    /** Null for a jar that is no Fabric mod. */
    private static @Nullable String modId(File file) throws IOException {
        try (ZipFile jar = new ZipFile(file)) {
            ZipEntry metadata = jar.getEntry("fabric.mod.json");
            if (metadata == null) {
                return null;
            }

            try (InputStream input = jar.getInputStream(metadata)) {
                if (new JsonSlurper().parse(input) instanceof Map<?, ?> data && data.get("id") instanceof String id) {
                    return id;
                }
            }
            throw new IllegalArgumentException("Fabric metadata has no mod ID: " + file);
        }
    }
}
