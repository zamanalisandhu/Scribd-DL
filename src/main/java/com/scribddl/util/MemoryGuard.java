package com.scribddl.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reads the container's memory use (Linux cgroup v2 or v1) so a Chrome render can be stopped before the
 * whole container goes over its limit. On a small host (Render free, 512 MB) going over the limit makes
 * the host restart the server; stopping only Chrome lets that chunk be printed again in smaller pieces.
 * Where no cgroup limit exists (Windows, or no limit set) every check is a no-op.
 */
public final class MemoryGuard {

    private static final Path CGROUP_ROOT = Path.of("/sys/fs/cgroup");

    private static final AtomicLong peakUsedBytes = new AtomicLong();
    private static final AtomicLong peakChromeBytes = new AtomicLong();
    private static final AtomicInteger chromeStops = new AtomicInteger();
    private static volatile String lastStop = "none";

    private MemoryGuard() {}

    /** Memory in use (without reclaimable file cache) and the limit, in bytes; null when there is no limit. */
    public static long[] usedAndLimit() {
        return usedAndLimit(CGROUP_ROOT);
    }

    static long[] usedAndLimit(Path root) {
        // Counted: memory the kernel cannot free (process data, shared memory, kernel memory).
        // Not counted: file cache, including Chrome's own program files; the kernel drops that cache
        // before it would kill anything, so counting it stopped Chrome far too early.
        Long limit = readLong(root.resolve("memory.max"));           // cgroup v2
        Long current = readLong(root.resolve("memory.current"));
        Map<String, Long> stat = readStat(root.resolve("memory.stat"));
        long used;
        if (limit != null && current != null) {
            if (stat.containsKey("anon")) {
                long kernel = stat.containsKey("kernel") ? stat.get("kernel")
                        : stat.getOrDefault("slab_unreclaimable", 0L) + stat.getOrDefault("kernel_stack", 0L)
                          + stat.getOrDefault("pagetables", 0L);
                used = stat.get("anon") + stat.getOrDefault("shmem", 0L) + kernel;
            } else {
                used = current - stat.getOrDefault("active_file", 0L) - stat.getOrDefault("inactive_file", 0L);
            }
        } else {                                                     // cgroup v1
            Path v1 = root.resolve("memory");
            limit = readLong(v1.resolve("memory.limit_in_bytes"));
            current = readLong(v1.resolve("memory.usage_in_bytes"));
            stat = readStat(v1.resolve("memory.stat"));
            if (limit == null || current == null) return null;
            if (stat.containsKey("total_rss")) {
                used = stat.get("total_rss") + stat.getOrDefault("total_shmem", 0L);
            } else {
                used = current - stat.getOrDefault("total_active_file", 0L) - stat.getOrDefault("total_inactive_file", 0L);
            }
        }
        if (limit <= 0 || limit > (1L << 50)) return null;
        return new long[]{Math.max(0, Math.min(used, current)), limit};
    }

    /** Stop Chrome once the container is this close to its limit. */
    public static long safetyMarginBytes(long limit) {
        return Math.max(64L * 1024 * 1024, limit / 8); // 512 MB -> 64 MB (room for Chrome's code pages)
    }

    /** Memory of a process and all of its children (Linux, PSS), in bytes; 0 when unknown. */
    public static long treeRssBytes(ProcessHandle root) {
        long total = rssBytes(root.pid());
        for (ProcessHandle child : (Iterable<ProcessHandle>) root.descendants()::iterator) {
            total += rssBytes(child.pid());
        }
        return total;
    }

    /** Proportional memory (PSS: shared pages split between the processes sharing them), else RSS. */
    private static long rssBytes(long pid) {
        try {
            for (String line : Files.readAllLines(Path.of("/proc", String.valueOf(pid), "smaps_rollup"), StandardCharsets.UTF_8)) {
                if (line.startsWith("Pss:")) return Long.parseLong(line.replaceAll("[^0-9]", "")) * 1024;
            }
        } catch (Exception ignored) {}
        try {
            for (String line : Files.readAllLines(Path.of("/proc", String.valueOf(pid), "status"), StandardCharsets.UTF_8)) {
                if (line.startsWith("VmRSS:")) return Long.parseLong(line.replaceAll("[^0-9]", "")) * 1024;
            }
        } catch (Exception ignored) {}
        return 0;
    }

    /** Kills Chrome and every process it started (child processes outlive a plain destroy). */
    public static void killTree(Process process) {
        process.toHandle().descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    public static void recordSample(long used, long chromeBytes) {
        peakUsedBytes.accumulateAndGet(used, Math::max);
        peakChromeBytes.accumulateAndGet(chromeBytes, Math::max);
    }

    public static void recordStop(String what) {
        chromeStops.incrementAndGet();
        lastStop = what;
    }

    /** Numbers for /api/health, in MB. */
    public static Map<String, Object> report() {
        Map<String, Object> m = new LinkedHashMap<>();
        long[] ul = usedAndLimit();
        Runtime rt = Runtime.getRuntime();
        m.put("limit_mb", ul == null ? null : ul[1] >> 20);
        m.put("used_now_mb", ul == null ? null : ul[0] >> 20);
        m.put("peak_used_mb", peakUsedBytes.get() >> 20);
        m.put("peak_chrome_mb", peakChromeBytes.get() >> 20);
        m.put("java_heap_max_mb", rt.maxMemory() >> 20);
        m.put("java_heap_used_mb", (rt.totalMemory() - rt.freeMemory()) >> 20);
        m.put("chrome_stopped_for_memory", chromeStops.get());
        m.put("last_chrome_stop", lastStop);
        return m;
    }

    private static Long readLong(Path p) {
        try {
            String s = Files.readString(p, StandardCharsets.UTF_8).trim();
            if (s.isEmpty() || s.equals("max")) return s.equals("max") ? -1L : null;
            return Long.parseLong(s);
        } catch (IOException | NumberFormatException e) {
            return null;
        }
    }

    private static Map<String, Long> readStat(Path stat) {
        Map<String, Long> m = new java.util.HashMap<>();
        try {
            for (String line : Files.readAllLines(stat, StandardCharsets.UTF_8)) {
                int sp = line.indexOf(' ');
                if (sp <= 0) continue;
                try { m.put(line.substring(0, sp), Long.parseLong(line.substring(sp + 1).trim())); }
                catch (NumberFormatException ignored) {}
            }
        } catch (IOException ignored) {}
        return m;
    }
}
