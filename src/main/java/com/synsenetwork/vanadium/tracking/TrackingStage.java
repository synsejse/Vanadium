package com.synsenetwork.vanadium.tracking;

import com.synsenetwork.vanadium.Vanadium;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;

import java.util.ArrayList;
import java.util.List;

/**
 * Entity tracking for every level at once, as the last thing a tick does before its packets go out: after entities,
 * block entities, player ticks and chunk sending. Vanilla tracks each level before that level's entities tick, so its
 * players get every movement a tick later. One per server, on its thread.
 */
public final class TrackingStage {
    private final MinecraftServer server;
    private final TickScheduler scheduler;
    private final List<Runnable> entityJobs = new ArrayList<>();
    private final List<Runnable> playerJobs = new ArrayList<>();

    public TrackingStage(MinecraftServer server, TickScheduler scheduler) {
        this.server = server;
        this.scheduler = scheduler;
    }

    public void run() {
        List<EntityTracker> trackers = new ArrayList<>();
        for (ServerLevel level : this.server.getAllLevels()) {
            trackers.add(((EntityTrackerAccess) level.getChunkSource().chunkMap).vanadium$tracker());
        }

        try {
            for (EntityTracker tracker : trackers) {
                tracker.prepare(this.entityJobs, this.playerJobs);
            }
            this.runWave(Stage.TRACKING, this.entityJobs);
            this.runWave(Stage.OUTPUT, this.playerJobs);
        } finally {
            this.entityJobs.clear();
            this.playerJobs.clear();
        }

        for (EntityTracker tracker : trackers) {
            tracker.finish();
        }
    }

    private void runWave(Stage stage, List<Runnable> jobs) {
        if (Vanadium.config().enabled && Vanadium.config().parallelTracking) {
            this.scheduler.runFlat(stage, jobs);
            return;
        }

        for (Runnable job : jobs) {
            job.run();
        }
    }
}
