package com.synsenetwork.vanadium.gradle;

import org.jspecify.annotations.Nullable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** {@code -Plive.*} properties of the integration suite. The suite itself checks their values. */
final class IntegrationSettings implements FixtureSettings {
    /** What the scenarios take together at most. */
    private final String ticks;

    /** False keeps the ticks at normal speed, for debugging. */
    private final String sprint;

    IntegrationSettings(Function<String, @Nullable String> property) {
        StrictProperties properties = new StrictProperties(property);
        this.ticks = properties.text("live.ticks", "1500");
        this.sprint = properties.text("live.sprint", "true");
    }

    @Override
    public long timeoutMinutes() {
        return 5;
    }

    @Override
    public List<String> jvmArgs() {
        return LiveLaunch.SMALL_JVM;
    }

    @Override
    public Map<String, String> systemProperties() {
        Map<String, String> properties = new LinkedHashMap<>();
        properties.put("vanadium.live.ticks", this.ticks);
        properties.put("vanadium.live.sprint", this.sprint);
        return properties;
    }

    @Override
    public LiveSettings liveSettings() {
        // Lets the clients of the login checks in.
        return LiveSettings.small(Map.of("online-mode", "false", "white-list", "false", "max-players", "5"));
    }

    @Override
    public Map<String, Long> expectedOutputs() {
        return Map.of();
    }

    /** The journey checks have a portal that leads nowhere and a player without a place to respawn. */
    @Override
    public List<String> expectedErrors() {
        return List.of("cannot leave through the portal at",
                "Failed to handle packet net.minecraft.network.protocol.game.ServerboundClientCommandPacket");
    }
}
