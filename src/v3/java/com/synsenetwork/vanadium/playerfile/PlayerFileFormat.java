package com.synsenetwork.vanadium.playerfile;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.util.FileUtil;
import net.minecraft.util.StrictJsonParser;
import net.minecraft.util.Util;
import org.jspecify.annotations.Nullable;

import java.io.IOException;
import java.io.Reader;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Objects;
import java.util.Set;

/**
 * Minecraft's own formats and names for a player's files. Unlike Minecraft's methods, these throw if the new content
 * didn't get into the file. One thread at a time per file.
 */
final class PlayerFileFormat {
    static final String DATA_SUFFIX = ".dat";

    /** As Minecraft writes statistics and advancements. */
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private PlayerFileFormat() {
    }

    /** As in {@code PlayerDataStorage.save}: what the file had before is in {@code .dat_old} then. */
    static void writeData(Path file, CompoundTag data) throws IOException {
        Path folder = folder(file);
        String name = file.getFileName().toString();
        String player = name.substring(0, name.length() - DATA_SUFFIX.length());

        Path written = Files.createTempFile(folder, player + "-", DATA_SUFFIX);
        try {
            // Returns once the device has it.
            NbtIo.writeCompressed(data, written);
            if (!Util.safeReplaceOrMoveFile(file, written, folder.resolve(player + ".dat_old"), false)) {
                throw new IOException("Could not replace " + file + ". The log has the reason");
            }
        } finally {
            Files.deleteIfExists(written);
        }
    }

    /**
     * Minecraft writes into the file itself, which a crash can leave half written. This replaces it at once.
     *
     * <p>Only ever clean up a file we created. On POSIX a statistics reader may run as another user, so request the
     * original permissions or, for a first save, ordinary file permissions subject to the server's umask.
     */
    static void writeJson(Path file, JsonElement json) throws IOException {
        replaceJson(file, json, GSON);
    }

    /** {@link #writeJson} for a file that Minecraft formats in another way. */
    static void replaceJson(Path file, JsonElement json, Gson gson) throws IOException {
        Path folder = folder(file);
        FileUtil.createDirectoriesSafe(folder);
        String prefix = file.getFileName() + "-";
        Path written;
        if (Files.getFileAttributeView(folder, PosixFileAttributeView.class) != null) {
            Set<PosixFilePermission> permissions = Files.exists(file) ? Files.getPosixFilePermissions(file)
                    : PosixFilePermissions.fromString("rw-rw-rw-");
            written = Files.createTempFile(folder, prefix, ".tmp", PosixFilePermissions.asFileAttribute(permissions));
        } else {
            written = Files.createTempFile(folder, prefix, ".tmp");
        }
        try {
            try (Writer writer = Files.newBufferedWriter(written, StandardCharsets.UTF_8)) {
                gson.toJson(json, gson.newJsonWriter(writer));
            }
            try (FileChannel channel = FileChannel.open(written, StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(written, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(written);
        }
    }

    /** Returns null if there is no such file. Throws what Minecraft's parser throws if it is damaged. */
    static @Nullable JsonElement readJson(Path file) throws IOException {
        if (!Files.isRegularFile(file)) {
            return null;
        }
        try (Reader reader = Files.newBufferedReader(file, StandardCharsets.UTF_8)) {
            return StrictJsonParser.parse(reader);
        }
    }

    private static Path folder(Path file) {
        return Objects.requireNonNull(file.getParent(), "a player's file has a folder");
    }
}
