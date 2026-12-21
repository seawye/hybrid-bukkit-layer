// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import com.sun.management.GarbageCollectionNotificationInfo;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import org.openbukkit.abi.SoulCore;
import org.openbukkit.jvm.Native;

/**
 * Low-overhead GC pause telemetry ({@code jvm.gc-pause-threshold-ms}): listens to
 * {@link GarbageCollectorMXBean} notifications on the JVM's GC notification thread (never blocking
 * the server tick thread), keeps a bounded ring buffer for p50/p95/p99/max/frequency, and warns on
 * pauses at or above the configured threshold.
 */
final class GcTelemetry {
    private GcTelemetry() {}

    static final String PROPERTY = "openbukkit.jvm.gc-pause-threshold-ms";
    static final long DEFAULT_THRESHOLD_MS = 100L;
    static final int RING_CAPACITY = 256;

    private static final Object LOCK = new Object();
    private static final List<EmitterHandle> HANDLES = new ArrayList<>();
    private static volatile long thresholdMs = DEFAULT_THRESHOLD_MS;
    private static volatile boolean installed;
    private static Recorder recorder = new Recorder(RING_CAPACITY);

    private record EmitterHandle(NotificationEmitter emitter, NotificationListener listener) {}

    record Snapshot(
            long thresholdMs,
            long totalPauses,
            long slowPauses,
            long maxPauseMs,
            long p50Ms,
            long p95Ms,
            long p99Ms,
            double pausesPerMinute,
            String lastGcName,
            String lastGcCause,
            long lastDurationMs,
            long lastHeapBeforeBytes,
            long lastHeapAfterBytes,
            long lastTimestampMs) {}

    /** Bounded ring buffer of GC pause durations and timestamps (zero unbounded growth). */
    static final class Recorder {
        private final long[] durations;
        private final long[] timestamps;
        private int head;
        private int size;
        private long totalPauses;
        private long slowPauses;
        private long maxPauseMs;
        private String lastGcName = "";
        private String lastGcCause = "";
        private long lastDurationMs;
        private long lastHeapBefore;
        private long lastHeapAfter;
        private long lastTimestampMs;

        Recorder(int capacity) {
            this.durations = new long[capacity];
            this.timestamps = new long[capacity];
        }

        synchronized boolean record(
                long durationMs,
                String gcName,
                String gcCause,
                long heapBefore,
                long heapAfter,
                long timestampMs,
                long threshold) {
            long dur = Math.max(0L, durationMs);
            durations[head] = dur;
            timestamps[head] = timestampMs;
            head = (head + 1) % durations.length;
            if (size < durations.length) {
                size++;
            }
            totalPauses++;
            if (dur > maxPauseMs) {
                maxPauseMs = dur;
            }
            boolean slow = threshold > 0 && dur >= threshold;
            if (slow) {
                slowPauses++;
            }
            lastGcName = gcName == null ? "unknown" : gcName;
            lastGcCause = gcCause == null ? "unknown" : gcCause;
            lastDurationMs = dur;
            lastHeapBefore = Math.max(0L, heapBefore);
            lastHeapAfter = Math.max(0L, heapAfter);
            lastTimestampMs = timestampMs;
            return slow;
        }

        synchronized Snapshot snapshot(long threshold) {
            if (size == 0) {
                return new Snapshot(threshold, 0, 0, 0, 0, 0, 0, 0.0, "", "", 0, 0, 0, 0);
            }
            long[] sorted = new long[size];
            long minTs = Long.MAX_VALUE;
            long maxTs = Long.MIN_VALUE;
            for (int i = 0; i < size; i++) {
                sorted[i] = durations[i];
                long ts = timestamps[i];
                if (ts < minTs) {
                    minTs = ts;
                }
                if (ts > maxTs) {
                    maxTs = ts;
                }
            }
            Arrays.sort(sorted);
            double spanMin = Math.max((maxTs - minTs) / 60_000.0, 1.0 / 60.0);
            double freq = size / spanMin;
            return new Snapshot(
                    threshold,
                    totalPauses,
                    slowPauses,
                    maxPauseMs,
                    percentile(sorted, 0.50),
                    percentile(sorted, 0.95),
                    percentile(sorted, 0.99),
                    freq,
                    lastGcName,
                    lastGcCause,
                    lastDurationMs,
                    lastHeapBefore,
                    lastHeapAfter,
                    lastTimestampMs);
        }

        private static long percentile(long[] sorted, double p) {
            int idx = (int) Math.ceil(p * sorted.length) - 1;
            idx = Math.max(0, Math.min(idx, sorted.length - 1));
            return sorted[idx];
        }
    }

