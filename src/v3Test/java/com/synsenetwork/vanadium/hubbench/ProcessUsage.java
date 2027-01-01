package com.synsenetwork.vanadium.hubbench;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.sun.management.OperatingSystemMXBean;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.SharedConstants;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * What the process has used up to one moment, in nanoseconds and collections.
 *
 * @param cpu     of the whole process, which includes the threads of the JVM itself
 * @param threads CPU time by what the threads are for
 * @param pauses  by garbage collector bean, how many collections or pauses it counts
 */
record ProcessUsage(long cpu, Map<String, Long> threads, Map<String, Long> pauses) {
    static final String PLAYERS_THREAD = "Hub bench players";

    private static final Path CPU_INFO = Path.of("/proc/cpuinfo");
    private static final String MODEL = "model name";
    private static final long MEBIBYTE = 1 << 20;

    /** Those that are loaded are in the result with their versions. */
    private static final List<String> MODS = List.of("vanadium", "lithium", "c2me", "fabric-api", "fabricloader");

    static ProcessUsage now() {
        ThreadMXBean bean = ManagementFactory.getThreadMXBean();
        Map<String, Long> threads = new TreeMap<>();
        for (ThreadInfo thread : bean.getThreadInfo(bean.getAllThreadIds())) {
            // Either is missing if the thread has ended meanwhile.
            long cpu = thread == null ? -1 : bean.getThreadCpuTime(thread.getThreadId());
            if (cpu >= 0) {
                threads.merge(role(thread.getThreadName()), cpu, Long::sum);
            }
        }

        Map<String, Long> pauses = new TreeMap<>();
        for (GarbageCollectorMXBean collector : ManagementFactory.getGarbageCollectorMXBeans()) {
            pauses.put(collector.getName(), collector.getCollectionCount());
        }
        return new ProcessUsage(system().getProcessCpuTime(), threads, pauses);
    }

    private static OperatingSystemMXBean system() {
        return ManagementFactory.getPlatformMXBean(OperatingSystemMXBean.class);
    }

    private static String role(String thread) {
        if (thread.startsWith("Vanadium-Turn-") && !thread.endsWith("Watchdog")) {
            return "turnWorkers";
        }
        if (thread.startsWith("Vanadium-Worker-")) {
            return "waveWorkers";
        }
        if (thread.startsWith("c2me-")) {
            return "c2me";
        }
        if (thread.equals("Server thread")) {
            return "serverThread";
        }
        if (thread.startsWith("Netty")) {
            return "serverNetwork";
        }
        if (thread.startsWith("Worker-")) {
            return "minecraftBackground";
        }
        return thread.startsWith("Test client ") || thread.equals(PLAYERS_THREAD) ? "testClients" : "others";
    }

    /** What was used since an earlier moment. */
    JsonObject since(ProcessUsage before) {
        JsonObject cpuMillis = new JsonObject();
        cpuMillis.addProperty("process", Distribution.roundedMillis(this.cpu - before.cpu));
        // A thread that has ended takes its time with it.
        this.threads.forEach((role, cpu) -> cpuMillis.addProperty(role,
                Distribution.roundedMillis(Math.max(0, cpu - before.threads.getOrDefault(role, 0L)))));

        JsonObject collections = new JsonObject();
        this.pauses.forEach((collector, count) ->
                collections.addProperty(collector, count - before.pauses.getOrDefault(collector, 0L)));

        JsonObject json = new JsonObject();
        json.add("cpuMs", cpuMillis);
        json.add("collections", collections);
        json.addProperty("heapUsedMiB", ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed() / MEBIBYTE);
        return json;
    }

    /** The machine, the JVM and the versions. */
    static JsonObject environment() {
        Runtime runtime = Runtime.getRuntime();
        JsonObject json = new JsonObject();
        json.addProperty("cpu", cpuModel());
        json.addProperty("architecture", System.getProperty("os.arch"));
        json.addProperty("os", System.getProperty("os.name") + " " + System.getProperty("os.version"));
        json.addProperty("memoryMiB", system().getTotalMemorySize() / MEBIBYTE);
        json.addProperty("availableProcessors", runtime.availableProcessors());
        json.addProperty("maxHeapMiB", runtime.maxMemory() / MEBIBYTE);
        json.addProperty("java", Runtime.version().toString());
        JsonArray flags = new JsonArray();
        for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
            if (argument.startsWith("-X")) {
                flags.add(argument);
            }
        }
        json.add("jvmFlags", flags);

        json.addProperty("minecraft", SharedConstants.getCurrentVersion().name());
        for (String mod : MODS) {
            FabricLoader.getInstance().getModContainer(mod).ifPresent(container ->
                    json.addProperty(mod, container.getMetadata().getVersion().getFriendlyString()));
        }
        return json;
    }

    /** As Linux names it. */
    private static String cpuModel() {
        if (!Files.isReadable(CPU_INFO)) {
            return "unknown";
        }

        try (Stream<String> lines = Files.lines(CPU_INFO)) {
            return lines.filter(line -> line.startsWith(MODEL)).findFirst()
                    .map(line -> line.substring(line.indexOf(':') + 1).strip()).orElse("unknown");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
