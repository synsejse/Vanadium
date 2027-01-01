package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.minecraft.world.entity.animal.Animal;
import org.jspecify.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The ticks of animals on a server whose game logic is Minecraft's own, read from what Minecraft keeps itself. Nothing
 * is held there. Server thread.
 */
final class TickObserver implements HubObserver {
    private final String platform;
    private final Hub hub;
    private final HubSettings settings;

    /** What the rest is about is the measured time. */
    private final Map<Animal, Integer> ticksBefore = new HashMap<>();
    private final Distribution ticksPerMob = new Distribution();
    private int mobsWithoutTicks;

    /** @param platform what the server runs, for the result */
    TickObserver(String platform, Hub hub, HubSettings settings) {
        this.platform = platform;
        this.hub = hub;
        this.settings = settings;
    }

    @Override
    public String platform() {
        return this.platform;
    }

    @Override
    public @Nullable MobStalls stalls() {
        return null;
    }

    @Override
    public void describe(JsonObject environment) {
    }

    @Override
    public void endTick() {
    }

    @Override
    public void begin() {
        for (Animal animal : this.hub.population()) {
            this.ticksBefore.put(animal, animal.tickCount);
        }
    }

    @Override
    public void end() {
        for (Animal animal : this.hub.population()) {
            Integer before = this.ticksBefore.get(animal);
            if (before != null) {
                int done = animal.tickCount - before;
                this.ticksPerMob.add(done);
                this.mobsWithoutTicks += done == 0 ? 1 : 0;
            }
        }
    }

    @Override
    public void report(JsonObject result) {
        JsonObject mobs = result.getAsJsonObject("mobs");
        mobs.add("ticksPerSurvivingMob", this.ticksPerMob.counts());
        mobs.addProperty("survivingMobsWithoutTicks", this.mobsWithoutTicks);
    }

    @Override
    public void checkWorked(JsonObject result) {
        check(this.ticksPerMob.max() > 0, "no animal ticked");
        check(!this.settings.explore() || result.getAsJsonObject("generation").get("newNetherChunks").getAsLong() > 0,
                "no terrain was generated");
    }
}
