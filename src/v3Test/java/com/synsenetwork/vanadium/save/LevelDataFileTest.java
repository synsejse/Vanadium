package com.synsenetwork.vanadium.save;

import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.storage.LevelStorageSource.LevelDirectory;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Minecraft's files and nothing else, and no failure that looks like a success. */
@Timeout(60)
final class LevelDataFileTest {
    static {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
    }

    @TempDir
    private Path folder;
    private LevelDirectory level;

    @BeforeEach
    void open() {
        this.level = new LevelDirectory(this.folder);
    }

    private static CompoundTag root(int value) {
        CompoundTag data = new CompoundTag();
        data.putInt("value", value);
        CompoundTag root = new CompoundTag();
        root.put("Data", data);
        return root;
    }

    private static CompoundTag read(Path file) throws IOException {
        return NbtIo.readCompressed(file, NbtAccounter.unlimitedHeap());
    }

    private Set<String> names() throws IOException {
        try (Stream<Path> files = Files.list(this.folder)) {
            return files.map(file -> file.getFileName().toString()).collect(Collectors.toSet());
        }
    }

    @Test
    void theOldContentStaysBesideTheNew() throws IOException {
        LevelDataFile.write(this.level, root(1));
        assertEquals(Set.of("level.dat"), this.names());

        LevelDataFile.write(this.level, root(2));
        assertEquals(Set.of("level.dat", "level.dat_old"), this.names());
        assertEquals(root(2), read(this.folder.resolve("level.dat")));
        assertEquals(root(1), read(this.folder.resolve("level.dat_old")));
    }

    /** Minecraft only logs this. */
    @Test
    void aFileThatCannotBeReplacedIsAFailure() throws IOException {
        LevelDataFile.write(this.level, root(1));
        Path obstacle = Files.createDirectories(this.folder.resolve("level.dat_old").resolve("obstacle"));

        assertThrows(IOException.class, () -> LevelDataFile.write(this.level, root(2)));
        assertEquals(root(1), read(this.folder.resolve("level.dat")));
        assertEquals(Set.of("level.dat", "level.dat_old"), this.names(), "a temporary file is left");

        Files.delete(obstacle);
        LevelDataFile.write(this.level, root(2));
        assertEquals(root(2), read(this.folder.resolve("level.dat")));
    }
}
