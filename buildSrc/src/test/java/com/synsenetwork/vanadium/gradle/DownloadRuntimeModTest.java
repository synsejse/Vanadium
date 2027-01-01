package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Project;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

final class DownloadRuntimeModTest {
    @TempDir
    private Path directory;

    /** A task that downloads these bytes. */
    private DownloadRuntimeMod task(byte... expected) throws Exception {
        Path source = Files.write(this.directory.resolve("source.jar"), expected);
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        DownloadRuntimeMod task = project.getTasks().register("downloadRuntimeMod", DownloadRuntimeMod.class).get();
        task.getDownloadUrl().set(source.toUri().toString());
        task.getSha512().set(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-512").digest(expected)));
        task.getDestination().set(this.directory.resolve("mods/runtime.jar").toFile());
        return task;
    }

    @Test
    void onlyPublishesAVerifiedDownload() throws Exception {
        byte[] bytes = {1, 2, 3};
        DownloadRuntimeMod task = this.task(bytes);
        task.prepare();
        assertArrayEquals(bytes, Files.readAllBytes(this.directory.resolve("mods/runtime.jar")));
        // A verified cached artifact does not need the download source.
        Files.delete(this.directory.resolve("source.jar"));
        task.prepare();
    }

    @Test
    void failedDownloadLeavesNoArtifactOrTemporaryFile() throws Exception {
        DownloadRuntimeMod task = this.task((byte) 1, (byte) 2, (byte) 3);
        task.getSha512().set("wrong");
        assertThrows(IllegalStateException.class, task::prepare);
        assertFalse(Files.exists(this.directory.resolve("mods/runtime.jar")));
        try (Stream<Path> left = Files.list(this.directory.resolve("mods"))) {
            assertEquals(0, left.count());
        }
    }

    @Test
    void tamperedCachedJarIsRejectedWithoutOverwritingIt() throws Exception {
        DownloadRuntimeMod task = this.task((byte) 1, (byte) 2, (byte) 3);
        Path target = this.directory.resolve("mods/runtime.jar");
        Files.createDirectories(target.getParent());
        Files.write(target, new byte[]{9});
        assertThrows(IllegalStateException.class, task::prepare);
        assertArrayEquals(new byte[]{9}, Files.readAllBytes(target));
    }
}
