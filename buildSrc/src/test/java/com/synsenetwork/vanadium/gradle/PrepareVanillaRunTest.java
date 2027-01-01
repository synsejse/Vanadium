package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.testfixtures.ProjectBuilder;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

final class PrepareVanillaRunTest {
    private static final String REGION = "dimensions/minecraft/overworld/region/r.-1.0.mca";

    @TempDir
    private Path directory;

    private Path saved;
    private Path run;
    private Path jar;
    private Task task;

    @BeforeEach
    void saveWorld() throws IOException {
        this.saved = this.directory.resolve("integration");
        this.run = this.directory.resolve("integration-vanilla");
        this.jar = Files.writeString(this.directory.resolve("server.jar"), "server");
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        this.task = project.getTasks().register("reopen").get();

        for (String file : List.of("eula.txt", "server.properties", "mods/integration.jar", "config/vanadium.toml")) {
            this.write(this.saved.resolve(file));
        }
        for (String file : List.of("level.dat", "session.lock", "data/minecraft/weather.dat", REGION,
                "players/data/38836634-65aa-45a8-b5c5-a5d696e1110d.dat",
                "dimensions/minecraft/overworld/entities/c.40.-3.mcc",
                "dimensions/minecraft/the_end/data/minecraft/raids.dat")) {
            this.write(this.saved.resolve("world").resolve(file));
        }
    }

    private void write(Path file) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, file.getFileName().toString());
    }

    private PrepareVanillaRun prepare(String sha1) {
        return new PrepareVanillaRun(this.saved.toFile(), this.run.toFile(),
                this.task.getProject().provider(this.jar::toFile), this.task.getProject().provider(() -> sha1));
    }

    private String sha1() throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(this.jar)));
    }

    @Test
    void vanillaGetsACopyOfTheWorldWithoutTheMods() throws Exception {
        PrepareVanillaRun prepare = this.prepare(this.sha1());
        prepare.execute(this.task);

        Path region = this.run.resolve("world").resolve(REGION);
        assertEquals("r.-1.0.mca", Files.readString(region));
        assertTrue(Files.isRegularFile(this.run.resolve("eula.txt")));
        assertTrue(Files.isRegularFile(this.run.resolve("server.properties")));
        assertFalse(Files.exists(this.run.resolve("mods")));
        assertFalse(Files.exists(this.run.resolve("config")));

        Files.writeString(region, "changed by vanilla");
        assertEquals("r.-1.0.mca", Files.readString(this.saved.resolve("world").resolve(REGION)));
        assertThrows(IllegalStateException.class, () -> prepare.execute(this.task));
    }

    @Test
    void aChangedServerJarIsRefused() throws Exception {
        String sha1 = this.sha1();
        Files.writeString(this.jar, "patched");
        assertThrows(IllegalStateException.class, () -> this.prepare(sha1).execute(this.task));
        assertFalse(Files.exists(this.run));
    }

    @Test
    void filesOfModsInTheWorldAreRefused() throws Exception {
        Path world = this.saved.resolve("world");
        assertEquals(List.of(), PrepareVanillaRun.foreignFiles(world));

        List<String> foreign = List.of("data/fabric/attachments.dat", "data/minecraft/raids.dat.tmp",
                "data/minecraft/vanadium_turns.dat", "dimensions/minecraft/overworld/region/r.0.0.journal",
                "players/data/069a79f4-44e9-4726-a5be-fca90e38aaf5-123.dat", "vanadium/journal.bin");
        for (String file : foreign) {
            this.write(world.resolve(file));
        }
        assertEquals(foreign, PrepareVanillaRun.foreignFiles(world));
        assertThrows(IllegalStateException.class, () -> this.prepare(this.sha1()).execute(this.task));
        assertFalse(Files.exists(this.run));
    }
}
