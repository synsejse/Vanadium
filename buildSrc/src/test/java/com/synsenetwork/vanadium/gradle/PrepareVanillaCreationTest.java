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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The directories of a round trip: one for the server that creates the world, and a copy of that for the next one. */
final class PrepareVanillaCreationTest {
    @TempDir
    private Path directory;

    private Path created;
    private Path eula;
    private Path jar;
    private Task task;

    @BeforeEach
    void prepareFiles() throws IOException {
        this.created = this.directory.resolve("trip-created");
        this.eula = Files.writeString(this.directory.resolve("eula.txt"), "eula=true\n");
        this.jar = Files.writeString(this.directory.resolve("server.jar"), "server");
        Project project = ProjectBuilder.builder().withProjectDir(this.directory.toFile()).build();
        this.task = project.getTasks().register("create").get();
    }

    private PrepareVanillaCreation prepare(boolean configurationCache) throws Exception {
        String sha1 = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-1").digest(Files.readAllBytes(this.jar)));
        ServerSettings settings = new ServerSettings(Map.of("online-mode", "false"), Map.of(), null);
        Project project = this.task.getProject();
        return new PrepareVanillaCreation(this.created.toFile(), configurationCache, this.eula.toFile(),
                project.provider(() -> settings), project.provider(this.jar::toFile), project.provider(() -> sha1));
    }

    @Test
    void vanillaStartsWithoutAWorldAndWithoutMods() throws Exception {
        PrepareVanillaCreation prepare = this.prepare(false);
        prepare.execute(this.task);

        List<String> properties = Files.readAllLines(this.created.resolve("server.properties"));
        assertTrue(properties.containsAll(List.of("server-ip=127.0.0.1", "level-seed=12345", "online-mode=false")));
        assertEquals("eula=true\n", Files.readString(this.created.resolve("eula.txt")));
        for (String absent : List.of("world", "mods", "config")) {
            assertFalse(Files.exists(this.created.resolve(absent)), absent);
        }
        assertThrows(IllegalStateException.class, () -> prepare.execute(this.task));
    }

    @Test
    void nothingIsPreparedWithoutAnAcceptedEulaAFreshDirectoryOrMojangsJar() throws Exception {
        PrepareVanillaCreation cached = this.prepare(true);
        assertThrows(IllegalStateException.class, () -> cached.execute(this.task));

        PrepareVanillaCreation prepare = this.prepare(false);
        Files.writeString(this.jar, "patched");
        assertThrows(IllegalStateException.class, () -> prepare.execute(this.task));

        Files.writeString(this.eula, "eula=false\n");
        PrepareVanillaCreation refused = this.prepare(false);
        assertThrows(IllegalStateException.class, () -> refused.execute(this.task));
        assertFalse(Files.exists(this.created));
    }

    @Test
    void theNextServerGetsACopyOfTheWorld() throws IOException {
        Path region = Path.of("world/dimensions/minecraft/overworld/region/r.-2.-2.mca");
        Files.createDirectories(this.created.resolve(region).getParent());
        Files.writeString(this.created.resolve(region), "created by vanilla");
        Path run = Files.createDirectories(this.directory.resolve("trip"));
        CopySavedWorld copy = new CopySavedWorld(this.created.toFile(), run.toFile());
        copy.execute(this.task);

        Files.writeString(run.resolve(region), "changed by v3");
        assertEquals("created by vanilla", Files.readString(this.created.resolve(region)));
        // The world of a run that has begun is its evidence.
        assertThrows(IllegalStateException.class, () -> copy.execute(this.task));
        assertEquals("changed by v3", Files.readString(run.resolve(region)));
    }

    @Test
    void aWorldWithForeignFilesIsNotCopied() throws IOException {
        Files.createDirectories(this.created.resolve("world/data/fabric"));
        Files.writeString(this.created.resolve("world/data/fabric/attachments.dat"), "foreign");
        Path run = Files.createDirectories(this.directory.resolve("trip"));
        assertThrows(IllegalStateException.class,
                () -> new CopySavedWorld(this.created.toFile(), run.toFile()).execute(this.task));
        assertFalse(Files.exists(run.resolve("world")));
    }
}
