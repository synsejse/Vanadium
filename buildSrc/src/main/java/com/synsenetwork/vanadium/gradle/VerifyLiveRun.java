package com.synsenetwork.vanadium.gradle;

import org.gradle.api.Action;
import org.gradle.api.Task;
import org.gradle.api.provider.Provider;
import org.gradle.api.tasks.JavaExec;

import java.io.File;
import java.io.IOException;
import java.io.UncheckedIOException;

/** Checks a finished live run against what its {@link LiveLaunch} expects. */
public final class VerifyLiveRun implements Action<Task> {
    /** Resolved when the run ends. */
    private final Provider<LiveLaunch> launch;

    public VerifyLiveRun(Provider<LiveLaunch> launch) {
        this.launch = launch;
    }

    @Override
    public void execute(Task task) {
        LiveLaunch launch = this.launch.get();
        File run = ((JavaExec) task).getWorkingDir();
        try {
            launch.verify(run.toPath());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        task.getLogger().lifecycle("{} passed; evidence retained in {}", launch.mode(), run);
    }
}
