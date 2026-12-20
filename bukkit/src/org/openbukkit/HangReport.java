// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.Arena;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.lang.management.LockInfo;
import java.lang.management.ManagementFactory;
import java.lang.management.MonitorInfo;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import org.openbukkit.abi.SoulCore;
import org.openbukkit.abi.SoulHosting;
import org.openbukkit.jvm.Native;

/**
 * The layer's hang report ({@code hosting.set_hang_report}): when the server stops responding,
 * its watchdog logs the Java threads, deadlocked ones first with the locks they wait for and
 * hold. The JVM ships no {@code jcmd} next to the server, so this is the way to see where Java
 * code hangs. Runs on a thread of the host's own; it calls no host function.
 */
final class HangReport {
    private HangReport() {}

    /** Most bytes handed to the sink in one call. */
    private static final int CHUNK = 64 * 1024;

    /** Calls the host's {@code ByteSinkFn} at an address. */
    private static final MethodHandle SINK_WRITE = Linker.nativeLinker().downcallHandle(SoulCore.BYTE_SINK_WRITE);

    /** Registers the report; servers without hosting 1.2 go without it. */
    static void register() {
        if (SoulHosting.hostMinor() < 2) {
            return;
        }
        MemorySegment spec = Native.scratch().alloc(SoulHosting.HangReport.SIZE);
        spec.set(JAVA_INT, SoulHosting.HangReport.size, (int) SoulHosting.HangReport.SIZE);
        spec.set(
                ADDRESS,
                SoulHosting.HangReport.write,
                Native.upcall(HangReport.class, "write", SoulHosting.Fn.HangReportFn));
        spec.set(ADDRESS, SoulHosting.HangReport.drop, MemorySegment.NULL);
        spec.set(ADDRESS, SoulHosting.HangReport.user, MemorySegment.NULL);
        int status = SoulHosting.set_hang_report(Native.plugin, spec);
        if (status != SoulCore.status.OK) {
            Native.log(SoulCore.log_level.WARN, "The Java thread dump on hangs is off (status " + status + ")");
        }
    }

    /** The upcall: streams thread stacks first (non-blocking) and deadlock info second into the host's sink. */
    private static void write(MemorySegment user, MemorySegment sink) {
        MemorySegment rec = sink.reinterpret(SoulCore.ByteSink.SIZE);
        MemorySegment state = rec.get(ADDRESS, SoulCore.ByteSink.state);
        MemorySegment fn = rec.get(ADDRESS, SoulCore.ByteSink.write);
        try (Arena arena = Arena.ofConfined()) {
            writeChunked(arena, fn, state, dumpStacks());
            writeChunked(arena, fn, state, dumpDeadlocks());
        } catch (Throwable t) {
            // Nothing to report to: the host logs what arrived.
        }
    }

    private static void writeChunked(Arena arena, MemorySegment fn, MemorySegment state, String text)
            throws Throwable {
        if (text == null || text.isEmpty()) {
            return;
        }
        byte[] bytes = text.getBytes(StandardCharsets.UTF_8);
        MemorySegment data = arena.allocate(Math.max(1, Math.min(bytes.length, CHUNK)));
        MemorySegment view = arena.allocate(SoulCore.Bytes.LAYOUT);
        for (int at = 0; at < bytes.length; at += CHUNK) {
            int len = Math.min(CHUNK, bytes.length - at);
            MemorySegment.copy(bytes, at, data, JAVA_BYTE, 0, len);
            view.set(ADDRESS, SoulCore.Bytes.ptr, data);
            view.set(JAVA_LONG, SoulCore.Bytes.len, len);
            SINK_WRITE.invokeExact(fn, state, view);
        }
    }

    /**
     * All Java thread stacks ({@code Thread.getAllStackTraces}), with {@code Server thread}
     * first so the watchdog always receives the blocking stack even if deadlock analysis stalls.
     */
    private static String dumpStacks() {
        try {
            StringBuilder out = new StringBuilder();
            List<Map.Entry<Thread, StackTraceElement[]>> all =
                    new ArrayList<>(Thread.getAllStackTraces().entrySet());
            all.sort(Comparator.comparingInt((Map.Entry<Thread, StackTraceElement[]> e) -> {
                        String n = e.getKey().getName();
                        if ("Server thread".equals(n)) return 0;
                        if (n.startsWith("World ") || n.startsWith("hybrid-net")) return 1;
                        return e.getKey().isDaemon() ? 3 : 2;
                    })
                    .thenComparing(e -> e.getKey().getName()));
            out.append("Java threads (").append(all.size()).append("):\n");
            for (Map.Entry<Thread, StackTraceElement[]> e : all) {
                Thread t = e.getKey();
                out.append('"')
                        .append(t.getName())
                        .append("\" #")
                        .append(t.threadId())
                        .append(t.isDaemon() ? " daemon " : " ")
                        .append(t.getState())
                        .append('\n');
                for (StackTraceElement frame : e.getValue()) {
                    out.append("    at ").append(frame).append('\n');
                }
            }
            return out.toString();
        } catch (Throwable t) {
            return "The Java thread dump failed: " + t + "\n";
        }
    }

    /** Deadlock report ({@code ThreadMXBean.findDeadlockedThreads}), written after stacks. */
    private static String dumpDeadlocks() {
        try {
            ThreadMXBean threads = ManagementFactory.getThreadMXBean();
            StringBuilder out = new StringBuilder();
            long[] deadlocked = threads.isSynchronizerUsageSupported()
                    ? threads.findDeadlockedThreads()
                    : threads.findMonitorDeadlockedThreads();
            if (deadlocked != null && deadlocked.length > 0) {
                out.append("Deadlocked Java threads:\n");
                for (ThreadInfo info : threads.getThreadInfo(deadlocked, true, true)) {
                    if (info != null) {
                        deadlockedThread(out, info);
                    }
                }
            } else {
                out.append("No deadlocked Java threads.\n");
            }
            return out.toString();
        } catch (Throwable t) {
            return "Deadlock check failed: " + t + "\n";
        }
    }

    /** Full dump for tests and diagnostics. */
    static String dump() {
        return dumpDeadlocks() + dumpStacks();
    }

    private static void deadlockedThread(StringBuilder out, ThreadInfo info) {
        out.append('"')
                .append(info.getThreadName())
                .append("\" #")
                .append(info.getThreadId())
                .append(' ')
                .append(info.getThreadState());
        if (info.getLockName() != null) {
            out.append(" waiting for ").append(info.getLockName());
        }
        if (info.getLockOwnerName() != null) {
            out.append(" held by \"").append(info.getLockOwnerName()).append('"');
        }
        out.append('\n');
        StackTraceElement[] stack = info.getStackTrace();
        MonitorInfo[] monitors = info.getLockedMonitors();
        for (int i = 0; i < stack.length; i++) {
            out.append("    at ").append(stack[i]).append('\n');
            for (MonitorInfo m : monitors) {
                if (m.getLockedStackDepth() == i) {
                    out.append("      locked ").append(m).append('\n');
                }
            }
        }
        for (LockInfo l : info.getLockedSynchronizers()) {
            out.append("    holds ").append(l).append('\n');
        }
    }
}
