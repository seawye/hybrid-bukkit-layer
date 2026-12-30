// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.lang.reflect.Proxy;
import java.util.Map;
import org.bukkit.plugin.Plugin;

/** The scheduler's warning windows without a native host or wall-clock sleeps. */
public final class SlowTasksTest {
    private SlowTasksTest() {}

    private static Object field(String name) throws ReflectiveOperationException {
        var f = VScheduler.SlowTasks.class.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(null);
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        Plugin plugin = (Plugin) Proxy.newProxyInstance(
                Plugin.class.getClassLoader(), new Class<?>[] {Plugin.class}, (proxy, method, parameters) -> {
                    if (method.getName().equals("getName")) return "TimingTest";
                    throw new AssertionError(method);
                });
        var task = new VScheduler.Task(plugin, () -> {}, true, true);
        if (args.length > 0 && args[0].equals("bench")) {
            measure(task);
            VScheduler.SlowTasks.note(task, 50);
            measure(task);
            return;
        }
        Map<?, ?> windows = (Map<?, ?>) field("SEEN");
        VScheduler.SlowTasks.note(null, 49); // no plugin lookup for a fast callback
        if (!windows.isEmpty()) throw new AssertionError("Fast callback started a window");
        VScheduler.SlowTasks.note(task, 50);
        long deadline = (long) field("nextReport");
        if (deadline == Long.MAX_VALUE || windows.size() != 1) throw new AssertionError("Missing first window");
        VScheduler.SlowTasks.note(null, 0);
        VScheduler.SlowTasks.note(task, 51);
        VScheduler.SlowTasks.report(false);
        if ((long) field("nextReport") != deadline) throw new AssertionError("Window moved");
        VScheduler.SlowTasks.report(true);
        if (!windows.isEmpty() || (long) field("nextReport") != Long.MAX_VALUE) {
            throw new AssertionError("Shutdown did not reset the warning deadline");
        }
        VScheduler.SlowTasks.note(null, 0);
    }

    private static void measure(VScheduler.Task task) {
        long[] times = new long[11];
        for (int i = 0; i < times.length; i++) {
            long start = System.nanoTime();
            for (int j = 0; j < 500_000; j++) VScheduler.SlowTasks.note(task, 1);
            times[i] = System.nanoTime() - start;
        }
        java.util.Arrays.sort(times);
        System.out.println(times[times.length / 2] / 500_000.0 + " ns/callback");
    }
}
