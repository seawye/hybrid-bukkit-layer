// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * Bukkit's scheduler on Hybrid's: synchronous tasks are host tasks of the exclusive owner (the
 * server thread between ticks, which may use every world: Bukkit's "main thread"), asynchronous
 * ones run on a JVM pool.
 */
public abstract class VScheduler extends org.bukkit.craftbukkit.scheduler.CraftScheduler {
    /** The world index that stands for the global owner in {@link #sync}. */
    static final int GLOBAL = -1;

    private static final MemorySegment RUN = Native.upcall(VScheduler.class, "run", SoulScheduler.Fn.TaskFn);
    private static final AtomicInteger IDS = new AtomicInteger();
    static final Map<Integer, Task> TASKS = new ConcurrentHashMap<>();
    private final ExecutorService async = Executors.newCachedThreadPool(AsyncThread::new);
    private final ScheduledExecutorService asyncTimer = AsyncTimers.create("Open Bukkit Layer async timer");

    /** A thread of the layer's async tasks: it may wait for a world's owner ({@link #onWorldAndWait}). */
    static final class AsyncThread extends Thread {
        AsyncThread(Runnable r) {
            super(r, "Open Bukkit Layer async");
            setDaemon(true);
        }
    }

    /**
     * Runs {@code body} on a world's owner in its next tick and waits for its result: reads that
     * Paper allows from async tasks (an entity's persistent data). Only from an {@link AsyncThread}.
     */
    <T> T onWorldAndWait(int world, java.util.function.Supplier<T> body) {
        java.util.concurrent.CompletableFuture<T> result = new java.util.concurrent.CompletableFuture<>();
        var claimed = new java.util.concurrent.atomic.AtomicBoolean();
        Task task = sync(
                null,
                () -> {
                    if (!claimed.compareAndSet(false, true)) return;
                    try {
                        result.complete(body.get());
                    } catch (RuntimeException | Error e) {
                        result.completeExceptionally(e);
                    }
                },
                0,
                0,
                world);
        try {
            return result.get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.TimeoutException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (claimed.compareAndSet(false, true)) {
                task.cancel();
                throw new IllegalStateException("World call cancelled before execution", e);
            }
            // Once the owner has started, only its actual result can settle a write.
        } catch (java.util.concurrent.ExecutionException e) {
            throw Native.rethrow(e.getCause());
        }
        try {
            return result.join();
        } catch (java.util.concurrent.CompletionException e) {
            throw Native.rethrow(e.getCause());
        }
    }

    /** A scheduled task. */
    static final class Task implements BukkitTask {
        final int id;
        final Plugin plugin;
        final Runnable body;
        final Consumer<? super BukkitTask> consumer;
        final boolean sync;
        final boolean repeating;
        long nativeId;
        volatile ScheduledFuture<?> future;
        volatile boolean cancelled;
        volatile boolean running;

        Task(Plugin plugin, Runnable body, boolean sync, boolean repeating) {
            this.id = IDS.incrementAndGet();
            this.plugin = plugin;
            this.body = body;
            this.consumer = null;
            this.sync = sync;
            this.repeating = repeating;
        }

        Task(Plugin plugin, Consumer<? super BukkitTask> consumer, boolean sync, boolean repeating) {
            this.id = IDS.incrementAndGet();
            this.plugin = plugin;
            this.body = null;
            this.consumer = consumer;
            this.sync = sync;
            this.repeating = repeating;
        }

        void invoke() {
            try {
                running = true;
                if (consumer != null) {
                    consumer.accept(this);
                } else {
                    body.run();
                }
            } catch (Throwable t) {
                RepeatedErrors.log(
                        SoulCore.log_level.WARN,
                        "Task #" + id + " of " + (plugin == null ? "the layer" : plugin.getName()) + " threw",
                        t);
            } finally {
                running = false;
            }
        }

        @Override
        public int getTaskId() {
            return id;
        }

        @Override
        public Plugin getOwner() {
            return plugin;
        }

        @Override
        public boolean isSync() {
            return sync;
        }

        @Override
        public boolean isCancelled() {
            return cancelled;
        }

        @Override
        public void cancel() {
            cancelled = true;
            TASKS.remove(id);
            if (sync) {
                SoulScheduler.cancel(Native.plugin, nativeId);
            } else {
                ScheduledFuture<?> f = future;
                if (f != null) {
                    f.cancel(false);
                }
            }
        }
    }

