// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import io.papermc.paper.world.chunk.ChunkGenerationState;
import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import org.openbukkit.abi.*;

/**
 * The chunk loads of {@code World.getChunkAtAsync} in one world, without blocking it: a bounded
 * number of chunk tickets let the server load or generate chunks in its parallel chunk pipeline,
 * like the chunks of its players, and a task on the global owner completes the futures and runs
 * callbacks of loaded chunks once per tick. Requests above {@code maxInFlight} wait in a bounded
 * FIFO queue coalesced per chunk coordinate; cancelled futures release their ticket immediately.
 *
 * <p>Requests may come from any thread; everything else runs on the global owner (the server
 * thread between the worlds' ticks, with every world lent), which also runs while an empty
 * server pauses: a new ticket resumes it, and waiting loads keep it from pausing. The layer
 * holds one server ticket per chunk for all its plugins, so the plugin tickets of
 * {@link VChunk#addPluginChunkTicket} are counted here too: a load never removes a ticket a
 * plugin holds, and a plugin removing its ticket never ends a load.
 */
final class ChunkLoads {
    static final int DEFAULT_MAX_IN_FLIGHT = 256;
    static final int DEFAULT_MAX_WAITING = 65_536;
    static final int MAX_IN_FLIGHT = parseBound("openbukkit.chunks.max-in-flight", DEFAULT_MAX_IN_FLIGHT, 1, 1024);
    static final int MAX_WAITING = parseBound("openbukkit.chunks.max-waiting", DEFAULT_MAX_WAITING, 1, 1_000_000);
    private static final int LATENCY_RING = 256;

