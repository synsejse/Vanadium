package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonObject;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.phys.Vec3;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * What else goes on around the {@link Hub} with {@code hub.survival=true}, the same on every server: a
 * {@link Village} in the east, a {@link Quarry} in the south, {@link Monsters} in the west and the north, natural
 * spawning in all levels and an autosave halfway through the measured time.
 *
 * <p>The places are far enough apart that zombies don't look for villagers, explosions hurt nobody, and monsters can
 * spawn in their room, for which no player may be within 24 blocks. Server thread.
 */
final class Survival {
    /** When villagers work, by day. Time doesn't advance. */
    private static final int WORK_TIME = 4_000;

    /** From the hub's wall to each place, in blocks. */
    private static final int VILLAGE_DISTANCE = 5;
    private static final int QUARRY_DISTANCE = 11;
    private static final int SHELTER_DISTANCE = 11;
    private static final int ROOM_DISTANCE = 24;

    /** Of five levels that would take all damage. What is left heals at once. */
    private static final int RESISTANCE = 3;
    private static final int REGENERATION = 1;

    private final DedicatedServer server;
    private final ServerLevel level;
    private final Village village;
    private final Quarry quarry;
    private final Monsters monsters;
    private final Autosaves autosaves;
    private final List<Site> sites = new ArrayList<>();
    private final LongAdder deaths = new LongAdder();

    /** When to ask for the autosave, by {@code nanoTime}, as long as {@link #awaitsAutosave}. */
    private long autosaveNanos;
    private boolean awaitsAutosave;

    Survival(DedicatedServer server, ServerLevel level, Hub hub) {
        this.server = server;
        this.level = level;
        int y = hub.groundY();
        int edge = hub.radius() + 1;
        this.village = new Village(level, new BlockPos(edge + VILLAGE_DISTANCE, y, 0));
        this.quarry = new Quarry(server, level, new BlockPos(-8, y, edge + QUARRY_DISTANCE));
        int shelter = Monsters.shelterWidth();
        int room = Monsters.roomWidth();
        this.monsters = new Monsters(level,
                new BlockPos(-edge - SHELTER_DISTANCE - shelter, y, -shelter / 2),
                new BlockPos(-room / 2, y, -edge - ROOM_DISTANCE - room));
        this.autosaves = new Autosaves(server);
        this.sites.add(this.village.site());
        this.sites.add(this.quarry.site());
        this.sites.addAll(this.monsters.sites());
    }

    /** Asks for the chunks and listens to what happens. */
    void load() {
        this.sites.forEach(Site::load);

        ServerEntityEvents.ENTITY_LOAD.register(this.monsters::noteArrival);
        ServerLivingEntityEvents.AFTER_DAMAGE.register((entity, source, _, _, _) ->
                this.monsters.noteDamage(entity, source));
        ServerLivingEntityEvents.AFTER_DEATH.register((entity, _) -> {
            if (entity instanceof ServerPlayer) {
                this.deaths.increment();
            }
        });
        ServerLifecycleEvents.BEFORE_SAVE.register((_, flush, force) -> this.autosaves.noteBegin(flush, force));
        ServerLifecycleEvents.AFTER_SAVE.register((_, flush, force) -> this.autosaves.noteEnd(flush, force));
    }

    boolean isLoaded() {
        return this.sites.stream().allMatch(Site::isLoaded);
    }

    void build() {
        this.server.handleConsoleInput("time set " + WORK_TIME, this.server.createCommandSourceStack());
        this.village.build();
        this.quarry.build();
        this.monsters.build();
    }

    Vec3 visitorHome() {
        return this.monsters.middleOfShelter();
    }

    /** Lets monsters hit a player for as long as the run takes. The test clients can't respawn. */
    void protect(ServerPlayer player) {
        player.addEffect(new MobEffectInstance(MobEffects.RESISTANCE, MobEffectInstance.INFINITE_DURATION, RESISTANCE,
                false, false));
        player.addEffect(new MobEffectInstance(MobEffects.REGENERATION, MobEffectInstance.INFINITE_DURATION,
                REGENERATION, false, false));
    }

    /** Once everyone is in their place, and nothing that spawns can get in the way of what is built. */
    void start() {
        this.level.getGameRules().set(GameRules.SPAWN_MOBS, true, this.server);
    }

    /** The measured time begins. */
    void begin(long now, Duration time) {
        this.village.begin();
        this.quarry.begin();
        this.monsters.begin();
        this.autosaves.begin();
        this.autosaveNanos = now + time.toNanos() / 2;
        this.awaitsAutosave = true;
    }

    void endTick(long now) {
        check(this.deaths.sum() == 0, "a player died");
        this.village.endTick();
        this.quarry.endTick(now);
        this.monsters.endTick();
        if (this.awaitsAutosave && now - this.autosaveNanos >= 0) {
            this.awaitsAutosave = false;
            this.autosaves.request();
        }
    }

    /** When the measured time is over. */
    JsonObject report() {
        JsonObject json = new JsonObject();
        json.addProperty("time", this.level.getDefaultClockTime());
        json.add("village", this.village.report());
        json.add("quarry", this.quarry.report());
        json.add("monsters", this.monsters.report());
        json.add("autosaves", this.autosaves.report());
        return json;
    }

    /** Fails if a part of it stood still in the measured time. */
    void checkWorked(JsonObject report) {
        this.village.checkWorked(report.getAsJsonObject("village"));
        this.quarry.checkWorked();
        this.monsters.checkWorked(report.getAsJsonObject("monsters"));
        this.autosaves.checkWorked();
    }
}
