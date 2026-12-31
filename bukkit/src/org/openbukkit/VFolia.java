// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import io.papermc.paper.threadedregions.scheduler.AsyncScheduler;
import io.papermc.paper.threadedregions.scheduler.EntityScheduler;
import io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler;
import io.papermc.paper.threadedregions.scheduler.RegionScheduler;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.plugin.Plugin;

/**
 * Paper's region schedulers (the Folia API that Paper also offers) on the layer's scheduler: as on
 * a Paper server without regions, the global and region schedulers run on the world's owner (the
 * layer's main thread), an entity's scheduler on the owner of its world while the entity is
 * valid, the asynchronous scheduler on a JVM pool. Plugins that use them on Paper and Folia
 * (PlaceholderAPI, AuthMe, LibsDisguises, ...) run unchanged.
 */
public final class VFolia {
    private VFolia() {}

    private static final ScheduledExecutorService TIMER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "Open Bukkit Layer async scheduler");
        t.setDaemon(true);
        return t;
    });

    /**
     * Paper's {@code MinecraftServer.currentTick} while NMS mode runs (set at each tick start): the
     * tick the task lists of Paper's names ({@code FoliaGlobalRegionScheduler}, {@code
     * EntityScheduler}) count deadlines in. They are kept only then: the plugins reading them use
     * Minecraft's internals.
     */
    static volatile int tick;

    /** Paper's {@code MinecraftServer.entitySchedulerTickList}: the entities' task lists with tasks. */
    static final io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList ENTITY_SCHEDULERS =
            new io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList();

    /** Ends the timer thread (the layer is unloaded). */
    static void shutdown() {
        TIMER.shutdownNow();
    }

    /**
     * A task of one of the schedulers: its state and what cancels it. As on Paper it is also a
     * {@code Consumer} that runs one execution (the {@code run} of Paper's entity task lists).
     */
    public static final class FTask implements ScheduledTask, Consumer<Object> {
        private final Plugin plugin;
        private final boolean repeating;
        private final AtomicReference<ExecutionState> state = new AtomicReference<>(ExecutionState.IDLE);
        private volatile Runnable cancel = () -> {};
        private volatile Consumer<ScheduledTask> body = t -> {};

        FTask(Plugin plugin, boolean repeating) {
            this.plugin = plugin;
            this.repeating = repeating;
        }

        /** Runs one execution; false if the task is cancelled. */
        boolean runOnce(Consumer<ScheduledTask> body) {
            if (!state.compareAndSet(ExecutionState.IDLE, ExecutionState.RUNNING)) {
                return false;
            }
            try {
                body.accept(this);
            } finally {
                ExecutionState next = repeating ? ExecutionState.IDLE : ExecutionState.FINISHED;
                if (!state.compareAndSet(ExecutionState.RUNNING, next)) {
                    state.compareAndSet(ExecutionState.CANCELLED_RUNNING, ExecutionState.CANCELLED);
                }
            }
            return true;
        }

        @Override
        public void accept(Object ignored) {
            runOnce(body);
        }

        /** Marks the task finished without running (an entity's task after it was removed). */
        void retire() {
            state.set(ExecutionState.CANCELLED);
            cancel.run();
        }

        @Override
        public Plugin getOwningPlugin() {
            return plugin;
        }

        @Override
        public boolean isRepeatingTask() {
            return repeating;
        }

        @Override
        public CancelledState cancel() {
            for (; ; ) {
                ExecutionState cur = state.get();
                switch (cur) {
                    case IDLE -> {
                        if (state.compareAndSet(cur, ExecutionState.CANCELLED)) {
                            cancel.run();
                            return CancelledState.CANCELLED_BY_CALLER;
                        }
                    }
                    case RUNNING -> {
                        if (!repeating) {
                            cancel.run();
                            return CancelledState.RUNNING;
                        }
                        if (state.compareAndSet(cur, ExecutionState.CANCELLED_RUNNING)) {
                            cancel.run();
                            return CancelledState.NEXT_RUNS_CANCELLED;
                        }
                    }
                    case CANCELLED -> {
                        return CancelledState.CANCELLED_ALREADY;
                    }
                    case CANCELLED_RUNNING -> {
                        return CancelledState.NEXT_RUNS_CANCELLED_ALREADY;
                    }
                    default -> {
                        return CancelledState.ALREADY_EXECUTED;
                    }
                }
            }
        }

        @Override
        public ExecutionState getExecutionState() {
            return state.get();
        }
    }

    private static void enabled(Plugin plugin) {
        if (plugin == null) {
            throw new IllegalStateException("Plugin null is not enabled");
        }
        if (!plugin.isEnabled()) {
            // Paper's schedulers: a disabled plugin's onDisable cannot schedule
            throw new org.bukkit.plugin.IllegalPluginAccessException(
                    "Plugin attempted to register task while disabled");
        }
    }

    /** Location and entity callbacks can synchronously open menus in another loaded world.
     * Enter the callback only after the host has lent all of them. */
    static int callbackOwner(int world, boolean sharedMenus) {
        return sharedMenus ? VScheduler.GLOBAL : world;
    }

    /** A task on the owner of a world ({@link VScheduler#GLOBAL}: the main thread). */
    static FTask onWorld(Plugin plugin, int world, Consumer<ScheduledTask> body, long delay, long period) {
        return onWorld(new FTask(plugin, period > 0), world, body, delay, period);
    }

    /** {@code task} on the owner of a world. */
    static FTask onWorld(FTask task, int world, Consumer<ScheduledTask> body, long delay, long period) {
        enabled(task.plugin);
        task.body = body;
        VScheduler.Task host = Layer.server.scheduler.sync(
                task.plugin,
                () -> task.runOnce(body),
                delay,
                period,
                callbackOwner(world, org.openbukkit.abi.SoulMenuTargets.available()));
        task.cancel = host::cancel;
        return task;
    }

    /** As on Paper, a cancelled task stays listed until its tick: {@code unlist} runs then, on {@code world}'s owner. */
    private static void untilDeadline(int world, long deadline, Runnable unlist) {
        Layer.server.scheduler.sync(null, unlist, Math.max(deadline - tick, 0), 0, world);
    }

    /** Whether {@code task} runs again after this execution (repeating and not cancelled). */
    private static boolean again(FTask task) {
        return task.repeating && task.state.get() == ScheduledTask.ExecutionState.RUNNING;
    }

    private static int worldId(World world) {
        return world instanceof VWorld w ? w.id() : 0;
    }

    /** The global region scheduler: tasks on the main thread. */
    static final GlobalRegionScheduler GLOBAL = new Global();

    /**
     * Public so that plugins may call its methods by reflection (MinerTrack); a {@code
     * FoliaGlobalRegionScheduler}, whose list of waiting tasks plugins read (MagicSpells).
     */
    public static final class Global extends io.papermc.paper.threadedregions.scheduler.FoliaGlobalRegionScheduler {
        private final Map<Plugin, java.util.Set<FTask>> tasks = new ConcurrentHashMap<>();

        private java.util.Set<FTask> ownSet(Plugin plugin) {
            return tasks.computeIfAbsent(plugin, p -> ConcurrentHashMap.newKeySet());
        }

        private FTask schedule(Plugin plugin, Consumer<ScheduledTask> body, long delay, long period) {
            enabled(plugin);
            FTask task = new FTask(plugin, period > 0);
            java.util.Set<FTask> own = ownSet(plugin);
            own.add(task);
            if (!NmsMode.running()) {
                Consumer<ScheduledTask> wrapped = period > 0
                        ? body
                        : t -> {
                            try {
                                body.accept(t);
                            } finally {
                                own.remove(task);
                            }
                        };
                try {
                    onWorld(task, VScheduler.GLOBAL, wrapped, delay, period);
                } catch (RuntimeException e) {
                    own.remove(task);
                    throw e;
                }
                Runnable host = task.cancel;
                task.cancel = () -> {
                    own.remove(task);
                    host.run();
                };
                return task;
            }
            long[] deadline = {tick + Math.max(delay, 1)};
            waiting(task, deadline[0]);
            Consumer<ScheduledTask> listed = t -> {
                notWaiting(t, deadline[0]);
                try {
                    body.accept(t);
                } finally {
                    if (again(task)) {
                        deadline[0] = tick + period;
                        waiting(t, deadline[0]);
                    } else {
                        own.remove(task);
                    }
                }
            };
            try {
                onWorld(task, VScheduler.GLOBAL, listed, delay, period);
            } catch (RuntimeException e) {
                notWaiting(task, deadline[0]);
                own.remove(task);
                throw e;
            }
            Runnable host = task.cancel;
            task.cancel = () -> {
                own.remove(task);
                host.run();
                if (plugin.isEnabled()) {
                    untilDeadline(VScheduler.GLOBAL, deadline[0], () -> notWaiting(task, deadline[0]));
                } else {
                    // No plugin callbacks remain to inspect this entry. Do not queue new
                    // host work during shutdown or retain the disabled class loader.
                    notWaiting(task, deadline[0]);
                }
            };
            return task;
        }

        @Override
        public void execute(Plugin plugin, Runnable run) {
            run(plugin, t -> run.run());
        }

        @Override
        public ScheduledTask run(Plugin plugin, Consumer<ScheduledTask> task) {
            return schedule(plugin, task, 0, 0);
        }

        @Override
        public ScheduledTask runDelayed(Plugin plugin, Consumer<ScheduledTask> task, long delayTicks) {
            checkDelay(delayTicks);
            return schedule(plugin, task, delayTicks, 0);
        }

        @Override
        public ScheduledTask runAtFixedRate(
                Plugin plugin, Consumer<ScheduledTask> task, long initialDelayTicks, long periodTicks) {
            checkDelay(initialDelayTicks);
            checkDelay(periodTicks);
            return schedule(plugin, task, initialDelayTicks, periodTicks);
        }

        @Override
        public void cancelTasks(Plugin plugin) {
            java.util.Set<FTask> own = tasks.remove(plugin);
            if (own != null) {
                own.forEach(FTask::cancel);
            }
        }
    }

    /** The region scheduler: tasks on the owner of the location's world. */
    static final RegionScheduler REGION = new Regions();

    /** Public so that plugins may call its methods by reflection (MinerTrack). */
    public static final class Regions implements RegionScheduler {
        @Override
        public void execute(Plugin plugin, World world, int chunkX, int chunkZ, Runnable run) {
            run(plugin, world, chunkX, chunkZ, t -> run.run());
        }

        @Override
        public ScheduledTask run(Plugin plugin, World world, int chunkX, int chunkZ, Consumer<ScheduledTask> task) {
            return onWorld(plugin, worldId(world), task, 0, 0);
        }

        @Override
        public ScheduledTask runDelayed(
                Plugin plugin, World world, int chunkX, int chunkZ, Consumer<ScheduledTask> task, long delayTicks) {
            checkDelay(delayTicks);
            return onWorld(plugin, worldId(world), task, delayTicks, 0);
        }

        @Override
        public ScheduledTask runAtFixedRate(
                Plugin plugin,
                World world,
                int chunkX,
                int chunkZ,
                Consumer<ScheduledTask> task,
                long initialDelayTicks,
                long periodTicks) {
            checkDelay(initialDelayTicks);
            checkDelay(periodTicks);
            return onWorld(plugin, worldId(world), task, initialDelayTicks, periodTicks);
        }
    }

    /** The asynchronous scheduler: tasks on a JVM pool, delays in wall-clock time. */
    static final AsyncScheduler ASYNC = new Async();

    /** Public so that plugins may call its methods by reflection (MinerTrack). */
    public static final class Async extends io.papermc.paper.threadedregions.scheduler.FoliaAsyncScheduler {
        private final Map<Plugin, java.util.Set<FTask>> tasks = new ConcurrentHashMap<>();

        private FTask schedule(Plugin plugin, Consumer<ScheduledTask> body, long delay, long period, TimeUnit unit) {
            java.util.Objects.requireNonNull(plugin, "Plugin may not be null");
            java.util.Objects.requireNonNull(body, "Task may not be null");
            java.util.Objects.requireNonNull(unit, "Time unit may not be null");
            if (delay < 0) {
                throw new IllegalArgumentException("Delay may not be < 0");
            }
            enabled(plugin);
            FTask task = new FTask(plugin, period > 0);
            java.util.Set<FTask> own = tasks.computeIfAbsent(plugin, p -> ConcurrentHashMap.newKeySet());
            own.add(task);
            Runnable once = () -> Layer.server.scheduler.async(
                    plugin,
                    () -> {
                        try {
                            task.runOnce(body);
                        } finally {
                            if (period <= 0) {
                                own.remove(task);
                            }
                        }
                    },
                    0,
                    0);
            ScheduledFuture<?> future;
            try {
                future = period > 0
                        ? TIMER.scheduleAtFixedRate(once, delay, period, unit)
                        : TIMER.schedule(once, delay, unit);
            } catch (RuntimeException e) {
                own.remove(task);
                throw e;
            }
            task.cancel = () -> {
                future.cancel(false);
                own.remove(task);
            };
            // A zero-delay callback or concurrent plugin disable may have cancelled the
            // task before the future was published. Do not leave a repeating timer alive.
            if (task.isCancelled()) {
                task.cancel.run();
            }
            if (!plugin.isEnabled()) {
                task.cancel();
                if (own.isEmpty()) tasks.remove(plugin, own);
            }
            return task;
        }

        @Override
        public ScheduledTask runNow(Plugin plugin, Consumer<ScheduledTask> task) {
            return schedule(plugin, task, 0, 0, TimeUnit.MILLISECONDS);
        }

        @Override
        public ScheduledTask runDelayed(Plugin plugin, Consumer<ScheduledTask> task, long delay, TimeUnit unit) {
            return schedule(plugin, task, delay, 0, unit);
        }

        @Override
        public ScheduledTask runAtFixedRate(
                Plugin plugin, Consumer<ScheduledTask> task, long initialDelay, long period, TimeUnit unit) {
            if (period <= 0) {
                throw new IllegalArgumentException("Period must be > 0");
            }
            return schedule(plugin, task, initialDelay, period, unit);
        }

        @Override
        public void cancelTasks(Plugin plugin) {
            java.util.Set<FTask> own = tasks.remove(plugin);
            if (own != null) {
                own.forEach(FTask::cancel);
            }
        }
    }

    /** An entity's scheduler: tasks on its world's owner while it is valid, else the retired callback. */
    static EntityScheduler entity(Entity entity) {
        return new Entities(entity);
    }

    /** An entity's scheduler; public so that plugins may call its methods by reflection. */
    public static final class Entities implements EntityScheduler {
        private final Entity entity;
        /** Paper's task list of the entity (while NMS mode runs), made with the first task. */
        private io.papermc.paper.threadedregions.EntityScheduler book;

        Entities(Entity entity) {
            this.entity = entity;
        }

        @Override
        public boolean execute(Plugin plugin, Runnable run, Runnable retired, long delay) {
            if (!entity.isValid()) {
                return false;
            }
            schedule(plugin, t -> run.run(), retired, Math.max(delay, 1), 0, true);
            return true;
        }

        @Override
        public ScheduledTask run(Plugin plugin, Consumer<ScheduledTask> task, Runnable retired) {
            return schedule(plugin, task, retired, 0, 0, false);
        }

        @Override
        public ScheduledTask runDelayed(
                Plugin plugin, Consumer<ScheduledTask> task, Runnable retired, long delayTicks) {
            checkDelay(delayTicks);
            return schedule(plugin, task, retired, delayTicks, 0, false);
        }

        @Override
        public ScheduledTask runAtFixedRate(
                Plugin plugin,
                Consumer<ScheduledTask> task,
                Runnable retired,
                long initialDelayTicks,
                long periodTicks) {
            checkDelay(initialDelayTicks);
            checkDelay(periodTicks);
            return schedule(plugin, task, retired, initialDelayTicks, periodTicks, false);
        }

        private synchronized io.papermc.paper.threadedregions.EntityScheduler book() {
            if (book == null) {
                book = new io.papermc.paper.threadedregions.EntityScheduler(ENTITY_SCHEDULERS);
            }
            return book;
        }

        private ScheduledTask schedule(
                Plugin plugin,
                Consumer<ScheduledTask> body,
                Runnable retired,
                long delay,
                long period,
                boolean validated) {
            if (!validated && !entity.isValid()) {
                return null;
            }
            FTask task = new FTask(plugin, period > 0);
            var listed =
                    NmsMode.running() ? new io.papermc.paper.threadedregions.EntityScheduler.ScheduledTask(task) : null;
            var list = listed != null ? book() : null;
            long[] deadline = {tick + Math.max(delay, 1)};
            if (list != null) {
                list.waiting(listed, deadline[0]);
            }
            int world = worldId(entity.getWorld());
            try {
                onWorld(
                        task,
                        world,
                        t -> {
                            if (list != null) {
                                list.running(listed);
                            }
                            try {
                                if (entity.isValid()) {
                                    body.accept(t);
                                } else {
                                    task.retire();
                                    if (retired != null) {
                                        retired.run();
                                    }
                                }
                            } finally {
                                if (list != null) {
                                    list.done(listed);
                                    if (again(task)) {
                                        deadline[0] = tick + period;
                                        list.waiting(listed, deadline[0]);
                                    }
                                }
                            }
                        },
                        delay,
                        period);
            } catch (RuntimeException e) {
                if (list != null) {
                    list.done(listed);
                }
                throw e;
            }
            if (list != null) {
                Runnable host = task.cancel;
                task.cancel = () -> {
                    host.run();
                    untilDeadline(world, deadline[0], () -> list.done(listed));
                };
            }
            return task;
        }
    }

    private static void checkDelay(long ticks) {
        if (ticks <= 0) {
            throw new IllegalArgumentException("Delay ticks may not be <= 0");
        }
    }
}
