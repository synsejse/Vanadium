package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Takes the world of a finished live run to the unmodified Minecraft server. That one gets a copy, so that the run's
 * own evidence stays as it was, and neither mods nor their configuration.
 */
public final class PrepareVanillaRun implements Action<Task> {
    /** The name of a player's file. A longer one is of a write that didn't finish. */
    private static final String PLAYER = "[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}";

    /** Every file that Minecraft 26.3 itself has in a world once it has stopped, relative to it. */
    private static final Pattern VANILLA_FILE = Pattern.compile("level\\.dat|level\\.dat_old|session\\.lock|icon\\.png"
            + "|players/data/" + PLAYER + "\\.dat(_old)?|players/(stats|advancements)/" + PLAYER + "\\.json"
            + "|data/minecraft/.+\\.dat"
            + "|dimensions/minecraft/[^/]+/(data/minecraft/.+\\.dat"
            + "|(region|entities|poi)/(r\\..+\\.mca|c\\..+\\.mcc))");

    private final Path savedRun;
    private final Path run;
    private final Provider<File> serverJar;
    private final Provider<String> sha1;

    /**
     * @param savedRun  the directory of the run that saved the world
     * @param run       a directory that doesn't exist yet
     * @param serverJar Mojang's, as it was downloaded
     * @param sha1      of that jar, from Mojang's version manifest
     */
    public PrepareVanillaRun(File savedRun, File run, Provider<File> serverJar, Provider<String> sha1) {
        this.savedRun = savedRun.toPath();
        this.run = run.toPath();
        this.serverJar = serverJar;
        this.sha1 = sha1;
    }

    @Override
    public void execute(Task task) {
        try {
            checkUnmodified(this.serverJar.get().toPath(), this.sha1.get());
            this.prepare();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        task.getLogger().lifecycle("Isolated vanilla run: {}", this.run);
    }

    private static void checkUnmodified(Path jar, String sha1) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-1");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        try (InputStream input = new DigestInputStream(Files.newInputStream(jar), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(sha1)) {
            throw new IllegalStateException("This is not Mojang's server jar: " + jar);
        }
    }

    private void prepare() throws IOException {
        if (Files.exists(this.run)) {
            throw new IllegalStateException("Refusing to reuse a live-test world: " + this.run);
        }

        Path savedWorld = this.savedRun.resolve("world");
        List<String> foreign = foreignFiles(savedWorld);
        if (!foreign.isEmpty()) {
            throw new IllegalStateException("The world has files that Minecraft doesn't know: " + foreign
                    + "; inspect " + savedWorld);
        }

        Files.createDirectories(this.run);
        // The accepted one that the saved run was given.
        Files.copy(this.savedRun.resolve("eula.txt"), this.run.resolve("eula.txt"));
        Files.copy(this.savedRun.resolve("server.properties"), this.run.resolve("server.properties"));
        try (Stream<Path> files = Files.walk(savedWorld)) {
            for (Path file : files.toList()) {
                Files.copy(file, this.run.resolve("world").resolve(savedWorld.relativize(file)));
            }
        }
    }

    /** What a mod has left in a world, relative to it. */
    static List<String> foreignFiles(Path world) throws IOException {
        try (Stream<Path> files = Files.walk(world)) {
            return files.filter(Files::isRegularFile)
                    .map(file -> world.relativize(file).toString().replace(File.separatorChar, '/'))
                    .filter(file -> !VANILLA_FILE.matcher(file).matches()
                            || file.toLowerCase(Locale.ROOT).contains("vanadium"))
                    .sorted().toList();
        }
    }
}
