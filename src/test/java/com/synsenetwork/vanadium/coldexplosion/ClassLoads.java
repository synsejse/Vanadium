package com.synsenetwork.vanadium.coldexplosion;

import com.synsenetwork.vanadium.live.UptimeClock;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongList;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Classes the JVM loaded, from {@code -Xlog:class+load=info:file=...:uptimenanos} (lines
 * {@code [<uptime>ns] <class> source: ...}), on the uptime clock of {@link UptimeClock}. Other lines are ignored.
 */
final class ClassLoads {
    private static final Pattern LINE = Pattern.compile("^\\[(\\d+)ns] (\\S+)");

    private final LongList uptimes = new LongArrayList();
    private final List<String> names = new ArrayList<>();

    private ClassLoads() {
    }

    static ClassLoads parse(List<String> lines) {
        ClassLoads loads = new ClassLoads();
        for (String line : lines) {
            Matcher matcher = LINE.matcher(line);
            if (matcher.find()) {
                loads.uptimes.add(Long.parseLong(matcher.group(1)));
                loads.names.add(matcher.group(2));
            }
        }
        return loads;
    }

    int size() {
        return this.names.size();
    }

    long uptime(int index) {
        return this.uptimes.getLong(index);
    }

    String name(int index) {
        return this.names.get(index);
    }

    /** Indices of classes loaded after {@code from} and up to {@code to}. */
    List<Integer> between(long from, long to) {
        List<Integer> indices = new ArrayList<>();
        for (int i = 0; i < this.size(); i++) {
            if (this.uptime(i) > from && this.uptime(i) <= to) {
                indices.add(i);
            }
        }
        return indices;
    }

    /** When the class was first loaded, or null if it never was. */
    @Nullable Long firstLoad(String name) {
        int index = this.names.indexOf(name);
        return index < 0 ? null : this.uptime(index);
    }
}
