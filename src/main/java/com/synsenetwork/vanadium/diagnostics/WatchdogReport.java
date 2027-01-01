package com.synsenetwork.vanadium.diagnostics;

import com.synsenetwork.vanadium.VanadiumServer;
import com.synsenetwork.vanadium.tick.Stage;
import com.synsenetwork.vanadium.tick.TickScheduler;
import com.synsenetwork.vanadium.tick.TickThread;
import net.minecraft.CrashReport;
import net.minecraft.CrashReportCategory;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Vanadium's section of the crash report vanilla's server watchdog writes for a hung tick, as C2ME adds its own: the
 * wave in progress and what each worker runs. It is built only when the watchdog fires, on its thread, from state the
 * tick keeps anyway, and takes no lock or monitor a hung tick may hold.
 */
public final class WatchdogReport {
    /** Frames per busy worker; vanilla's thread dump stops at 8, too few to reach the task a worker runs. */
    private static final int MAX_FRAMES = 32;

    private static final String TICK_PACKAGE = TickThread.class.getPackageName() + ".";

    private WatchdogReport() {
    }

    public static void addTo(CrashReport report) {
        CrashReportCategory category = report.addCategory("Vanadium");
        try {
            VanadiumServer vanadium = Objects.requireNonNull(VanadiumServer.instance(), "no server runs");
            details(vanadium.scheduler(), Thread.getAllStackTraces()).forEach(category::setDetail);
        } catch (Throwable failure) {
            // The report is the server's last word on the hang: keep it, with this section's failure in it.
            category.setDetailError("Failed to describe the tick", failure);
        }
    }

    /**
     * The section's details, from the {@code scheduler} and the threads' {@code stacks}. A seam so that tests render it
     * from a stalled wave without a server.
     */
    static Map<String, String> details(TickScheduler scheduler, Map<Thread, StackTraceElement[]> stacks) {
        WaveDiagnostics diagnostics = scheduler.diagnostics();
        WaveDiagnostics.Watch watch = diagnostics != null ? diagnostics.watched() : null;

        List<Thread> threads = new ArrayList<>(stacks.keySet());
        threads.sort(Comparator.comparingLong(Thread::threadId));
        StringBuilder busy = new StringBuilder();
        List<String> idle = new ArrayList<>();
        for (Thread thread : threads) {
            if (!(thread instanceof TickThread)) {
                continue;
            }

            StackTraceElement[] frames = stacks.get(thread);
            if (isBetweenWaves(frames)) {
                idle.add(thread.getName());
                continue;
            }

            busy.append("\n").append(thread.getName()).append(" [").append(thread.getState()).append("] ");
            if (watch != null) {
                busy.append(watch.activity(thread));
            }
            for (int i = 0; i < Math.min(MAX_FRAMES, frames.length); i++) {
                busy.append("\n\t\tat ").append(frames[i]);
            }
        }

        Map<String, String> details = new LinkedHashMap<>();
        details.put("Scheduler", scheduler.workerCount() + " workers + server thread, isolation "
                + scheduler.isolation() + " chunks");
        details.put("Wave", describeWave(watch, scheduler.currentStage()));
        // The pool sees a flat wave's tasks, but only the participants' loops of a region wave.
        details.put("Latest parallel wave",
                scheduler.latestWaveProgress() + " (a region wave's tasks are its participants)");
        details.put("Busy workers", busy.isEmpty() ? "none" : busy.toString());
        details.put("Idle workers", idle.isEmpty() ? "none" : String.join(", ", idle));
        return details;
    }

    /** A worker between waves spins, parks or claims in the pool: no frame outside the JDK and the pool's package. */
    private static boolean isBetweenWaves(StackTraceElement[] frames) {
        for (StackTraceElement frame : frames) {
            String name = frame.getClassName();
            if (!name.startsWith("java.") && !name.startsWith("jdk.") && !name.startsWith(TICK_PACKAGE)) {
                return false;
            }
        }
        return true;
    }

    private static String describeWave(WaveDiagnostics.@Nullable Watch watch, @Nullable Stage stage) {
        if (watch != null) {
            return watch.summary();
        }
        if (stage != null) {
            return "stage=" + stage + " (the stage last begun; slowWaveMillis above 0 adds its wave's progress)";
        }
        return "no stage begun yet";
    }
}
