package com.synsenetwork.vanadium.stage;

import net.minecraft.CrashReport;
import net.minecraft.ReportedException;
import net.minecraft.world.level.Level;

/** What to throw when something in a level fails: vanilla's crash report, which names the level. */
public final class LevelCrash {
    private LevelCrash() {
    }

    /** Any thread. */
    public static ReportedException of(Level level, Throwable failure) {
        // A wave wraps what its tasks throw, and the server writes the innermost report.
        Throwable reported = failure;
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ReportedException) {
                reported = cause;
            }
        }

        CrashReport report = CrashReport.forThrowable(reported, "Exception ticking world");
        level.fillReportDetails(report);
        return new ReportedException(report);
    }
}
