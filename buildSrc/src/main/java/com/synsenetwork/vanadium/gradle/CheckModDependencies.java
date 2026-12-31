package com.synsenetwork.vanadium.gradle;

import groovy.json.JsonSlurper;
import org.gradle.api.DefaultTask;
import org.gradle.api.GradleException;
import org.gradle.api.file.RegularFileProperty;
import org.gradle.api.provider.MapProperty;
import org.gradle.api.tasks.Input;
import org.gradle.api.tasks.InputFile;
import org.gradle.api.tasks.OutputFile;
import org.gradle.api.tasks.PathSensitive;
import org.gradle.api.tasks.PathSensitivity;
import org.gradle.api.tasks.TaskAction;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Fails when a hand-written {@code depends} constraint in {@code fabric.mod.json} drifts from the version the build
 * pins. The minima are the pinned versions on purpose: only the pins are compiled against and run by the live tests, so
 * a pin change must update the manifest in the same change (and an older minimum needs evidence it still works).
 */
public abstract class CheckModDependencies extends DefaultTask {
    @InputFile
    @PathSensitive(PathSensitivity.NONE)
    public abstract RegularFileProperty getManifest();

    /** Mod id to the exact constraint the manifest must declare. */
    @Input
    public abstract MapProperty<String, String> getExpected();

    /** Written on success so an unchanged manifest and pin set stays up to date. */
    @OutputFile
    public abstract RegularFileProperty getMarker();

    @TaskAction
    public void checkConstraints() throws IOException {
        Path manifest = this.getManifest().get().getAsFile().toPath();
        Map<String, String> expected = this.getExpected().get();
        List<String> problems = drift(Files.readString(manifest), expected);
        if (!problems.isEmpty()) {
            throw new GradleException(manifest + " disagrees with the pinned versions:\n  "
                    + String.join("\n  ", problems)
                    + "\nUpdate its depends block to the pins (gradle.properties, Java toolchain).");
        }

        StringBuilder checked = new StringBuilder();
        expected.forEach((id, constraint) -> checked.append(id).append(' ').append(constraint).append('\n'));
        Files.writeString(this.getMarker().get().getAsFile().toPath(), checked);
    }

    /** What the manifest declares otherwise, a line for each. */
    static List<String> drift(String manifest, Map<String, String> expected) {
        Map<?, ?> depends = Map.of();
        if (new JsonSlurper().parseText(manifest) instanceof Map<?, ?> root
                && root.get("depends") instanceof Map<?, ?> declared) {
            depends = declared;
        }

        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, String> pin : expected.entrySet()) {
            Object actual = depends.get(pin.getKey());
            if (actual == null) {
                problems.add("depends." + pin.getKey() + " is missing, expected \"" + pin.getValue() + "\"");
            } else if (!actual.equals(pin.getValue())) {
                problems.add("depends." + pin.getKey() + " is \"" + actual + "\", expected \"" + pin.getValue()
                        + "\"");
            }
        }
        return problems;
    }
}
