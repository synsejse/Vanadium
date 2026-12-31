package com.synsenetwork.vanadium.gradle;

import org.gradle.api.DefaultTask;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.Property;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.TaskAction;
import org.gradle.api.tasks.UntrackedTask;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.URLConnection;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/** Downloads a pinned release jar if it isn't there yet, and verifies it. */
@UntrackedTask(because = "Every build verifies the jar anew, whoever has changed it meanwhile")
public abstract class DownloadRuntimeMod extends DefaultTask {
    private static final int TIMEOUT_MILLIS = 60_000;

    @Input
    public abstract Property<String> getDownloadUrl();

    @Input
    public abstract Property<String> getSha512();

    @OutputFile
    public abstract RegularFileProperty getDestination();

    @TaskAction
    public void prepare() throws IOException, NoSuchAlgorithmException {
        Path target = this.getDestination().get().getAsFile().toPath();
        if (!Files.exists(target)) {
            this.download(target);
        }
        this.verify(target, target.toString());
        this.getLogger().lifecycle("Verified runtime mod: {}", target);
    }

    /** Only a verified download gets the jar's name. */
    private void download(Path target) throws IOException, NoSuchAlgorithmException {
        String url = this.getDownloadUrl().get();
        Files.createDirectories(target.getParent());
        Path temporary = Files.createTempFile(target.getParent(), "runtime-mod-", ".download");
        try {
            URLConnection connection = URI.create(url).toURL().openConnection();
            connection.setConnectTimeout(TIMEOUT_MILLIS);
            connection.setReadTimeout(TIMEOUT_MILLIS);
            connection.setRequestProperty("User-Agent", "Vanadium-development");
            try (InputStream input = connection.getInputStream()) {
                Files.copy(input, temporary, StandardCopyOption.REPLACE_EXISTING);
            }
            this.verify(temporary, url);
            Files.move(temporary, target);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private void verify(Path file, String name) throws IOException, NoSuchAlgorithmException {
        MessageDigest digest = MessageDigest.getInstance("SHA-512");
        try (InputStream input = new DigestInputStream(Files.newInputStream(file), digest)) {
            input.transferTo(OutputStream.nullOutputStream());
        }
        if (!HexFormat.of().formatHex(digest.digest()).equals(this.getSha512().get())) {
            throw new IllegalStateException("Runtime mod checksum mismatch: " + name);
        }
    }
}
