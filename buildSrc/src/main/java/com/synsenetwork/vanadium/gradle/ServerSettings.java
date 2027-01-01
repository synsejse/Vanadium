package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * What a fixture's server reads when it starts.
 *
 * @param serverProperties override the isolated defaults of {@link PrepareLiveRun}
 * @param vanadium         the whole {@code vanadium.toml}, which isn't written without entries
 * @param c2meParallelism  null leaves C2ME on its own default
 */
public record ServerSettings(Map<String, String> serverProperties, Map<String, String> vanadium,
                             @Nullable Integer c2meParallelism) implements Serializable {

    /** For the fixtures that don't measure a whole server: four workers for Vanadium and for C2ME. */
    static ServerSettings small(Map<String, String> serverProperties) {
        Map<String, String> vanadium = new LinkedHashMap<>();
        vanadium.put("workers", "4");
        vanadium.put("isolation", "2");
        return new ServerSettings(serverProperties, vanadium, 4);
    }
}