    /**
     * Synchronous tasks of at least {@link #SLOW_MS} per plugin: the first is logged at once with
     * its class, the further ones within {@link #WINDOW_MS} as one line when that ends (#763).
     */
    static final class SlowTasks {
        static final long SLOW_MS = 50;
        static final long WINDOW_MS = 30_000;
        private static final Map<String, SlowTasks> SEEN = new java.util.HashMap<>();
        /** Earliest window end among entries in {@link #SEEN}, or 0 when empty (lock-free fast path). */
        private static volatile long nextReportAt;
        private final long since = System.currentTimeMillis();
        private int count;
        private long longest;
        private long total;
        private String longestTask = "";

        static void note(Task task, long took) {
            if (took < SLOW_MS) {
                long next = nextReportAt;
                if (next == 0 || System.currentTimeMillis() < next) {
                    return;
                }
                report(false);
                return;
            }
            String plugin = task.plugin.getName();
            synchronized (SEEN) {
                if (!SEEN.isEmpty() && System.currentTimeMillis() >= nextReportAt) {
                    report(false);
                }
                SlowTasks seen = SEEN.get(plugin);
                if (seen == null) {
                    SlowTasks entry = new SlowTasks();
                    SEEN.put(plugin, entry);
                    long due = entry.since + WINDOW_MS;
                    if (nextReportAt == 0 || due < nextReportAt) {
                        nextReportAt = due;
                    }
                    Native.log(
                            SoulCore.log_level.WARN,
                            "Task of " + plugin + " (" + name(task) + ") ran " + took
                                    + " ms on the server thread; further slow ones within " + WINDOW_MS / 1000
                                    + " s are counted");
                    return;
                }
                if (took >= 1_000) {
                    Native.log(
                            SoulCore.log_level.WARN,
                            "Severe slow task of " + plugin + " (" + name(task) + ") ran " + took
                                    + " ms on the server thread");
                }
                seen.count++;
                seen.total += took;
                if (took > seen.longest) {
                    seen.longest = took;
                    seen.longestTask = name(task);
                }
            }
        }

        /** Logs the counted tasks of the plugins whose window ended ({@code all}: every one). */
        static void report(boolean all) {
            synchronized (SEEN) {
                if (SEEN.isEmpty()) {
                    nextReportAt = 0;
                    return;
                }
                long now = System.currentTimeMillis();
                long earliest = 0;
                var it = SEEN.entrySet().iterator();
                while (it.hasNext()) {
                    var e = it.next();
                    SlowTasks seen = e.getValue();
                    long due = seen.since + WINDOW_MS;
                    boolean ended = all || now >= due;
                    if (ended) {
                        if (seen.count > 0) {
                            Native.log(
                                    SoulCore.log_level.WARN,
                                    seen.count + " more slow tasks of " + e.getKey() + " in "
                                            + (now - seen.since) / 1000 + " s: " + seen.total + " ms in total, the longest "
                                            + seen.longest + " ms (" + seen.longestTask + ")");
                        }
                        it.remove();
                    } else if (earliest == 0 || due < earliest) {
                        earliest = due;
                    }
                }
                nextReportAt = earliest;
            }
        }

        /** The task's class without the JVM's lambda suffix. */
        private static String name(Task task) {
            Object target = task.body != null ? task.body : task.consumer;
            String name = target.getClass().getName();
            int lambda = name.indexOf("$$Lambda");
            return lambda < 0 ? name : name.substring(0, lambda);
        }
    }

    private static int run(MemorySegment user, MemorySegment ctx) {
        Task task = TASKS.get((int) user.address());
        if (task == null || task.cancelled) {
            return SoulCore.status.OK;
        }
        MemorySegment previous = Ctx.current();
        Ctx.set(ctx);
        Native.epoch++;
        long start = System.nanoTime();
        try {
            task.invoke();
        } finally {
            long took = (System.nanoTime() - start) / 1_000_000;
            // The server names only the layer: which plugin's task it was. The layer's own tasks
            // (commands, conversations, chunk callbacks) run what Paper runs inline, unannounced.
            if (task.plugin != null) {
                SlowTasks.note(task, took);
            } else if (took >= 500) {
                Native.log(
                        SoulCore.log_level.WARN,
                        "Internal exclusive task (" + SlowTasks.name(task) + ") ran " + took
                                + " ms on the server thread");
            }
            Ctx.set(previous);
            Native.epoch++;
            if (!task.repeating) {
                TASKS.remove(task.id);
            }
        }
        return SoulCore.status.OK;
    }

