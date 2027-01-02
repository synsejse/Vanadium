package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;

/** Writes a fresh directory in which the unmodified Minecraft server creates a world of its own. */
public final class PrepareVanillaCreation implements Action<Task> {
    private final Path run;
    private final boolean configurationCache;
    private final Path eula;
    private final Provider<ServerSettings> settings;
    private final Provider<File> serverJar;
    private final Provider<String> sha1;

    /**
     * @param run                a directory that doesn't exist yet
     * @param configurationCache whether this build uses Gradle's
     * @param eula               the accepted one
     * @param serverJar          Mojang's, as it was downloaded
     * @param sha1               of that jar, from Mojang's version manifest
     */
    public PrepareVanillaCreation(File run, boolean configurationCache, File eula, Provider<ServerSettings> settings,
                                  Provider<File> serverJar, Provider<String> sha1) {
        this.run = run.toPath();
        this.configurationCache = configurationCache;
        this.eula = eula.toPath();
        this.settings = settings;
        this.serverJar = serverJar;
        this.sha1 = sha1;
    }

    @Override
    public void execute(Task task) {
        PrepareLiveRun.checkConfigurationCache(this.configurationCache);
        try {
            PrepareVanillaRun.checkUnmodified(this.serverJar.get().toPath(), this.sha1.get());
            PrepareLiveRun.prepareServer(this.run, this.eula, this.settings.get());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        task.getLogger().lifecycle("Isolated vanilla run: {}", this.run);
    }
}