    /** Installs GC notification listeners when {@code openbukkit.jvm.gc-pause-threshold-ms > 0}. */
    static void install() {
        long parsed = parseThreshold(System.getProperty(PROPERTY));
        synchronized (LOCK) {
            uninstallLocked();
            thresholdMs = parsed;
            recorder = new Recorder(RING_CAPACITY);
            if (parsed <= 0) {
                installed = false;
                return;
            }
            for (GarbageCollectorMXBean bean : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (bean instanceof NotificationEmitter emitter) {
                    NotificationListener listener = GcTelemetry::onNotification;
                    emitter.addNotificationListener(listener, null, null);
                    HANDLES.add(new EmitterHandle(emitter, listener));
                }
            }
            installed = !HANDLES.isEmpty();
        }
    }

    /** Removes all registered GC listeners on layer unload. */
    static void uninstall() {
        synchronized (LOCK) {
            uninstallLocked();
            installed = false;
        }
    }

    private static void uninstallLocked() {
        for (EmitterHandle h : HANDLES) {
            try {
                h.emitter().removeNotificationListener(h.listener());
            } catch (Exception ignored) {
                // listener already gone
            }
        }
        HANDLES.clear();
    }

    static long parseThreshold(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_THRESHOLD_MS;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return DEFAULT_THRESHOLD_MS;
        }
    }

    static boolean isEnabled() {
        return installed && thresholdMs > 0;
    }

    static Snapshot snapshot() {
        return recorder.snapshot(thresholdMs);
    }

    /** One-line summary for {@link Diagnostics#memory()}, or {@code null} when telemetry is off. */
    static String summaryLine() {
        if (!isEnabled()) {
            return null;
        }
        Snapshot s = snapshot();
        return String.format(
                Locale.ROOT,
                "GC telemetry (threshold %d ms): pauses=%d (slow=%d, %.1f/min), p50=%d ms, p95=%d ms, p99=%d ms, max=%d ms",
                s.thresholdMs(),
                s.totalPauses(),
                s.slowPauses(),
                s.pausesPerMinute(),
                s.p50Ms(),
                s.p95Ms(),
                s.p99Ms(),
                s.maxPauseMs());
    }

    private static void onNotification(Notification notification, Object handback) {
        if (!GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION.equals(notification.getType())) {
            return;
        }
        long threshold = thresholdMs;
        if (threshold <= 0 || !(notification.getUserData() instanceof CompositeData cd)) {
            return;
        }
        GarbageCollectionNotificationInfo info = GarbageCollectionNotificationInfo.from(cd);
        var gc = info.getGcInfo();
        long durationMs = gc.getDuration();
        long heapBefore = sumHeapUsed(gc.getMemoryUsageBeforeGc());
        long heapAfter = sumHeapUsed(gc.getMemoryUsageAfterGc());
        long now = notification.getTimeStamp() > 0 ? notification.getTimeStamp() : System.currentTimeMillis();
        boolean slow = recorder.record(
                durationMs, info.getGcName(), info.getGcCause(), heapBefore, heapAfter, now, threshold);
        if (slow) {
            Snapshot s = recorder.snapshot(threshold);
            Native.log(
                    SoulCore.log_level.WARN,
                    String.format(
                            Locale.ROOT,
                            "GC pause %d ms (%s, cause=%s): heap %.1f -> %.1f MiB (ts=%d, pauses=%d, %.1f/min, p50=%d, p95=%d, p99=%d, max=%d ms)",
                            durationMs,
                            s.lastGcName(),
                            s.lastGcCause(),
                            heapBefore / 1048576.0,
                            heapAfter / 1048576.0,
                            now,
                            s.totalPauses(),
                            s.pausesPerMinute(),
                            s.p50Ms(),
                            s.p95Ms(),
                            s.p99Ms(),
                            s.maxPauseMs()));
        }
    }

    private static long sumHeapUsed(Map<String, MemoryUsage> pools) {
        if (pools == null) {
            return 0L;
        }
        long total = 0L;
        for (Map.Entry<String, MemoryUsage> entry : pools.entrySet()) {
            String name = entry.getKey();
            if (name != null
                    && (name.contains("Eden")
                            || name.contains("Survivor")
                            || name.contains("Old")
                            || name.contains("Tenured")
                            || name.contains("Heap")
                            || name.contains("ZHeap"))) {
                MemoryUsage usage = entry.getValue();
                if (usage != null && usage.getUsed() > 0) {
                    total += usage.getUsed();
                }
            }
        }
        return total;
    }
}