    /** Cancels every task and ends the async threads (the layer is unloaded). */
    void shutdown() {
        SlowTasks.report(true);
        for (Task t : TASKS.values()) {
            t.cancel();
        }
        asyncTimer.shutdownNow();
        async.shutdownNow();
    }

    /** Runs {@code body} on the main thread (the global owner) as soon as the server is between ticks. */
    public void onMain(Runnable body) {
        scheduleSync(new Task(null, body, true, false), 0, 0, GLOBAL, true);
    }

    /** Runs {@code body} in the next tick of a world, on its owner. */
    void onWorld(int world, Runnable body) {
        sync(null, body, 0, 0, world);
    }

    private Task sync(Plugin plugin, Runnable body, long delay, long period) {
        return sync(plugin, body, delay, period, GLOBAL);
    }

    Task sync(Plugin plugin, Runnable body, long delay, long period, int world) {
        boolean between = world == GLOBAL && delay <= 0 && period <= 0 && !Ctx.primary();
        return scheduleSync(new Task(plugin, body, true, period > 0), delay, period, world, between);
    }

    private Task syncConsumer(Plugin plugin, Consumer<? super BukkitTask> body, long delay, long period) {
        boolean between = delay <= 0 && period <= 0 && !Ctx.primary();
        return scheduleSync(new Task(plugin, body, true, period > 0), delay, period, GLOBAL, between);
    }

    private Task scheduleSync(Task task, long delay, long period, int world, boolean betweenTicks) {
        TASKS.put(task.id, task);
        var s = Native.scratch();
        MemorySegment spec = s.alloc(SoulScheduler.TaskSpec.SIZE);
        spec.fill((byte) 0);
        spec.set(JAVA_INT, SoulScheduler.TaskSpec.size, (int) SoulScheduler.TaskSpec.SIZE);
        spec.set(
                JAVA_INT,
                SoulScheduler.TaskSpec.owner + SoulCore.Owner.kind,
                world == GLOBAL ? SoulCore.owner.EXCLUSIVE : SoulCore.owner.WORLD);
        if (world != GLOBAL) {
            long handle = Api.handle(world);
            spec.set(JAVA_INT, SoulScheduler.TaskSpec.owner + SoulCore.Owner.world + SoulCore.WorldHandle.index, (int)
                    handle);
            spec.set(
                    JAVA_INT,
                    SoulScheduler.TaskSpec.owner + SoulCore.Owner.world + SoulCore.WorldHandle.generation,
                    (int) (handle >>> 32));
        }
        long d = Math.max(delay, 0);
        long p = Math.max(period, 0);
        spec.set(JAVA_LONG, SoulScheduler.TaskSpec.delay_ticks, d);
        spec.set(JAVA_LONG, SoulScheduler.TaskSpec.period_ticks, p);
        spec.set(ADDRESS, SoulScheduler.TaskSpec.run, RUN);
        spec.set(ADDRESS, SoulScheduler.TaskSpec.user, MemorySegment.ofAddress(task.id));
        if (betweenTicks && world == GLOBAL && d == 0 && p == 0 && SoulScheduler.hostMinor() >= 1) {
            spec.set(JAVA_INT, SoulScheduler.TaskSpec.flags, SoulScheduler.task_flag.BETWEEN_TICKS);
        }
        MemorySegment out = s.alloc(8);
        Ctx.check(SoulScheduler.schedule(Native.plugin, spec, out), "schedule");
        task.nativeId = out.get(JAVA_LONG, 0);
        return task;
    }

    Task async(Plugin plugin, Runnable body, long delay, long period) {
        return scheduleAsync(new Task(plugin, body, false, period > 0), delay, period);
    }

    private Task asyncConsumer(Plugin plugin, Consumer<? super BukkitTask> body, long delay, long period) {
        return scheduleAsync(new Task(plugin, body, false, period > 0), delay, period);
    }