    private static final Map<Integer, ChunkLoads> WORLDS = new ConcurrentHashMap<>();
    /** Completes chunk captures off the worlds' owners (the host may wait for storage there). */
    static final java.util.concurrent.Executor CHUNK_READS = java.util.concurrent.Executors.newFixedThreadPool(
            Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)), r -> {
                Thread t = new Thread(r, "Open Bukkit Layer chunk reads");
                t.setDaemon(true);
                return t;
            });

    static int parseBound(String prop, int fallback, int min, int max) {
        String raw = System.getProperty(prop);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.max(min, Math.min(max, Integer.parseInt(raw.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Abstraction over world chunk operations so {@link Engine} is unit-testable without JNI. */
    interface Port<C> {
        boolean isLoaded(int x, int z);

        boolean isGenerated(int x, int z);

        boolean setTicket(int x, int z, boolean add);

        boolean loadSync(int x, int z);

        C chunk(int x, int z);

        boolean hasPluginTicket(int x, int z);

        void scheduleMain(Runnable task);

        void logError(String message, Throwable error);
    }

    /** Snapshot of async chunk loader health and latency percentiles. */
    record Stats(
            int inFlight,
            int queued,
            int pendingWaiters,
            long completed,
            long cancelled,
            long rejected,
            long failed,
            long p50Ms,
            long p95Ms,
            long p99Ms,
            long maxMs) {
        String format() {
            return "chunks async: inFlight=" + inFlight
                    + ", queued=" + queued
                    + ", waiters=" + pendingWaiters
                    + ", done=" + completed
                    + ", cancelled=" + cancelled
                    + ", rejected=" + rejected
                    + ", failed=" + failed
                    + ", latency p50=" + p50Ms + " p95=" + p95Ms + " p99=" + p99Ms + " max=" + maxMs + " ms";
        }
    }

    /** Pure Java bounded async chunk scheduler (thread-safe enqueue, owner-thread pump). */
    static final class Engine<C> {
        private record Req<C>(int x, int z, boolean generate, CompletableFuture<C> result, long enqueuedNs) {}

        private final Port<C> port;
        private final int maxInFlight;
        private final int maxWaiting;
        private final ConcurrentLinkedQueue<Req<C>> inbox = new ConcurrentLinkedQueue<>();
        private final AtomicInteger pendingCount = new AtomicInteger();
        private final AtomicBoolean scheduled = new AtomicBoolean();
        private final AtomicBoolean closed = new AtomicBoolean();

        // Owner-thread state:
        private final Map<Long, List<Req<C>>> waiting = new HashMap<>();
        private final Map<Long, List<Req<C>>> queued = new HashMap<>();
        private final Deque<Long> queueOrder = new ArrayDeque<>();
        private final Set<Long> heldTickets = new HashSet<>();

        // Metrics:
        private final AtomicLong completed = new AtomicLong();
        private final AtomicLong cancelled = new AtomicLong();
        private final AtomicLong rejected = new AtomicLong();
        private final AtomicLong failed = new AtomicLong();
        private final long[] ring = new long[LATENCY_RING];
        private int ringPos;
        private int ringLen;
        private long maxMs;

        Engine(Port<C> port, int maxInFlight, int maxWaiting) {
            this.port = port;
            this.maxInFlight = Math.max(1, maxInFlight);
            this.maxWaiting = Math.max(1, maxWaiting);
        }

        CompletableFuture<C> request(int x, int z, boolean generate) {
            var result = new CompletableFuture<C>();
            enqueue(x, z, generate, result);
            return result;
        }

        void enqueue(int x, int z, boolean generate, CompletableFuture<C> result) {
            if (closed.get()) {
                rejected.incrementAndGet();
                result.completeExceptionally(new CancellationException("Server is shutting down"));
                return;
            }
            if (result.isDone()) {
                return;
            }
            // Reserve a waiter slot before entering the lock-free inbox so queue stays bounded.
            int after = pendingCount.incrementAndGet();
            if (after > maxWaiting) {
                pendingCount.decrementAndGet();
                rejected.incrementAndGet();
                result.completeExceptionally(
                        new IllegalStateException("Too many pending chunk requests (" + maxWaiting + ")"));
                return;
            }
            inbox.add(new Req<>(x, z, generate, result, System.nanoTime()));
            schedule();
        }

        private void schedule() {
            if (scheduled.compareAndSet(false, true)) {
                try {
                    port.scheduleMain(this::pump);
                } catch (RuntimeException e) {
                    scheduled.set(false);
                    drainInboxWithError(e);
                }
            }
        }

        private void drainInboxWithError(Throwable error) {
            for (Req<C> r; (r = inbox.poll()) != null; ) {
                releaseWaiter();
                if (!r.result.isDone()) {
                    failed.incrementAndGet();
                    r.result.completeExceptionally(error);
                }
            }
        }

        private void releaseWaiter() {
            pendingCount.updateAndGet(v -> Math.max(0, v - 1));
        }

        private void recordLatency(long startedNs) {
            long ms = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
            synchronized (ring) {
                ring[ringPos] = ms;
                ringPos = (ringPos + 1) % ring.length;
                if (ringLen < ring.length) {
                    ringLen++;
                }
                if (ms > maxMs) {
                    maxMs = ms;
                }
            }
        }

        /** Runs on the global owner once per tick while loads wait or sit queued. */
        void pump() {
            scheduled.set(false);
            if (closed.get()) {
                shutdownOwner();
                return;
            }
            finishLoaded();
            drainInbox();
            admitQueued();
            if (!waiting.isEmpty()) {
                // Keep an empty server awake while chunk work is in flight.
                long key = waiting.keySet().iterator().next();
                if (heldTickets.contains(key)) {
                    port.setTicket((int) (key >> 32), (int) key, true);
                }
            }
            if (!waiting.isEmpty() || !queued.isEmpty() || !inbox.isEmpty()) {
                schedule();
            }
        }

        private void drainInbox() {
            for (Req<C> r; (r = inbox.poll()) != null; ) {
                if (r.result.isDone()) {
                    releaseWaiter();
                    if (r.result.isCancelled()) {
                        cancelled.incrementAndGet();
                    }
                    continue;
                }
                try {
                    accept(r);
                } catch (RuntimeException e) {
                    releaseWaiter();
                    failed.incrementAndGet();
                    r.result.completeExceptionally(e);
                }
            }
        }

        private void accept(Req<C> r) {
            long key = key(r.x, r.z);
            if (port.isLoaded(r.x, r.z)) {
                releaseWaiter();
                completeOk(r, port.chunk(r.x, r.z));
                return;
            }
            if (!r.generate && !port.isGenerated(r.x, r.z)) {
                releaseWaiter();
                completeOk(r, null);
                return;
            }
            List<Req<C>> active = waiting.get(key);
            if (active != null) {
                active.add(r);
                return;
            }
            List<Req<C>> waitingQ = queued.get(key);
            if (waitingQ != null) {
                waitingQ.add(r);
                return;
            }
            waitingQ = new ArrayList<>(1);
            waitingQ.add(r);
            queued.put(key, waitingQ);
            queueOrder.addLast(key);
        }

        private void admitQueued() {
            while (waiting.size() < maxInFlight && !queueOrder.isEmpty()) {
                long key = queueOrder.pollFirst();
                List<Req<C>> reqs = queued.remove(key);
                if (reqs == null || reqs.isEmpty()) {
                    continue;
                }
                pruneDone(reqs);
                if (reqs.isEmpty()) {
                    continue;
                }
                int x = (int) (key >> 32);
                int z = (int) key;
                if (port.isLoaded(x, z)) {
                    C chunk = port.chunk(x, z);
                    for (Req<C> r : reqs) {
                        releaseWaiter();
                        completeOk(r, chunk);
                    }
                    continue;
                }
                boolean ticketed;
                try {
                    ticketed = port.hasPluginTicket(x, z) || port.setTicket(x, z, true);
                    if (ticketed && !port.hasPluginTicket(x, z)) {
                        heldTickets.add(key);
                    }
                } catch (UnsupportedOperationException e) {
                    ticketed = false;
                } catch (RuntimeException e) {
                    for (Req<C> r : reqs) {
                        releaseWaiter();
                        failed.incrementAndGet();
                        r.result.completeExceptionally(e);
                    }
                    continue;
                }
                if (!ticketed) {
                    try {
                        if (!port.loadSync(x, z) || !port.isLoaded(x, z)) {
                            throw new IllegalStateException("Chunk load failed at " + x + ", " + z);
                        }
                        C chunk = port.chunk(x, z);
                        for (Req<C> r : reqs) {
                            releaseWaiter();
                            completeOk(r, chunk);
                        }
                    } catch (RuntimeException e) {
                        for (Req<C> r : reqs) {
                            releaseWaiter();
                            failed.incrementAndGet();
                            r.result.completeExceptionally(e);
                        }
                    }
                    continue;
                }
                waiting.put(key, reqs);
            }
        }

        private void finishLoaded() {
            for (Iterator<Map.Entry<Long, List<Req<C>>>> it = waiting.entrySet().iterator(); it.hasNext(); ) {
                var entry = it.next();
                long key = entry.getKey();
                int x = (int) (key >> 32);
                int z = (int) key;
                List<Req<C>> reqs = entry.getValue();
                pruneDone(reqs);
                if (reqs.isEmpty()) {
                    // Every waiter was cancelled: release ticket immediately to free the slot.
                    if (releaseTicketIfIdle(key, x, z)) {
                        it.remove();
                    }
                    continue;
                }
                try {
                    if (!port.isLoaded(x, z)) {
                        continue;
                    }
                    C chunk = port.chunk(x, z);
                    for (Req<C> r : reqs) {
                        releaseWaiter();
                        completeOk(r, chunk);
                    }
                } catch (RuntimeException e) {
                    for (Req<C> r : reqs) {
                        releaseWaiter();
                        failed.incrementAndGet();
                        r.result.completeExceptionally(e);
                    }
                }
                reqs.clear();
                if (releaseTicketIfIdle(key, x, z)) {
                    it.remove();
                }
            }
        }

        private void pruneDone(List<Req<C>> reqs) {
            for (Iterator<Req<C>> it = reqs.iterator(); it.hasNext(); ) {
                Req<C> r = it.next();
                if (r.result.isDone()) {
                    it.remove();
                    releaseWaiter();
                    if (r.result.isCancelled()) {
                        cancelled.incrementAndGet();
                    }
                }
            }
        }

        private boolean releaseTicketIfIdle(long key, int x, int z) {
            if (port.hasPluginTicket(x, z) || !heldTickets.contains(key)) {
                heldTickets.remove(key);
                return true;
            }
            if (port.setTicket(x, z, false)) {
                heldTickets.remove(key);
                return true;
            }
            return false;
        }

        private void completeOk(Req<C> r, C value) {
            if (r.result.complete(value)) {
                completed.incrementAndGet();
                recordLatency(r.enqueuedNs);
            } else if (r.result.isCancelled()) {
                cancelled.incrementAndGet();
            }
        }

        boolean hasActive(long key) {
            return waiting.containsKey(key) || queued.containsKey(key);
        }

        boolean isIdle() {
            return waiting.isEmpty() && queued.isEmpty() && inbox.isEmpty();
        }

        /** Marks closed and cancels every queued/waiting/inbox future; safe on owner thread. */
        void shutdown(boolean releaseTickets) {
            closed.set(true);
            var err = new CancellationException("Server is shutting down");
            drainInboxWithError(err);
            for (var e : queued.entrySet()) {
                for (Req<C> r : e.getValue()) {
                    releaseWaiter();
                    r.result.completeExceptionally(err);
                }
            }
            queued.clear();
            queueOrder.clear();
            for (Iterator<Map.Entry<Long, List<Req<C>>>> it = waiting.entrySet().iterator(); it.hasNext(); ) {
                var e = it.next();
                long key = e.getKey();
                for (Req<C> r : e.getValue()) {
                    releaseWaiter();
                    r.result.completeExceptionally(err);
                }
                if (releaseTickets) {
                    try {
                        releaseTicketIfIdle(key, (int) (key >> 32), (int) key);
                    } catch (RuntimeException ex) {
                        port.logError("Failed releasing chunk ticket during shutdown", ex);
                    }
                }
                it.remove();
            }
            heldTickets.clear();
        }

        private void shutdownOwner() {
            shutdown(true);
        }

        Stats stats() {
            long p50 = 0, p95 = 0, p99 = 0, max;
            synchronized (ring) {
                max = maxMs;
                if (ringLen > 0) {
                    long[] copy = Arrays.copyOf(ring, ringLen);
                    Arrays.sort(copy);
                    p50 = percentile(copy, 0.50);
                    p95 = percentile(copy, 0.95);
                    p99 = percentile(copy, 0.99);
                }
            }
            return new Stats(
                    waiting.size(),
                    queued.size(),
                    pendingCount.get(),
                    completed.get(),
                    cancelled.get(),
                    rejected.get(),
                    failed.get(),
                    p50,
                    p95,
                    p99,
                    max);
        }

        private static long percentile(long[] sorted, double p) {
            int idx = (int) Math.ceil(p * sorted.length) - 1;
            return sorted[Math.max(0, Math.min(sorted.length - 1, idx))];
        }
    }

    private record StateCheck(VWorld world, int x, int z, CompletableFuture<ChunkGenerationState> result) {}

    private final int world;
    private final Engine<org.bukkit.Chunk> engine;
    private final ConcurrentLinkedQueue<StateCheck> checks = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean checksScheduled = new AtomicBoolean();
    /** Chunks with plugin tickets and the plugins holding them (the global owner, or the world while it ticks). */
    private final Map<Long, Set<org.bukkit.plugin.Plugin>> pluginTickets = new HashMap<>();

    private ChunkLoads(int world) {
        this.world = world;
        this.engine = new Engine<>(new NativePort(world), MAX_IN_FLIGHT, MAX_WAITING);
    }

    private final class NativePort implements Port<org.bukkit.Chunk> {
        private final int worldId;

        NativePort(int worldId) {
            this.worldId = worldId;
        }

        @Override
        public boolean isLoaded(int x, int z) {
            return loaded(x, z);
        }

        @Override
        public boolean isGenerated(int x, int z) {
            VWorld w = Layer.server == null ? null : Layer.server.world(worldId);
            return w != null && w.isChunkGenerated(x, z);
        }

        @Override
        public boolean setTicket(int x, int z, boolean add) {
            return ticket(worldId, x, z, add) == SoulCore.status.OK;
        }

        @Override
        public boolean loadSync(int x, int z) {
            return NativeAccess.loadChunk(worldId, x, z);
        }

        @Override
        public org.bukkit.Chunk chunk(int x, int z) {
            return VChunk.create(Layer.server.world(worldId), x, z);
        }

        @Override
        public boolean hasPluginTicket(int x, int z) {
            return pluginTickets.containsKey(key(x, z));
        }

        @Override
        public void scheduleMain(Runnable task) {
            ((VServer) org.bukkit.Bukkit.getServer()).scheduler.onMain(task);
        }

        @Override
        public void logError(String message, Throwable error) {
            RepeatedErrors.log(SoulCore.log_level.ERROR, message, error);
        }
    }

    private static ChunkLoads of(int world) {
        return WORLDS.computeIfAbsent(world, ChunkLoads::new);
    }

    private static long key(int x, int z) {
        return ((long) x << 32) | (z & 0xFFFFFFFFL);
    }

    static CompletableFuture<org.bukkit.Chunk> request(VWorld world, int x, int z, boolean generate) {
        return of(world.id).engine.request(x, z, generate);
    }

    static void callback(
            VWorld world,
            int x,
            int z,
            boolean generate,
            Consumer<? super org.bukkit.Chunk> callback) {
        var result = new CompletableFuture<org.bukkit.Chunk>();
        result.whenComplete((chunk, err) -> {
            if (err != null) {
                RepeatedErrors.log(SoulCore.log_level.ERROR, "Chunk load or callback failed at " + x + ", " + z, err);
                return;
            }
            // Paper contract: chunk load callbacks always run on the main/global owner thread.
            if (Ctx.mine()) {
                callback.accept(chunk);
            } else if (Layer.server != null && !Layer.server.stopping) {
                Layer.server.scheduler.onMain(() -> callback.accept(chunk));
            }
        });
        enqueue(world, x, z, generate, result);
    }

    static void enqueue(VWorld world, int x, int z, boolean generate, CompletableFuture<org.bukkit.Chunk> result) {
        of(world.id).engine.enqueue(x, z, generate, result);
    }

    /** Closes all per-world async chunk engines and cancels pending futures cleanly. */
    static void shutdown(boolean releaseTickets) {
        for (ChunkLoads loads : WORLDS.values()) {
            for (StateCheck c; (c = loads.checks.poll()) != null; ) {
                c.result.completeExceptionally(new CancellationException("Server is shutting down"));
            }
            loads.engine.shutdown(releaseTickets);
        }
        WORLDS.clear();
    }

    static String summaryLine() {
        if (WORLDS.isEmpty()) {
            return "chunks async: idle (maxInFlight=" + MAX_IN_FLIGHT + ", maxWaiting=" + MAX_WAITING + ")";
        }
        int inFlight = 0, queued = 0, waiters = 0;
        long done = 0, cancelled = 0, rejected = 0, failed = 0, p50 = 0, p95 = 0, p99 = 0, max = 0;
        for (ChunkLoads loads : WORLDS.values()) {
            Stats s = loads.engine.stats();
            inFlight += s.inFlight;
            queued += s.queued;
            waiters += s.pendingWaiters;
            done += s.completed;
            cancelled += s.cancelled;
            rejected += s.rejected;
            failed += s.failed;
            p50 = Math.max(p50, s.p50Ms);
            p95 = Math.max(p95, s.p95Ms);
            p99 = Math.max(p99, s.p99Ms);
            max = Math.max(max, s.maxMs);
        }
        return new Stats(inFlight, queued, waiters, done, cancelled, rejected, failed, p50, p95, p99, max).format();
    }

    static List<String> statusLines() {
        List<String> out = new ArrayList<>();
        out.add("async chunk config: maxInFlight=" + MAX_IN_FLIGHT + ", maxWaiting=" + MAX_WAITING);
        if (WORLDS.isEmpty()) {
            out.add("no worlds with async chunk activity");
            return out;
        }
        for (var e : WORLDS.entrySet()) {
            out.add("world " + e.getKey() + ": " + e.getValue().engine.stats().format());
        }
        return out;
    }

    /**
     * A plugin adds (or removes) its ticket on a chunk: true when the plugin's ticket was added
     * (removed), false when it already held one (held none) or the server refuses it. The
     * layer's server ticket stays while any plugin holds one.
     */
    static boolean pluginTicket(VWorld world, int x, int z, org.bukkit.plugin.Plugin plugin, boolean add) {
        // as Paper: adding checks its argument, removing dereferences it
        if (plugin == null && add) {
            throw new IllegalArgumentException("null plugin");
        }
        java.util.Objects.requireNonNull(plugin, "plugin");
        ChunkLoads loads = of(world.id);
        long key = key(x, z);
        Set<org.bukkit.plugin.Plugin> holders = loads.pluginTickets.get(key);
        if (add) {
            if (holders != null) {
                return holders.add(plugin);
            }
            if (!loads.engine.hasActive(key) && ticket(world.id, x, z, true) != SoulCore.status.OK) {
                return false;
            }
            holders = new HashSet<>(2);
            holders.add(plugin);
            loads.pluginTickets.put(key, holders);
            return true;
        }
        if (!loads.release(key, holders, plugin)) return false;
        if (holders.isEmpty()) loads.pluginTickets.remove(key);
        return true;
    }

    private boolean release(long key, Set<org.bukkit.plugin.Plugin> holders, org.bukkit.plugin.Plugin plugin) {
        if (holders == null || !holders.contains(plugin)) return false;
        if (holders.size() == 1
                && !engine.hasActive(key)
                && ticket(world, (int) (key >> 32), (int) key, false) != SoulCore.status.OK) {
            return false;
        }
        return holders.remove(plugin);
    }

    /** The plugins holding a ticket on a chunk. */
    static Set<org.bukkit.plugin.Plugin> pluginTickets(VWorld world, int x, int z) {
        Set<org.bukkit.plugin.Plugin> holders = of(world.id).pluginTickets.get(key(x, z));
        return holders == null ? Set.of() : Set.copyOf(holders);
    }

    /** The chunks of a world each plugin holds a ticket on, as Paper's {@code World.getPluginChunkTickets}. */
    static Map<org.bukkit.plugin.Plugin, java.util.Collection<org.bukkit.Chunk>> pluginTickets(VWorld world) {
        Map<org.bukkit.plugin.Plugin, java.util.Collection<org.bukkit.Chunk>> out = new HashMap<>();
        for (var e : of(world.id).pluginTickets.entrySet()) {
            org.bukkit.Chunk chunk = VChunk.create(world, (int) (e.getKey() >> 32), (int) (long) e.getKey());
            for (org.bukkit.plugin.Plugin p : e.getValue()) {
                out.computeIfAbsent(p, k -> new ArrayList<>()).add(chunk);
            }
        }
        return out;
    }

    /** Removes every ticket a plugin holds in a world (all worlds for {@code world == null}), as when it is disabled. */
    static void dropPlugin(VWorld world, org.bukkit.plugin.Plugin plugin) {
        for (ChunkLoads loads : WORLDS.values()) {
            if (world != null && loads.world != world.id) {
                continue;
            }
            for (Iterator<Map.Entry<Long, Set<org.bukkit.plugin.Plugin>>> it =
                            loads.pluginTickets.entrySet().iterator();
                    it.hasNext(); ) {
                var e = it.next();
                if (e.getValue().contains(plugin)) {
                    if (!loads.release(e.getKey(), e.getValue(), plugin)) {
                        throw new IllegalStateException("Cannot release plugin chunk ticket");
                    }
                    if (e.getValue().isEmpty()) it.remove();
                }
            }
        }
    }

    private static int ticket(int world, int x, int z, boolean add) {
        org.openbukkit.jvm.Native.scratch();
        return SoulChunks.set_ticket(Ctx.current(), Api.world(world), x, z, add ? 1 : 0);
    }

    private boolean loaded(int x, int z) {
        var s = org.openbukkit.jvm.Native.scratch();
        MemorySegment out = s.alloc(4);
        Ctx.check(SoulChunks.state(Ctx.current(), Api.world(world), x, z, out), "Chunk state");
        return out.get(java.lang.foreign.ValueLayout.JAVA_INT, 0) != SoulChunks.chunk_state.UNLOADED;
    }

    private void scheduleChecks() {
        if (checksScheduled.compareAndSet(false, true)) {
            try {
                ((VServer) org.bukkit.Bukkit.getServer()).scheduler.onMain(this::pumpChecks);
            } catch (RuntimeException e) {
                checksScheduled.set(false);
                for (StateCheck c; (c = checks.poll()) != null; ) {
                    c.result.completeExceptionally(e);
                }
            }
        }
    }

    private void pumpChecks() {
        checksScheduled.set(false);
        for (StateCheck c; (c = checks.poll()) != null; ) {
            try {
                check(c);
            } catch (RuntimeException e) {
                c.result.completeExceptionally(e);
            }
        }
        if (!checks.isEmpty()) {
            scheduleChecks();
        }
    }

    /**
     * Paper's chunk generation state: generated for a full chunk (loaded, or saved full),
     * partial for one saved during its generation, not generated for one never saved. Read from
     * the chunk's saved record off the world's thread, in either world format.
     */
    static CompletableFuture<ChunkGenerationState> generationState(VWorld world, int x, int z) {
        var result = new CompletableFuture<ChunkGenerationState>();
        ChunkLoads loads = of(world.id);
        loads.checks.add(new StateCheck(world, x, z, result));
        loads.scheduleChecks();
        return result;
    }

    private void check(StateCheck c) {
        if (loaded(c.x, c.z)) {
            c.result.complete(ChunkGenerationState.GENERATED);
            return;
        }
        read(c.world, c.x, c.z, ChunkLoads::state, c.result);
    }

    static <T> void read(
            VWorld world, int x, int z, java.util.function.Function<byte[], T> decode, CompletableFuture<T> result) {
        try {
            long handle = NativeAccess.chunkCapture(world, x, z);
            CHUNK_READS.execute(() -> {
                try {
                    result.complete(decode.apply(NativeAccess.chunkCaptureNbt(handle)));
                } catch (RuntimeException | Error e) {
                    result.completeExceptionally(e);
                }
            });
        } catch (RuntimeException e) {
            result.completeExceptionally(e);
        }
    }

    /** {@link #generationState} for a caller that waits: on the world's owner it reads the record itself. */
    static ChunkGenerationState generationStateNow(VWorld world, int x, int z) {
        if (Ctx.asyncTask())
            return Layer.server.scheduler.onWorldAndWait(world.id, () -> generationStateNow(world, x, z));
        if (world.isChunkLoaded(x, z)) return ChunkGenerationState.GENERATED;
        var result = new CompletableFuture<ChunkGenerationState>();
        read(world, x, z, ChunkLoads::state, result);
        return result.join();
    }

    static long inhabitedTime(VWorld world, int x, int z) {
        if (Ctx.asyncTask()) return Layer.server.scheduler.onWorldAndWait(world.id, () -> inhabitedTime(world, x, z));
        var result = new CompletableFuture<Long>();
        read(world, x, z, ChunkLoads::inhabitedTime, result);
        return result.join();
    }

    private static long inhabitedTime(byte[] nbt) {
        if (nbt == null) return 0L;
        try {
            return topLevelLong(new DataInputStream(new ByteArrayInputStream(nbt)), "InhabitedTime");
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The required long entry of the root compound. */
    private static long topLevelLong(DataInputStream in, String name) throws IOException {
        if (in.readByte() != 10) {
            throw new IOException("Invalid chunk root");
        }
        in.skipNBytes(in.readUnsignedShort());
        for (int type; (type = in.readByte()) != 0; ) {
            String key = in.readUTF();
            if (type == 4 && key.equals(name)) {
                return in.readLong();
            }
            skip(in, type);
        }
        throw new IOException("Missing " + name);
    }

    /** The state of a saved chunk record (Vanilla's chunk NBT; null when never saved). */
    private static ChunkGenerationState state(byte[] nbt) {
        if (nbt == null) {
            return ChunkGenerationState.NOT_GENERATED;
        }
        String status;
        try {
            status = chunkStatus(new DataInputStream(new ByteArrayInputStream(nbt)));
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
        return switch (status.startsWith("minecraft:") ? status.substring(10) : status) {
            case "full" -> ChunkGenerationState.GENERATED;
            case "empty",
                    "structure_starts",
                    "structure_references",
                    "noise_biomes",
                    "biomes",
                    "terrain",
                    "features",
                    "initialize_light",
                    "light",
                    "spawn" -> ChunkGenerationState.PARTIAL;
            default -> throw new IllegalStateException("Unknown chunk status " + status);
        };
    }

    private static String chunkStatus(DataInputStream in) throws IOException {
        if (in.readByte() != 10) throw new IOException("Invalid chunk root");
        in.skipNBytes(in.readUnsignedShort());
        String legacy = null;
        for (int type; (type = in.readByte()) != 0; ) {
            String key = in.readUTF();
            if (key.equals("status")) {
                if (type != 8) throw new IOException("Invalid chunk status");
                return in.readUTF();
            }
            if (type == 8 && key.equals("Status")) legacy = in.readUTF();
            else skip(in, type);
        }
        if (legacy == null) throw new IOException("Missing chunk status");
        return legacy;
    }

    /** Skips the payload of a binary NBT tag. */
    private static void skip(DataInputStream in, int type) throws IOException {
        switch (type) {
            case 1 -> in.skipNBytes(1);
            case 2 -> in.skipNBytes(2);
            case 3, 5 -> in.skipNBytes(4);
            case 4, 6 -> in.skipNBytes(8);
            case 7 -> in.skipNBytes(in.readInt());
            case 8 -> in.skipNBytes(in.readUnsignedShort());
            case 9 -> {
                int element = in.readByte();
                for (int i = in.readInt(); i > 0; i--) {
                    skip(in, element);
                }
            }
            case 10 -> {
                for (int t; (t = in.readByte()) != 0; ) {
                    in.skipNBytes(in.readUnsignedShort());
                    skip(in, t);
                }
            }
            case 11 -> in.skipNBytes(4L * in.readInt());
            case 12 -> in.skipNBytes(8L * in.readInt());
            default -> throw new IOException("Unknown NBT tag " + type);
        }
    }
}
