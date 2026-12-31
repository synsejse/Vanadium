package com.synsenetwork.vanadium.integration;

import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.apache.logging.log4j.core.LogEvent;
import org.apache.logging.log4j.core.LoggerContext;
import org.apache.logging.log4j.core.appender.AbstractAppender;
import org.apache.logging.log4j.core.config.Property;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static com.synsenetwork.vanadium.live.Checks.check;

/**
 * Records the messages that are logged while it is open, under the label that the given function has for each; null
 * skips a message. Marks are logged through the same configuration and keep their place among them, so that an event
 * which is logged late on another thread still lands before the mark that follows it.
 */
final class LogCapture extends AbstractAppender implements AutoCloseable {
    /** What the label of a mark begins with; its name follows. */
    static final String MARK = "VANADIUM_LOG_MARK ";
    private static final Logger LOGGER = LogManager.getLogger("VanadiumLogCapture");
    private static final long MARK_SECONDS = 5;

    private final LoggerContext context = (LoggerContext) LogManager.getContext(false);
    private final Function<String, @Nullable String> labels;

    /** The labels, and the marks between them. */
    private final Queue<String> seen = new ConcurrentLinkedQueue<>();

    LogCapture(Function<String, @Nullable String> labels) {
        super("VanadiumLogCapture", null, null, true, Property.EMPTY_ARRAY);
        this.labels = labels;
        this.start();
        this.context.getConfiguration().getRootLogger().addAppender(this, null, null);
        this.context.updateLoggers();
    }

    void mark(String name) {
        LOGGER.info("{}{}", MARK, name);
    }

    boolean isMarked(String name) {
        return this.seen.contains(MARK + name);
    }

    /** Waits for the mark and returns the labels before it, earlier marks included. */
    List<String> until(String name) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MARK_SECONDS);
        while (!this.isMarked(name)) {
            check(System.nanoTime() < deadline, "log mark '" + name + "' never arrived");
            Thread.onSpinWait();
        }

        List<String> before = new ArrayList<>();
        for (String label : this.seen) {
            if (label.equals(MARK + name)) {
                break;
            }

            before.add(label);
        }
        return before;
    }

    @Override
    public void append(LogEvent event) {
        String message = event.getMessage().getFormattedMessage();
        String label = message.startsWith(MARK) ? message : this.labels.apply(message);
        if (label != null) {
            this.seen.add(label);
        }
    }

    @Override
    public void close() {
        this.context.getConfiguration().getRootLogger().removeAppender(this.getName());
        this.context.updateLoggers();
        this.stop();
    }
}