    private Task scheduleAsync(Task task, long delay, long period) {
        TASKS.put(task.id, task);
        long delayMs = Math.max(delay, 0) * 50L;
        long periodMs = period > 0 ? period * 50L : 0L;
        if (delayMs == 0) {
            dispatchAsync(task, periodMs);
        } else {
            scheduleAsyncAfter(task, delayMs, periodMs);
        }
        return task;
    }

    private void scheduleAsyncAfter(Task task, long delayMs, long periodMs) {
        if (task.cancelled) {
            TASKS.remove(task.id);
            return;
        }
        try {
            ScheduledFuture<?> f = asyncTimer.schedule(() -> dispatchAsync(task, periodMs), delayMs, TimeUnit.MILLISECONDS);
            task.future = f;
            if (task.cancelled) {
                f.cancel(false);
            }
        } catch (RejectedExecutionException ignored) {
            TASKS.remove(task.id);
        }
    }

    private void dispatchAsync(Task task, long periodMs) {
        if (task.cancelled) {
            TASKS.remove(task.id);
            return;
        }
        try {
            async.execute(() -> {
                if (task.cancelled) {
                    TASKS.remove(task.id);
                    return;
                }
                Worker worker = new Worker(task.id, task.plugin, Thread.currentThread());
                WORKERS.add(worker);
                try {
                    task.invoke();
                } finally {
                    WORKERS.remove(worker);
                    if (periodMs > 0 && !task.cancelled) {
                        scheduleAsyncAfter(task, periodMs, periodMs);
                    } else {
                        TASKS.remove(task.id);
                    }
                }
            });
        } catch (RejectedExecutionException ignored) {
            TASKS.remove(task.id);
        }
    }

    // Paper treats zero as a one-tick period only at Bukkit timer entry points.
    // In the host scheduler, zero is the sentinel for a one-shot task.
    static long timerPeriod(long period) {
        return period == 0 ? 1 : Math.max(period, 0);
    }

    @Override
    public BukkitTask runTask(Plugin plugin, Runnable task) {
        return sync(plugin, task, 0, 0);
    }

    @Override
    public BukkitTask runTaskLater(Plugin plugin, Runnable task, long delay) {
        return sync(plugin, task, delay, 0);
    }

    @Override
    public BukkitTask runTaskTimer(Plugin plugin, Runnable task, long delay, long period) {
        return sync(plugin, task, delay, timerPeriod(period));
    }

    @Override
    public BukkitTask runTaskAsynchronously(Plugin plugin, Runnable task) {
        return async(plugin, task, 0, 0);
    }

    @Override
    public BukkitTask runTaskLaterAsynchronously(Plugin plugin, Runnable task, long delay) {
        return async(plugin, task, delay, 0);
    }

    @Override
    public BukkitTask runTaskTimerAsynchronously(Plugin plugin, Runnable task, long delay, long period) {
        return async(plugin, task, delay, timerPeriod(period));
    }

    @Override
    public int scheduleSyncDelayedTask(Plugin plugin, Runnable task) {
        return sync(plugin, task, 0, 0).id;
    }

    @Override
    public int scheduleSyncDelayedTask(Plugin plugin, Runnable task, long delay) {
        return sync(plugin, task, delay, 0).id;
    }

    @Override
    public int scheduleSyncRepeatingTask(Plugin plugin, Runnable task, long delay, long period) {
        return sync(plugin, task, delay, timerPeriod(period)).id;
    }

    // ----- The deprecated BukkitRunnable overloads: refused as on Paper, the runnable schedules itself

    private static UnsupportedOperationException useRunnable(String call) {
        return new UnsupportedOperationException("Use BukkitRunnable#" + call);
    }

    @Override
    public BukkitTask runTask(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task) {
        throw useRunnable("runTask(Plugin)");
    }

    @Override
    public BukkitTask runTaskAsynchronously(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task) {
        throw useRunnable("runTaskAsynchronously(Plugin)");
    }

    @Override
    public BukkitTask runTaskLater(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay) {
        throw useRunnable("runTaskLater(Plugin, long)");
    }

    @Override
    public BukkitTask runTaskLaterAsynchronously(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay) {
        throw useRunnable("runTaskLaterAsynchronously(Plugin, long)");
    }

    @Override
    public BukkitTask runTaskTimer(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay, long period) {
        throw useRunnable("runTaskTimer(Plugin, long, long)");
    }

