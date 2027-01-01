package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import com.synsenetwork.vanadium.live.Reflection;
import net.minecraft.world.entity.animal.Animal;
import net.minecraft.world.level.block.entity.HopperBlockEntity;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * The ticks of animals and hoppers on a server whose game logic is Minecraft's own, read from what Minecraft keeps
 * itself. Nothing is held there. Server thread.
 */
final class TickObserver implements HubObserver {
    /** In ticks, 0 or less if the hopper may move items. Private in Minecraft. */
    private static final Field COOLDOWN = Reflection.field(HopperBlockEntity.class, "cooldownTime");

    private final String platform;
    private final Hub hub;
    private final HubSettings settings;

    /** The hoppers during the measured time and their cooldowns at the end of the last tick, otherwise empty. */
    private List<HopperBlockEntity> hoppers = List.of();
    private int[] cooldowns = {};

    /** What the rest is about is the measured time. */
    private final Map<Animal, Integer> ticksBefore = new HashMap<>();
    private final Distribution ticksPerMob = new Distribution();
    private int mobsWithoutTicks;
    private long cooldownRestarts;

    /** @param platform what the server runs, for the result */
    TickObserver(String platform, Hub hub, HubSettings settings) {
        this.platform = platform;
        this.hub = hub;
        this.settings = settings;
    }

    private static int cooldown(HopperBlockEntity hopper) {
        return Reflection.<Integer>get(COOLDOWN, hopper);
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

    /** The items themselves don't show it: two hoppers that pass one to each other in a tick have as many as before. */
    @Override
    public void endTick() {
        for (int i = 0; i < this.cooldowns.length; i++) {
            int cooldown = cooldown(this.hoppers.get(i));
            this.cooldownRestarts += cooldown > this.cooldowns[i] ? 1 : 0;
            this.cooldowns[i] = cooldown;
        }
    }

    @Override
    public void begin() {
        for (Animal animal : this.hub.population()) {
            this.ticksBefore.put(animal, animal.tickCount);
        }
        this.hoppers = this.hub.hoppers();
        this.cooldowns = this.hoppers.stream().mapToInt(TickObserver::cooldown).toArray();
    }

    @Override
    public void end() {
        this.hoppers = List.of();
        this.cooldowns = new int[0];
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
    public void report(JsonObject mobs, JsonObject machines, JsonObject generation) {
        mobs.add("ticksPerSurvivingMob", this.ticksPerMob.counts());
        mobs.addProperty("survivingMobsWithoutTicks", this.mobsWithoutTicks);
        machines.addProperty("hopperCooldownRestarts", this.cooldownRestarts);
    }

    @Override
    public void checkWorked(JsonObject result) {
        check(this.ticksPerMob.max() > 0, "no animal ticked");
        check(this.cooldownRestarts > 0, "no hopper passed anything on");
        check(!this.settings.explore() || result.getAsJsonObject("generation").get("newNetherChunks").getAsLong() > 0,
                "no terrain was generated");
    }
}
