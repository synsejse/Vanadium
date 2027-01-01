package com.synsenetwork.vanadium.save;

import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.Util;
import net.minecraft.world.level.storage.LevelStorageSource.LevelDirectory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * {@code level.dat} with Minecraft's own names and format. Unlike Minecraft's method, this throws if the new content
 * didn't get into the file. One thread at a time.
 */
public final class LevelDataFile {
    private LevelDataFile() {
    }

    /** What the file had before is in {@code level.dat_old} then. */
    public static void write(LevelDirectory folder, CompoundTag root) throws IOException {
        Path written = Files.createTempFile(folder.path(), "level", ".dat");
        try {
            // Returns once the device has it.
            NbtIo.writeCompressed(root, written);
            if (!Util.safeReplaceOrMoveFile(folder.dataFile(), written, folder.oldDataFile(), false)) {
                throw new IOException("Could not replace " + folder.dataFile() + ". The log has the reason");
            }
        } finally {
            Files.deleteIfExists(written);
        }
    }
}