    @Override
    public BukkitTask runTaskTimerAsynchronously(
            Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay, long period) {
        throw useRunnable("runTaskTimerAsynchronously(Plugin, long, long)");
    }

    @Override
    public int scheduleSyncDelayedTask(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task) {
        throw useRunnable("runTask(Plugin)");
    }

    @Override
    public int scheduleSyncDelayedTask(Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay) {
        throw useRunnable("runTaskLater(Plugin, long)");
    }

    @Override
    public int scheduleSyncRepeatingTask(
            Plugin plugin, org.bukkit.scheduler.BukkitRunnable task, long delay, long period) {
        throw useRunnable("runTaskTimer(Plugin, long, long)");
    }

    @Override
    public void cancelTask(int id) {
        Task t = TASKS.get(id);
        if (t != null) {
            t.cancel();
        }
    }

    @Override
    public void cancelTasks(Plugin plugin) {
        for (Task t : TASKS.values()) {
            if (t.plugin == plugin) {
                t.cancel();
            }
        }
    }

    @Override
    public boolean isQueued(int id) {
        return TASKS.containsKey(id);
    }

    @Override
    public boolean isCurrentlyRunning(int id) {
        Task task = TASKS.get(id);
        return task != null && task.running;
    }

    // ----- Consumer forms, futures and executors

    @Override
    public void runTask(Plugin plugin, Consumer<? super BukkitTask> task) {
        syncConsumer(plugin, task, 0, 0);
    }

    @Override
    public void runTaskLater(Plugin plugin, Consumer<? super BukkitTask> task, long delay) {
        syncConsumer(plugin, task, delay, 0);
    }

    @Override
    public void runTaskTimer(Plugin plugin, Consumer<? super BukkitTask> task, long delay, long period) {
        syncConsumer(plugin, task, delay, timerPeriod(period));
    }

    @Override
    public void runTaskAsynchronously(Plugin plugin, Consumer<? super BukkitTask> task) {
        asyncConsumer(plugin, task, 0, 0);
    }

    @Override
    public void runTaskLaterAsynchronously(Plugin plugin, Consumer<? super BukkitTask> task, long delay) {
        asyncConsumer(plugin, task, delay, 0);
    }

    @Override
    public void runTaskTimerAsynchronously(Plugin plugin, Consumer<? super BukkitTask> task, long delay, long period) {
        asyncConsumer(plugin, task, delay, timerPeriod(period));
    }

    @Override
    public int scheduleAsyncDelayedTask(Plugin plugin, Runnable task, long delay) {
        return async(plugin, task, delay, 0).id;
    }

    @Override
    public int scheduleAsyncDelayedTask(Plugin plugin, Runnable task) {
        return async(plugin, task, 0, 0).id;
    }

    @Override
    public int scheduleAsyncRepeatingTask(Plugin plugin, Runnable task, long delay, long period) {
        return async(plugin, task, delay, timerPeriod(period)).id;
    }

    @Override
    public <T> java.util.concurrent.Future<T> callSyncMethod(Plugin plugin, java.util.concurrent.Callable<T> task) {
        java.util.concurrent.CompletableFuture<T> future = new java.util.concurrent.CompletableFuture<>();
        sync(
                plugin,
                () -> {
                    if (future.isCancelled()) {
                        return;
                    }
                    try {
                        future.complete(task.call());
                    } catch (Throwable t) {
                        future.completeExceptionally(t);
                    }
                },
                0,
                0);
        return future;
    }

    @Override
    public java.util.concurrent.Executor getMainThreadExecutor(Plugin plugin) {
        return command -> sync(plugin, command, 0, 0);
    }

    @Override
    public java.util.List<BukkitTask> getPendingTasks() {
        return java.util.List.copyOf(TASKS.values());
    }

    @Override
    public java.util.List<org.bukkit.scheduler.BukkitWorker> getActiveWorkers() {
        return java.util.List.copyOf(WORKERS);
    }

    /** The asynchronous tasks running now, with their threads. */
    private static final java.util.Set<Worker> WORKERS = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /** An asynchronous task while it runs. */
    private record Worker(int getTaskId, Plugin getOwner, Thread getThread)
            implements org.bukkit.scheduler.BukkitWorker {}
}
