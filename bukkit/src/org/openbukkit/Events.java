// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.destroystokyo.paper.profile.PlayerProfile;
import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.invoke.MethodHandle;
import java.net.InetAddress;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Location;
import org.bukkit.block.Block;
import org.bukkit.command.Command;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLoginEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * Native events → Bukkit events. Every native kind some plugin may listen to is subscribed once
 * per Bukkit priority, so Bukkit listeners interleave with native plugins: the listeners of
 * {@code LOWEST} run at the native {@code LOWEST} stage, and so on. The Bukkit event objects of one
 * native event live from its first stage to its {@code MONITOR} stage; after each stage the
 * changes (cancelled, texts, locations) are written back into the native event.
 */
final class Events {
    private Events() {}

    /** Bukkit event class (internal name) → native kind. */
    static final Map<String, Integer> KINDS = WorldEvents.withKinds(
            Map.entry("org/bukkit/event/player/PlayerJoinEvent", HybridEvents.event.PLAYER_JOIN),
            Map.entry("org/bukkit/event/player/PlayerQuitEvent", HybridEvents.event.PLAYER_LEAVE),
            Map.entry("org/bukkit/event/block/BlockBreakEvent", HybridEvents.event.BLOCK_BREAK),
            Map.entry("org/bukkit/event/player/AsyncPlayerPreLoginEvent", PreLogin.KIND),
            Map.entry("com/destroystokyo/paper/event/player/PlayerHandshakeEvent", PreLogin.KIND),
            Map.entry("org/bukkit/event/player/PlayerLoginEvent", HybridEvents.event.PLAYER_LOGIN),
            Map.entry("io/papermc/paper/event/player/PlayerServerFullCheckEvent", HybridEvents.event.PLAYER_LOGIN),
            Map.entry(
                    "io/papermc/paper/event/connection/configuration/AsyncPlayerConnectionConfigureEvent",
                    HybridEvents.event.PLAYER_LOGIN),
            Map.entry("org/bukkit/event/player/AsyncPlayerChatEvent", HybridEvents.event.PLAYER_CHAT),
            Map.entry("io/papermc/paper/event/player/AsyncChatEvent", HybridEvents.event.PLAYER_CHAT),
            Map.entry("io/papermc/paper/event/player/ChatEvent", HybridEvents.event.PLAYER_CHAT),
            Map.entry("io/papermc/paper/event/player/AsyncChatDecorateEvent", HybridEvents.event.PLAYER_CHAT),
            Map.entry("org/bukkit/event/player/PlayerChatEvent", HybridEvents.event.PLAYER_CHAT),
            Map.entry("org/bukkit/event/player/PlayerCommandPreprocessEvent", HybridEvents.event.PLAYER_COMMAND),
            Map.entry("io/papermc/paper/event/player/AsyncChatCommandDecorateEvent", HybridEvents.event.PLAYER_COMMAND),
            Map.entry("org/bukkit/event/player/PlayerTeleportEvent", HybridEvents.event.PLAYER_TELEPORT),
            Map.entry("org/bukkit/event/player/PlayerRespawnEvent", HybridEvents.event.PLAYER_RESPAWN),
            Map.entry("com/destroystokyo/paper/event/player/PlayerPostRespawnEvent", HybridEvents.event.PLAYER_RESPAWN),
            Map.entry("org/bukkit/event/entity/ArrowBodyCountChangeEvent", HybridEvents.event.PLAYER_RESPAWN),
            Map.entry("org/bukkit/event/player/PlayerChangedWorldEvent", HybridEvents.event.PLAYER_CHANGE_WORLD),
            Map.entry("org/bukkit/event/world/AsyncStructureSpawnEvent", StructureEvents.KIND),
            Map.entry("org/bukkit/event/world/AsyncStructureGenerateEvent", StructureEvents.KIND));

    /** True while Bukkit listeners of a menu event run: menu changes they make wait for the next tick. */
    static boolean inMenuEvent;

    /** How many native events are being dispatched right now (nested events count each). */
    static int depth;

    /** Kinds subscribed (at load, and later for listeners registered at run time). */
    static final Set<Integer> subscribed = ConcurrentHashMap.newKeySet();

    private static final Set<Class<?>> warned = ConcurrentHashMap.newKeySet();

    /** Whether the server takes subscriptions after load (events 1.14), from any thread. */
    private static final boolean LATE =
            !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 14).equals(MemorySegment.NULL);

    /** Whether the kinds found at load are subscribed: later listeners subscribe their own kind. */
    private static volatile boolean started;

    private static final EventPriority[] PRIORITIES = EventPriority.values();

    /**
     * Whether the server lets a handler take the rest of its dispatch (events 1.28): when no
     * other plugin's handler comes after it, the first stage runs all six at once, one upcall
     * instead of six.
     */
    private static final boolean TAKES =
            !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 28).equals(MemorySegment.NULL);

    /**
     * Whether the server delivers the neighbour {@code BLOCK_PHYSICS} events of one block
     * change in one call (events 1.29, {@link BlockSystemEvents#physicsBatch}).
     */
    private static final boolean BATCHES =
            !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 29).equals(MemorySegment.NULL);

    /** Events the layer fires itself, without a native event of their own. */
    private static final Set<Class<?>> LAYER_FIRED = Set.of(
            org.bukkit.event.world.WorldInitEvent.class,
            org.bukkit.event.world.WorldLoadEvent.class,
            org.bukkit.event.player.PlayerRegisterChannelEvent.class,
            org.bukkit.event.player.PlayerUnregisterChannelEvent.class,
            com.destroystokyo.paper.event.server.AsyncTabCompleteEvent.class,
            io.papermc.paper.threadedregions.RegionizedServerInitEvent.class,
            com.destroystokyo.paper.event.server.ServerTickStartEvent.class,
            com.destroystokyo.paper.event.server.ServerTickEndEvent.class,
            com.destroystokyo.paper.event.server.ServerExceptionEvent.class,
            com.destroystokyo.paper.event.player.PlayerSetSpawnEvent.class);

    /**
     * A plugin registered a listener: subscribes its native event when no plugin jar named it at
     * load (a class first used at run time), or warns once where the server cannot do that.
     */
    static void listened(Class<?> type) {
        ServerTicks.listened(type);
        Integer kind = KINDS.get(type.getName().replace('.', '/'));
        if (kind != null && LATE && started && !subscribed.contains(kind)) {
            subscribeLate(kind);
        }
        if (kind != null && !subscribed.contains(kind) && warned.add(type)) {
            Native.log(
                    HybridCore.log_level.WARN,
                    type.getSimpleName() + " listeners registered at run time get no events: "
                            + "the event was not found in any plugin jar at load");
        } else if (kind == null
                && !ServerPackets.CLASSES.contains(type.getName().replace('.', '/'))
                && !ClientEvents.FIRED.contains(type)
                && warned.add(type)
                && !type.getName().startsWith("org.bukkit.event.server")
                && !LAYER_FIRED.contains(type)
                && (type.getName().startsWith("org.bukkit.")
                        || type.getName().startsWith("io.papermc.")
                        || type.getName().startsWith("com.destroystokyo."))) {
            // A protection plugin that relies on an event that never comes protects nothing.
            boolean protection =
                    PROTECTION.contains(type.getName()) || type.getName().startsWith("org.bukkit.event.hanging.");
            Native.log(
                    protection ? HybridCore.log_level.WARN : HybridCore.log_level.DEBUG,
                    "Event " + type.getName() + " is not delivered by the server yet"
                            + (protection ? ": what a plugin protects with it stays open" : ""));
            undelivered++;
            undeliveredNames.add(type.getName());
        }
    }

    /** Events protection plugins rely on: when one is not delivered, the warning says so. */
    private static final Set<String> PROTECTION = Set.of(
            "org.bukkit.event.player.PlayerPickupArrowEvent",
            "org.bukkit.event.block.BlockDropItemEvent",
            "org.bukkit.event.player.PlayerHarvestBlockEvent",
            "org.bukkit.event.entity.AreaEffectCloudApplyEvent",
            "org.bukkit.event.entity.EntityInteractEvent",
            "org.bukkit.event.player.PlayerEditBookEvent",
            "org.bukkit.event.player.PlayerBucketEntityEvent",
            "org.bukkit.event.entity.EntityPlaceEvent",
            "org.bukkit.event.player.PlayerArmorStandManipulateEvent",
            "org.bukkit.event.player.PlayerDropItemEvent",
            "org.bukkit.event.entity.LingeringPotionSplashEvent",
            "io.papermc.paper.event.player.PlayerOpenSignEvent");

    /** How many event classes plugins listen to that the layer does not deliver. */
    private static int undelivered;

    /** Event classes plugins listen to that the layer does not deliver. */
    private static final java.util.List<String> undeliveredNames = new java.util.ArrayList<>();

    /** Once the plugins are enabled: one line for the events they listen to that never come. */
    static void reportUndelivered() {
        if (undelivered > 0) {
            String names = String.join(", ", undeliveredNames);
            Native.log(
                    HybridCore.log_level.INFO,
                    undelivered + " event type(s) the plugins listen to are not delivered by "
                            + "the server yet: " + names);
            undelivered = 0;
            undeliveredNames.clear();
        }
    }

    /** Subscribes a kind (and the kinds it implies) after load. */
    private static synchronized void subscribeLate(int kind) {
        Set<Integer> kinds = new HashSet<>(Set.of(kind));
        WorldEvents.implied(kinds);
        kinds.removeAll(subscribed);
        subscribe(kinds);
    }

    /**
     * Subscribes the kinds once per Bukkit priority, {@code MONITOR} first: a native event fired
     * on another thread while a late subscription is under way never sees a {@code LOWEST} stage
     * (which creates the Bukkit side) without its {@code MONITOR} stage (which ends it).
     */
    static synchronized void subscribe(Set<Integer> kinds) {
        started = true;
        var upcall = Native.upcall(Events.class, "event", HybridEvents.Fn.EventFn);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment spec = arena.allocate(HybridEvents.SubscribeSpec.LAYOUT);
            MemorySegment out = arena.allocate(JAVA_LONG);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.size, (int) HybridEvents.SubscribeSpec.SIZE);
            // Events fired by a plugin's own action (spawning, an explosion) reach the listeners
            // at once, nested, as in Bukkit.
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.flags, HybridEvents.subscribe_flag.NESTED);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.run, upcall);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.drop, MemorySegment.NULL);
            kinds:
            for (int kind : kinds) {
                if (kind == HybridEvents.event.PLAYER_PRE_LOGIN && PreLogin.SUPPORTED) {
                    if (PreLogin.subscribe()) {
                        subscribed.add(kind);
                    }
                    continue;
                }
                if (kind == StructureEvents.KIND) {
                    if (StructureEvents.subscribe()) {
                        subscribed.add(kind);
                    }
                    continue;
                }
                spec.set(JAVA_INT, HybridEvents.SubscribeSpec.kind, kind);
                spec.set(
                        JAVA_INT,
                        HybridEvents.SubscribeSpec.flags,
                        kind == HybridEvents.event.BLOCK_PHYSICS && BATCHES
                                ? HybridEvents.subscribe_flag.NESTED | HybridEvents.subscribe_flag.BATCH
                                : HybridEvents.subscribe_flag.NESTED);
                for (int i = PRIORITIES.length - 1; i >= 0; i--) {
                    EventPriority p = PRIORITIES[i];
                    spec.set(JAVA_INT, HybridEvents.SubscribeSpec.priority, nativePriority(kind, p));
                    spec.set(ADDRESS, HybridEvents.SubscribeSpec.user, MemorySegment.ofAddress(p.ordinal()));
                    int status = HybridEvents.subscribe(Native.plugin, spec, out);
                    if (status != HybridCore.status.OK && p == EventPriority.MONITOR) {
                        // An event of a newer server than this one, or one the server never fires
                        // (UNSUPPORTED, events 1.25): its Bukkit events never come.
                        Native.log(
                                HybridCore.log_level.DEBUG,
                                "The server does not deliver native event " + kind
                                        + (status == HybridCore.status.UNSUPPORTED ? " (it never fires it)" : ""));
                        continue kinds;
                    }
                    Ctx.check(status, "subscribe");
                }
                subscribed.add(kind);
            }
        }
    }

    private static int nativePriority(int kind, EventPriority p) {
        return switch (p) {
            case LOWEST -> HybridCore.priority.LOWEST;
            case LOW -> HybridCore.priority.LOW;
            case NORMAL -> HybridCore.priority.NORMAL;
            case HIGH -> HybridCore.priority.HIGH;
            case HIGHEST -> HybridCore.priority.HIGHEST;
            // Block break listeners still replace drops here. Finish before read-only native monitors.
            case MONITOR ->
                kind == HybridEvents.event.BLOCK_BREAK ? HybridCore.priority.MONITOR - 1 : HybridCore.priority.MONITOR;
        };
    }

    /** The Bukkit side of one native event, alive from its first to its last stage. */
    abstract static class State {
        final MemorySegment header;

        State(MemorySegment header) {
            this.header = header;
        }

        /** Runs the listeners of one priority and writes the changes back. */
        abstract void stage(EventPriority p);

        /** After the {@code MONITOR} stage. */
        void done() {}

        /**
         * Runs every stage in one call, as the six upcalls would, then {@link #done}: the
         * {@code MONITOR} stage cannot change whether it is cancelled, as the server keeps it
         * for monitors.
         */
        void allStages() {
            for (EventPriority p : PRIORITIES) {
                if (p == EventPriority.MONITOR) {
                    int cancelled = header.get(JAVA_INT, HybridCore.EventHeader.cancelled);
                    stage(p);
                    header.set(JAVA_INT, HybridCore.EventHeader.cancelled, cancelled);
                } else {
                    stage(p);
                }
            }
            done();
        }

        boolean cancelled() {
            return header.get(JAVA_INT, HybridCore.EventHeader.cancelled) != 0;
        }

        void cancel(boolean on) {
            header.set(JAVA_INT, HybridCore.EventHeader.cancelled, on ? 1 : 0);
        }
    }

    private static final Map<Long, State> STATES = new HashMap<>();

    private static int event(MemorySegment user, MemorySegment ctx, MemorySegment header) {
        MemorySegment previous = Ctx.current();
        Ctx.set(lentByCaller(previous, header) ? previous : ctx);
        Native.epoch++;
        EventPriority priority = PRIORITIES[(int) user.address()];
        long key = header.address();
        depth++;
        try {
            State state = STATES.get(key);
            if (state == null) {
                if (priority != EventPriority.LOWEST) {
                    return HybridCore.status.OK;
                }
                if (header.reinterpret(HybridCore.EventHeader.SIZE).get(JAVA_INT, HybridCore.EventHeader.kind)
                        == HybridEvents.event.BLOCK_PHYSICS_BATCH) {
                    // Every stage of every entry runs here; later stages, if they come, find no state.
                    take(ctx);
                    BlockSystemEvents.physicsBatch(header);
                    return HybridCore.status.OK;
                }
                state = create(header);
                if (state == null) {
                    // Nothing to fire: the later stages need not come.
                    take(ctx);
                    return HybridCore.status.OK;
                }
                if (take(ctx)) {
                    state.allStages();
                    return HybridCore.status.OK;
                }
                STATES.put(key, state);
            }
            state.stage(priority);
            if (priority == EventPriority.MONITOR) {
                STATES.remove(key);
                state.done();
            }
        } catch (Throwable t) {
            STATES.remove(key);
            Native.log(HybridCore.log_level.ERROR, "Event dispatch failed: " + Native.trace(t));
        } finally {
            depth--;
            if (depth == 0) {
                // the queued writes of this event were checked within its stages
                NativeAccess.eventStarts();
            }
            Ctx.set(previous);
            Native.epoch++;
        }
        return HybridCore.status.OK;
    }

    /** Whether the server skips the layer's later stages of the running dispatch (see {@link #TAKES}). */
    private static boolean take(MemorySegment ctx) {
        if (!TAKES) {
            return false;
        }
        MemorySegment out = Native.scratch().reset().alloc(4);
        return HybridEvents.take_stages(Native.plugin, ctx, out) == HybridCore.status.OK && out.get(JAVA_INT, 0) != 0;
    }

    /**
     * A kick a plugin asked for ({@code Player.kickPlayer} in a task or listener) fires its
     * {@code PlayerKickEvent} inside that call, without a world: its listeners read the world
     * through the caller's context, which still owns it (Paper fires it on the main thread,
     * where they may).
     */
    private static boolean lentByCaller(MemorySegment previous, MemorySegment header) {
        return !previous.equals(MemorySegment.NULL)
                && header.reinterpret(HybridCore.EventHeader.SIZE).get(JAVA_INT, HybridCore.EventHeader.kind)
                        == HybridEvents.event.PLAYER_KICK;
    }

    private static State create(MemorySegment header) {
        int kind = header.reinterpret(HybridCore.EventHeader.SIZE).get(JAVA_INT, HybridCore.EventHeader.kind);
        return switch (kind) {
            case HybridEvents.event.PLAYER_LOGIN -> new Login(header.reinterpret(HybridEvents.LoginEvent.SIZE));
            case HybridEvents.event.PLAYER_JOIN -> new Join(header.reinterpret(HybridEvents.PlayerJoinEvent.SIZE));
            case HybridEvents.event.PLAYER_LEAVE -> Quit.of(header.reinterpret(HybridEvents.PlayerJoinEvent.SIZE));
            case HybridEvents.event.PLAYER_CHAT -> Chat.of(header.reinterpret(HybridEvents.PlayerTextEvent.SIZE));
            case HybridEvents.event.PLAYER_COMMAND -> CommandLine.of(header.reinterpret(HybridEvents.PlayerTextEvent.SIZE));
            case HybridEvents.event.BLOCK_BREAK -> BreakBlock.of(header.reinterpret(HybridEvents.PlayerBlockEvent.SIZE));
            case HybridEvents.event.PLAYER_TELEPORT ->
                Teleport.of(header.reinterpret(HybridEvents.PlayerTeleportEvent.SIZE));
            case HybridEvents.event.PLAYER_RESPAWN -> Respawn.of(header.reinterpret(HybridEvents.PlayerWorldEvent.SIZE));
            case HybridEvents.event.PLAYER_CHANGE_WORLD ->
                ChangedWorld.of(header.reinterpret(HybridEvents.PlayerWorldEvent.SIZE));
            case HybridEvents.event.PLAYER_PLUGIN_MESSAGE ->
                PluginMessage.of(header.reinterpret(HybridEvents.PluginMessageEvent.SIZE));
            case HybridEvents.event.PAPER_COMMAND_REGISTERED ->
                PaperEvents.commandRegistered(header.reinterpret(HybridEvents.CommandRegisteredEvent.SIZE));
            case HybridEvents.event.PAPER_ASYNC_PLAYER_SEND_SUGGESTIONS ->
                PaperEvents.asyncPlayerSendSuggestions(
                        header.reinterpret(HybridEvents.AsyncPlayerSendSuggestionsEvent.SIZE));
            case HybridEvents.event.PAPER_PLAYER_FLOWER_POT_MANIPULATE ->
                PaperEvents.flowerPotManipulate(
                        header.reinterpret(HybridEvents.PlayerFlowerPotManipulateEvent.SIZE));
            default -> WorldEvents.create(kind, header);
        };
    }

    // ----- Helpers

    static String str(MemorySegment rec, long offset) {
        return Native.string(rec.asSlice(offset, HybridCore.Str.SIZE));
    }

    static UUID uuid(MemorySegment rec, long offset) {
        return Native.uuid(rec.asSlice(offset, HybridCore.Uuid.SIZE));
    }

    /** Text setters by address; the login threads set texts too ({@link PreLogin}). */
    private static final Map<Long, MethodHandle> TEXT_SETTERS = new java.util.concurrent.ConcurrentHashMap<>();

    /** Writes a text through a native {@code TextOut}. */
    static void setText(MemorySegment out, String text, int format) {
        if (out.equals(MemorySegment.NULL)) {
            return;
        }
        MemorySegment rec = out.reinterpret(HybridCore.TextOut.SIZE);
        long fn = rec.get(ADDRESS, HybridCore.TextOut.set).address();
        MethodHandle set = TEXT_SETTERS.computeIfAbsent(
                fn, a -> Native.LINKER.downcallHandle(MemorySegment.ofAddress(a), HybridCore.Fn.TextSetFn));
        try (Arena arena = Arena.ofConfined()) {
            byte[] bytes = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
            MemorySegment str = arena.allocate(HybridCore.Str.LAYOUT);
            str.set(ADDRESS, HybridCore.Str.ptr, arena.allocateFrom(java.lang.foreign.ValueLayout.JAVA_BYTE, bytes));
            str.set(JAVA_LONG, HybridCore.Str.len, bytes.length);
            set.invokeExact(rec.get(ADDRESS, HybridCore.TextOut.state), str, format);
        } catch (Throwable t) {
            throw Native.rethrow(t);
        }
    }

    static Component fromJson(String json) {
        if (json.isEmpty()) {
            return Component.empty();
        }
        try {
            return GsonComponentSerializer.gson().deserialize(json);
        } catch (RuntimeException e) {
            return Component.text(json);
        }
    }

    static String legacy(Component c) {
        return LegacyComponentSerializer.legacySection().serialize(c);
    }

    /** The world index of a {@code WorldHandle} field. */
    static int worldIndex(MemorySegment rec, long offset) {
        return rec.get(JAVA_INT, offset + HybridCore.WorldHandle.index);
    }

    /** The world of a {@code WorldHandle} field; null when it is not loaded. */
    static VWorld world(MemorySegment rec, long offset) {
        return Layer.server.world(worldIndex(rec, offset));
    }

    static Location location(MemorySegment loc, long offset) {
        VWorld world = world(loc, offset + HybridCore.Location.world);
        return new Location(
                world,
                loc.get(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.x),
                loc.get(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.y),
                loc.get(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.z),
                loc.get(JAVA_FLOAT, offset + HybridCore.Location.yaw),
                loc.get(JAVA_FLOAT, offset + HybridCore.Location.pitch));
    }

    static void writeLocation(MemorySegment rec, long offset, Location l) {
        long handle = Api.handle(l.getWorld() instanceof VWorld w ? w.id : 0);
        rec.set(JAVA_INT, offset + HybridCore.Location.world + HybridCore.WorldHandle.index, Native.index(handle));
        rec.set(JAVA_INT, offset + HybridCore.Location.world + HybridCore.WorldHandle.generation, (int) (handle >>> 32));
        rec.set(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.x, l.getX());
        rec.set(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.y, l.getY());
        rec.set(JAVA_DOUBLE, offset + HybridCore.Location.pos + HybridCore.Vec3.z, l.getZ());
        rec.set(JAVA_FLOAT, offset + HybridCore.Location.yaw, l.getYaw());
        rec.set(JAVA_FLOAT, offset + HybridCore.Location.pitch, l.getPitch());
    }

    static boolean listens(Class<? extends Event> type) {
        return VPluginManager.handlers(type).getRegisteredListeners().length > 0;
    }

    // ----- Login: AsyncPlayerPreLoginEvent (whole, first), then PlayerLoginEvent per priority

    private static final class Login extends State {
        private final PlayerLoginEvent login;
        private final PlayerProfile profile;
        private final InetAddress inet;
        /** A pre-login event refused the player: final, the later stages run no listener. */
        private boolean preDenied;

        Login(MemorySegment e) {
            super(e);
            UUID id = uuid(e, HybridEvents.LoginEvent.player);
            String name = str(e, HybridEvents.LoginEvent.name);
            String address = str(e, HybridEvents.LoginEvent.address);
            InetAddress inet;
            try {
                inet = InetAddress.getByName(address.isEmpty() ? "127.0.0.1" : address);
            } catch (java.net.UnknownHostException ex) {
                inet = InetAddress.getLoopbackAddress();
            }
            this.inet = inet;
            profile = VProfile.create(id, name);
            boolean refusedBefore = cancelled();
            // With a server that fires the pre-login on its login threads it ran there already.
            if (!PreLogin.async) {
                Component failed = PreLogin.handshake(address.isEmpty() ? "127.0.0.1" : address, PreLogin.hostname(e));
                if (failed != null) {
                    cancel(true);
                    setText(
                            e.get(ADDRESS, HybridEvents.LoginEvent.message_out),
                            Texts.json(failed),
                            HybridCore.text_format.JSON);
                    preDenied = true;
                } else if (listens(AsyncPlayerPreLoginEvent.class)) {
                    Component refused = PreLogin.preLogin(name, inet, id, profile, PreLogin.hostname(e));
                    if (refused != null) {
                        cancel(true);
                        setText(
                                e.get(ADDRESS, HybridEvents.LoginEvent.message_out),
                                Texts.json(refused),
                                HybridCore.text_format.JSON);
                        preDenied = true;
                    }
                }
                ClientEvents.preLogin(this, name, inet, id);
                preDenied |= cancelled() && !refusedBefore;
            }
            VPlayer player = Layer.server.pending(id, name);
            String hostname = PreLogin.hostname(e);
            login = new PlayerLoginEvent(player, hostname.isEmpty() ? address : hostname, inet, inet);
            if (preDenied) {
                // On Paper a refused pre-login ends the login: no later check or event lets it in.
                return;
            }
            ClientEvents.whitelist(this, profile);
            ClientEvents.serverFull(this, profile);
            ClientEvents.validate(this, profile, inet);
            if (cancelled()) {
                int reason = e.get(JAVA_INT, HybridEvents.LoginEvent.reason);
                PlayerLoginEvent.Result result = switch (reason) {
                    case HybridEvents.login_reason.BANNED -> PlayerLoginEvent.Result.KICK_BANNED;
                    case HybridEvents.login_reason.NOT_WHITELISTED -> PlayerLoginEvent.Result.KICK_WHITELIST;
                    case HybridEvents.login_reason.FULL -> PlayerLoginEvent.Result.KICK_FULL;
                    default -> PlayerLoginEvent.Result.KICK_OTHER;
                };
                login.disallow(result, fromJson(str(e, HybridEvents.LoginEvent.message)));
            }
        }

        @Override
        void stage(EventPriority p) {
            if (preDenied) {
                cancel(true);
                return;
            }
            boolean wasAllowed = login.getResult() == PlayerLoginEvent.Result.ALLOWED;
            Component before = login.kickMessage();
            Layer.server.pluginManager.call(login, p);
            // As Paper: the configuration phase's events come after the whole login event.
            if (p == EventPriority.MONITOR && login.getResult() == PlayerLoginEvent.Result.ALLOWED) {
                ClientEvents.initialConfigure(profile, inet);
                Layer.server.linksEvent(profile, inet);
                Layer.server.conductEvent(profile, inet);
            }
            if (p == EventPriority.MONITOR
                    && login.getResult() == PlayerLoginEvent.Result.ALLOWED
                    && listens(
                            io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent
                                    .class)) {
                // Paper's configuration phase comes after the login, before the join
                VConfigConnection connection = new VConfigConnection(profile, inet);
                Layer.server.pluginManager.callEvent(
                        new io.papermc.paper.event.connection.configuration.AsyncPlayerConnectionConfigureEvent(
                                connection));
                if (connection.kick != null) {
                    login.disallow(PlayerLoginEvent.Result.KICK_OTHER, connection.kick);
                }
            }
            boolean allowed = login.getResult() == PlayerLoginEvent.Result.ALLOWED;
            if (allowed != wasAllowed || (!allowed && !before.equals(login.kickMessage()))) {
                cancel(!allowed);
                if (!allowed) {
                    setText(
                            header.get(ADDRESS, HybridEvents.LoginEvent.message_out),
                            Texts.json(login.kickMessage()),
                            HybridCore.text_format.JSON);
                }
            }
        }

        @Override
        void done() {
            if (cancelled()) {
                Layer.server.dropPending(login.getPlayer().getUniqueId());
            }
        }
    }

    // ----- Join and quit

    private static final class Join extends State {
        private final PlayerJoinEvent event;
        private final Component joinDenied;
        private Component message;

        Join(MemorySegment e) {
            super(e);
            UUID id = uuid(e, HybridEvents.PlayerJoinEvent.player);
            String name = str(e, HybridEvents.PlayerJoinEvent.name);
            VWorld world = world(e, HybridEvents.PlayerJoinEvent.world);
            // Run Paper's pre-join validation checks BEFORE adding the player to onlinePlayers,
            // so plugins like AuthMe 6.0.1 do not see the joining player as already online.
            VPlayer prePlayer = Layer.server.joining(id);
            if (prePlayer == null) {
                prePlayer = VPlayer.create(world, id, name);
            }
            joinDenied = ClientEvents.joinChecks(prePlayer);
            VPlayer player = Layer.server.joined(id, name, world);
            try {
                player.getLocation();
            } catch (RuntimeException ex) {
                // not readable here; the first move tells it
            }
            player.resetCompassTarget();
            message = fromJson(str(e, HybridEvents.PlayerJoinEvent.message));
            event = new PlayerJoinEvent(player, message);
            player.registerChannels();
            Layer.server.sendLinks(player);
        }

        @Override
        void stage(EventPriority p) {
            if (p == EventPriority.LOWEST && joinDenied != null) {
                // the player is in already: it leaves with the message right after its join
                Player player = event.getPlayer();
                Layer.server.scheduler.runTask(null, () -> player.kick(joinDenied));
            }
            Layer.server.pluginManager.call(event, p);
            Component now = event.joinMessage();
            if (now != message) {
                message = now;
                setText(
                        header.get(ADDRESS, HybridEvents.PlayerJoinEvent.message_out),
                        now == null ? "" : Texts.json(now),
                        HybridCore.text_format.JSON);
            }
        }

        @Override
        void done() {
            NmsMode.afterJoin(event.getPlayer().getUniqueId());
            VirtualStorage.joined(event.getPlayer().getUniqueId());
            // The command tree of the login went out before the player was known here: Paper sends
            // it (and fires PlayerCommandSendEvent) after the join, so it goes out once more now.
            if (listens(org.bukkit.event.player.PlayerCommandSendEvent.class)
                    || listens(com.destroystokyo.paper.event.brigadier.AsyncPlayerSendCommandsEvent.class)) {
                event.getPlayer().updateCommands();
            }
        }
    }

    /** A plugin message from a client: to the plugins registered for its channel (Bukkit's {@code Messenger}). */
    private static final class PluginMessage extends State {
        private final Player player;
        private final String channel;
        private final byte[] data;

        private PluginMessage(MemorySegment e, Player player, String channel, byte[] data) {
            super(e);
            this.player = player;
            this.channel = channel;
            this.data = data;
        }

        static PluginMessage of(MemorySegment e) {
            Player player = Layer.server.getPlayer(uuid(e, HybridEvents.PluginMessageEvent.player));
            if (player == null) {
                return null;
            }
            MemorySegment bytes = e.asSlice(HybridEvents.PluginMessageEvent.data, HybridCore.Bytes.SIZE);
            long len = bytes.get(JAVA_LONG, HybridCore.Bytes.len);
            byte[] data = bytes.get(ADDRESS, HybridCore.Bytes.ptr)
                    .reinterpret(len)
                    .toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
            return new PluginMessage(e, player, str(e, HybridEvents.PluginMessageEvent.channel), data);
        }

        @Override
        void stage(EventPriority p) {
            if (p != EventPriority.LOWEST) {
                return;
            }
            boolean register = channel.equals("minecraft:register");
            if (register || channel.equals("minecraft:unregister")) {
                // As CraftBukkit: the client names the channels it listens on, NUL-separated; a
                // name that is no channel or one past the limit ends the connection.
                if (!(player instanceof org.bukkit.craftbukkit.entity.CraftPlayer cp)) {
                    return;
                }
                for (String c : new String(data, java.nio.charset.StandardCharsets.UTF_8).split("\0")) {
                    if (c.isEmpty()) {
                        continue;
                    }
                    try {
                        if (register) {
                            cp.addChannel(c);
                        } else {
                            cp.removeChannel(c);
                        }
                    } catch (RuntimeException ex) {
                        String what = register ? "REGISTER" : "UNREGISTER";
                        Layer.server
                                .getLogger()
                                .warning("Couldn't " + what.toLowerCase(java.util.Locale.ROOT) + " a plugin channel of "
                                        + player.getName() + ": " + ex.getMessage());
                        player.kick(net.kyori.adventure.text.Component.text("Invalid payload " + what + "!"));
                        return;
                    }
                }
                return;
            }
            Layer.server.getMessenger().dispatchIncomingMessage(player, channel, data);
        }
    }

    /** Only the quit listeners on the callback thread still have the player's live world view. */
    private static final ScopedValue<VPlayer> QUITTING = ScopedValue.newInstance();

    static boolean quitting(VPlayer player) {
        return Ctx.mine() && QUITTING.isBound() && QUITTING.get() == player;
    }

    private static final class Quit extends State {
        private final PlayerQuitEvent event;
        private final VPlayer player;
        private Component message;

        private Quit(MemorySegment e, VPlayer player) {
            super(e);
            this.player = player;
            message = fromJson(str(e, HybridEvents.PlayerJoinEvent.message));
            event = new PlayerQuitEvent(player, message, PlayerQuitEvent.QuitReason.DISCONNECTED);
            player.snapshotForQuit();
            player.leaving = true;
        }

        static Quit of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerJoinEvent.player));
            return player == null ? null : new Quit(e, player);
        }

        @Override
        void stage(EventPriority p) {
            try {
                ScopedValue.where(QUITTING, player).run(() -> Layer.server.pluginManager.call(event, p));
                Component now = event.quitMessage();
                if (now != message) {
                    message = now;
                    setText(
                            header.get(ADDRESS, HybridEvents.PlayerJoinEvent.message_out),
                            now == null ? "" : Texts.json(now),
                            HybridCore.text_format.JSON);
                }
            } catch (Throwable failure) {
                done();
                throw failure;
            }
        }

        @Override
        void done() {
            if (player.isOnline()) {
                Layer.server.left(player);
            }
        }
    }

    // ----- Chat: AsyncPlayerChatEvent (whole, first), then AsyncChatEvent per priority. A message
    // whose format plugins changed stays the player's chat message with the whole line (like Paper)
    // when every player sees the same line; otherwise it is sent as system messages to its recipients.

    static final class Chat extends State {
        /** {@code HybridEvents.chat_format.CHAT_LINE}: a whole chat line, sent with a raw chat type. */
        private static final int CHAT_LINE = 2;
        /** Whether the server knows {@link #CHAT_LINE} (hybrid.events 1.2; older ones ignore it). */
        private static final boolean CHAT_LINES =
                !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 2).equals(MemorySegment.NULL);

        /** Set while a plugin's {@code Player.chat} runs on this thread: no decoration. */
        static final ThreadLocal<Boolean> API = new ThreadLocal<>();

        private final VPlayer player;
        private final AsyncChatEvent event;
        private final Component original;
        /** The viewers the event started with: every player and the console. */
        private Set<Audience> everyone;

        private Set<Player> legacyRecipients;
        private String legacyLine;

        /** The line is input for the player's conversation: no chat event, nobody sees it (as on Bukkit). */
        private final boolean conversing;

        private Chat(MemorySegment e, VPlayer player) {
            super(e);
            this.player = player;
            String text = str(e, HybridEvents.PlayerTextEvent.text);
            conversing = player.conversations.isConversing();
            if (conversing) {
                cancel(true);
                Layer.server.scheduler.onMain(() -> player.conversations.accept(text));
                original = null;
                event = null;
                return;
            }
            Component message = Component.text(text);
            if (listens(io.papermc.paper.event.player.AsyncChatDecorateEvent.class) && API.get() == null) {
                // Paper decorates the message first; a cancelled decoration leaves it as it is.
                var decorate = new io.papermc.paper.event.player.AsyncChatDecorateEvent(player, message);
                Layer.server.pluginManager.callEvent(decorate);
                if (!decorate.isCancelled()) {
                    message = decorate.result();
                }
            }
            boolean asyncLegacy = listens(AsyncPlayerChatEvent.class);
            boolean syncLegacy = listens(org.bukkit.event.player.PlayerChatEvent.class);
            if (asyncLegacy || syncLegacy) {
                String format = "<%1$s> %2$s";
                String line = text;
                Set<Player> recipients = new LinkedHashSet<>(Layer.server.joinOrder);
                boolean refused = cancelled();
                if (asyncLegacy) {
                    AsyncPlayerChatEvent legacy = new AsyncPlayerChatEvent(true, player, line, recipients);
                    legacy.setCancelled(refused);
                    Layer.server.pluginManager.callEvent(legacy);
                    refused = legacy.isCancelled();
                    format = legacy.getFormat();
                    line = legacy.getMessage();
                    recipients = legacy.getRecipients();
                }
                if (syncLegacy) {
                    // Paper's deprecated synchronous chat event, after the asynchronous one.
                    @SuppressWarnings("deprecation")
                    var sync = new org.bukkit.event.player.PlayerChatEvent(player, line, format, recipients);
                    sync.setCancelled(refused);
                    Layer.server.pluginManager.callEvent(sync);
                    refused = sync.isCancelled();
                    format = sync.getFormat();
                    line = sync.getMessage();
                    recipients = sync.getRecipients();
                }
                if (refused) {
                    cancel(true);
                }
                if (!format.equals("<%1$s> %2$s")
                        || !line.equals(text)
                        || recipients.size() != Layer.server.players.size()) {
                    legacyLine = String.format(format, player.getDisplayName(), line);
                    legacyRecipients = recipients;
                }
                if (!line.equals(text)) {
                    message = Component.text(line);
                }
            }
            original = message;
            Set<Audience> viewers = new LinkedHashSet<>(Layer.server.joinOrder);
            viewers.add(Layer.server.console);
            everyone = Set.copyOf(viewers);
            event = new AsyncChatEvent(
                    true,
                    player,
                    viewers,
                    ChatRenderer.defaultRenderer(),
                    message,
                    message,
                    new PlayerSignedMessage(player.getUniqueId(), text));
            event.setCancelled(cancelled());
        }

        static Chat of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerTextEvent.player));
            return player == null ? null : new Chat(e, player);
        }

        @Override
        void stage(EventPriority p) {
            if (conversing) {
                return;
            }
            boolean sync = listens(io.papermc.paper.event.player.ChatEvent.class);
            if (sync && p == EventPriority.MONITOR) {
                // Ran with the HIGHEST stage, before the synchronous ChatEvent.
                return;
            }
            Layer.server.pluginManager.call(event, p);
            if (p == EventPriority.HIGHEST) {
                if (sync) {
                    Layer.server.pluginManager.call(event, EventPriority.MONITOR);
                    syncChat();
                }
                finish();
            } else if (p != EventPriority.MONITOR) {
                cancel(event.isCancelled());
            }
        }

        /** Paper's synchronous {@code ChatEvent} after the asynchronous one, with its outcome. */
        private void syncChat() {
            var chat = new io.papermc.paper.event.player.ChatEvent(
                    player,
                    event.viewers(),
                    event.renderer(),
                    event.message(),
                    event.originalMessage(),
                    event.signedMessage());
            chat.setCancelled(event.isCancelled());
            Layer.server.pluginManager.callEvent(chat);
            event.renderer(chat.renderer());
            event.message(chat.message());
            event.setCancelled(chat.isCancelled());
        }

        /** After the last stage that may change the event: decides how the message is shown. */
        private void finish() {
            if (event.isCancelled()) {
                cancel(true);
                return;
            }
            boolean rendered = event.renderer() != ChatRenderer.defaultRenderer();
            // Viewers removed or added (shadow mutes, ignore lists, staff chat): each viewer
            // gets its own line, only the ones that are left.
            boolean allViewers = event.viewers().size() == everyone.size() && everyone.containsAll(event.viewers());
            if (!rendered && legacyLine == null && allViewers && event.message().equals(original)) {
                cancel(false);
                return;
            }
            if (!rendered && legacyLine == null && allViewers) {
                // Only the text changed: the server shows it in the player's own chat line.
                cancel(false);
                setText(
                        header.get(ADDRESS, HybridEvents.PlayerTextEvent.text_out),
                        Texts.json(event.message()),
                        HybridCore.text_format.JSON);
                return;
            }
            Set<Audience> viewers = new LinkedHashSet<>(event.viewers());
            if (legacyRecipients != null) {
                viewers.removeIf(v -> v instanceof Player q && !legacyRecipients.contains(q));
            }
            Map<Audience, Component> lines = new LinkedHashMap<>();
            for (Audience viewer : viewers) {
                lines.put(
                        viewer,
                        rendered || legacyLine == null
                                ? event.renderer().render(player, player.displayName(), event.message(), viewer)
                                : LegacyComponentSerializer.legacySection().deserialize(legacyLine));
            }
            Set<Component> playerLines = new HashSet<>();
            int players = 0;
            for (Map.Entry<Audience, Component> e : lines.entrySet()) {
                if (e.getKey() instanceof Player) {
                    players++;
                    playerLines.add(e.getValue());
                }
            }
            if (CHAT_LINES && players == Layer.server.players.size() && playerLines.size() == 1) {
                // Every player sees the same line: the server sends it as the player's chat message
                // (raw chat type, signature kept) and logs it.
                cancel(false);
                setText(
                        header.get(ADDRESS, HybridEvents.PlayerTextEvent.text_out),
                        Texts.json(playerLines.iterator().next()),
                        CHAT_LINE);
                return;
            }
            cancel(true);
            for (Map.Entry<Audience, Component> e : lines.entrySet()) {
                Audience viewer = e.getKey();
                Component line = e.getValue();
                if (viewer instanceof VConsole) {
                    Native.log(HybridCore.log_level.INFO, Texts.console(line));
                } else {
                    viewer.sendMessage(line);
                }
            }
        }
    }

    // ----- Commands: PlayerCommandPreprocessEvent per priority; Bukkit commands run as a task on
    // the player's world (the native command is cancelled after the HIGHEST stage).

    private static final class CommandLine extends State {
        private final VPlayer player;
        private final PlayerCommandPreprocessEvent event;
        private String line;

        private CommandLine(MemorySegment e, VPlayer player) {
            super(e);
            this.player = player;
            line = "/" + str(e, HybridEvents.PlayerTextEvent.text);
            event = new PlayerCommandPreprocessEvent(player, line, new HashSet<>(Layer.server.players.values()));
            event.setCancelled(cancelled());
        }

        static CommandLine of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerTextEvent.player));
            return player == null ? null : new CommandLine(e, player);
        }

        @Override
        void stage(EventPriority p) {
            Layer.server.pluginManager.call(event, p);
            if (p == EventPriority.MONITOR) {
                return;
            }
            cancel(event.isCancelled());
            if (event.isCancelled()) {
                return;
            }
            if (!event.getMessage().equals(line)) {
                line = event.getMessage();
                setText(
                        header.get(ADDRESS, HybridEvents.PlayerTextEvent.text_out),
                        line.startsWith("/") ? line.substring(1) : line,
                        HybridCore.text_format.PLAIN);
            }
            if (p == EventPriority.HIGHEST) {
                String commandLine = line.startsWith("/") ? line.substring(1) : line;
                String label = commandLine.split(" ", 2)[0].toLowerCase(Locale.ROOT);
                Command command = Layer.server.commandMap.getCommand(label);
                // A command the player may not use is not in its tree, as on Paper: the server
                // answers it as an unknown command.
                if (command != null && command.testPermissionSilent(player)) {
                    cancel(true);
                    Commands.runAsPlayer(player, commandLine);
                } else {
                    decorate(commandLine);
                }
            }
        }

        /**
         * Paper's {@code AsyncChatCommandDecorateEvent} for the Vanilla commands that send a chat message
         * ({@code say}, {@code me}, {@code msg}, {@code teammsg} and their aliases): a changed message goes on as
         * the command's plain text.
         */
        private void decorate(String commandLine) {
            String now = decorateCommand(player, commandLine);
            if (now != null) {
                line = "/" + now;
                setText(header.get(ADDRESS, HybridEvents.PlayerTextEvent.text_out), now, HybridCore.text_format.PLAIN);
            }
        }
    }

    /**
     * Paper's {@code AsyncChatCommandDecorateEvent} of a command line (without its slash) of a player or, with
     * {@code player} null, the console: the changed command line, or null when it stays.
     */
    static String decorateCommand(Player player, String commandLine) {
        if (!listens(io.papermc.paper.event.player.AsyncChatCommandDecorateEvent.class)) {
            return null;
        }
        String[] parts = commandLine.split(" ", 2);
        String label = parts[0].toLowerCase(Locale.ROOT);
        label = label.startsWith("minecraft:") ? label.substring("minecraft:".length()) : label;
        int skip = switch (label) {
            case "say", "me", "teammsg", "tm" -> 0;
            case "msg", "tell", "w" -> 1;
            default -> -1;
        };
        if (skip < 0 || parts.length < 2) {
            return null;
        }
        String args = parts[1];
        int at = skip == 0 ? 0 : args.indexOf(' ') + 1;
        if (at <= 0 && skip > 0 || at >= args.length()) {
            return null;
        }
        String text = args.substring(at);
        var event = new io.papermc.paper.event.player.AsyncChatCommandDecorateEvent(player, Component.text(text));
        Layer.server.pluginManager.callEvent(event);
        if (event.isCancelled()) {
            return null;
        }
        String now = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                .serialize(event.result());
        return now.equals(text) ? null : parts[0] + " " + args.substring(0, at) + now;
    }

    // ----- Blocks

    private static final class BreakBlock extends State {
        private final BlockBreakEvent event;

        private final boolean extended;

        private BreakBlock(MemorySegment e, BlockBreakEvent event) {
            super(e);
            this.event = event;
            extended = e.get(JAVA_INT, HybridCore.EventHeader.size) >= HybridEvents.PlayerBlockEvent.SIZE;
        }

        static BreakBlock of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerBlockEvent.player));
            VWorld world = world(e, HybridEvents.PlayerBlockEvent.world);
            if (player == null || world == null) {
                return null;
            }
            Block block = world.getBlockAt(
                    e.get(JAVA_INT, HybridEvents.PlayerBlockEvent.pos + HybridCore.BlockPos.x),
                    e.get(JAVA_INT, HybridEvents.PlayerBlockEvent.pos + HybridCore.BlockPos.y),
                    e.get(JAVA_INT, HybridEvents.PlayerBlockEvent.pos + HybridCore.BlockPos.z));
            return new BreakBlock(e, new BlockBreakEvent(block, player));
        }

        @Override
        void stage(EventPriority p) {
            event.setCancelled(cancelled());
            if (extended) {
                event.setExpToDrop(header.get(JAVA_INT, HybridEvents.PlayerBlockEvent.experience));
                event.setDropItems(header.get(JAVA_INT, HybridEvents.PlayerBlockEvent.drop_items) != 0);
            }
            Layer.server.pluginManager.call(event, p);
            if (p != EventPriority.MONITOR) cancel(event.isCancelled());
            if (extended) {
                header.set(JAVA_INT, HybridEvents.PlayerBlockEvent.experience, Math.max(0, event.getExpToDrop()));
                header.set(JAVA_INT, HybridEvents.PlayerBlockEvent.drop_items, event.isDropItems() ? 1 : 0);
            }
        }
    }

    // ----- Teleport and respawn

    private static final class Teleport extends State {
        private static final java.util.Set<io.papermc.paper.entity.TeleportFlag.Relative> DISMOUNT_FLAGS =
                java.util.Set.of(
                        io.papermc.paper.entity.TeleportFlag.Relative.VELOCITY_X,
                        io.papermc.paper.entity.TeleportFlag.Relative.VELOCITY_Y,
                        io.papermc.paper.entity.TeleportFlag.Relative.VELOCITY_Z,
                        io.papermc.paper.entity.TeleportFlag.Relative.VELOCITY_ROTATION);
        private final PlayerTeleportEvent event;
        private Location to;
        /** A plugin's teleport whose event fired in its call: only the follow-up runs. */
        private boolean silent;

        private Teleport(MemorySegment e, VPlayer player) {
            super(e);
            Location from = location(e, HybridEvents.PlayerTeleportEvent.from);
            to = location(e, HybridEvents.PlayerTeleportEvent.to);
            PlayerTeleportEvent.TeleportCause cause = switch (e.get(JAVA_INT, HybridEvents.PlayerTeleportEvent.cause)) {
                case HybridEvents.teleport_cause.COMMAND -> PlayerTeleportEvent.TeleportCause.COMMAND;
                case HybridEvents.teleport_cause.PLUGIN -> PlayerTeleportEvent.TeleportCause.PLUGIN;
                case HybridEvents.teleport_cause.ENDER_PEARL -> PlayerTeleportEvent.TeleportCause.ENDER_PEARL;
                case HybridEvents.teleport_cause.CONSUMABLE -> PlayerTeleportEvent.TeleportCause.CONSUMABLE_EFFECT;
                case HybridEvents.teleport_cause.SPECTATE -> PlayerTeleportEvent.TeleportCause.SPECTATE;
                case HybridEvents.teleport_cause.END_GATEWAY -> PlayerTeleportEvent.TeleportCause.END_GATEWAY;
                case HybridEvents.teleport_cause.DISMOUNT -> PlayerTeleportEvent.TeleportCause.DISMOUNT;
                default -> PlayerTeleportEvent.TeleportCause.UNKNOWN;
            };
            // Vanilla's dismount teleport keeps the player's velocity (its delta flags)
            event = cause == PlayerTeleportEvent.TeleportCause.DISMOUNT
                    ? new PlayerTeleportEvent(player, from, to.clone(), cause, DISMOUNT_FLAGS)
                    : new PlayerTeleportEvent(player, from, to.clone(), cause);
            event.setCancelled(cancelled());
            silent = cause == PlayerTeleportEvent.TeleportCause.PLUGIN && player.localTeleport;
        }

        @Override
        void done() {
            if (cancelled()) {
                return;
            }
            if (silent) {
                return;
            }
            VPlayer player = (VPlayer) event.getPlayer();
            // Paper: leaving the world closes the player's own inventory view (an open menu
            // closes in the core and fires its own close).
            if (to.getWorld() != null
                    && !to.getWorld().equals(event.getFrom().getWorld())
                    && player.openView == null
                    && listens(org.bukkit.event.inventory.InventoryCloseEvent.class)) {
                Layer.server.pluginManager.callEvent(new org.bukkit.event.inventory.InventoryCloseEvent(
                        player.getOpenInventory(), org.bukkit.event.inventory.InventoryCloseEvent.Reason.UNLOADED));
            }
        }

        static Teleport of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerTeleportEvent.player));
            return player == null ? null : new Teleport(e, player);
        }

        @Override
        void stage(EventPriority p) {
            if (silent) {
                return;
            }
            Layer.server.pluginManager.call(event, p);
            if (p == EventPriority.MONITOR) {
                return;
            }
            cancel(event.isCancelled());
            if (!event.getTo().equals(to)) {
                to = event.getTo().clone();
                writeLocation(header, HybridEvents.PlayerTeleportEvent.to, to);
            }
        }
    }

    private static final class Respawn extends State {
        private final PlayerRespawnEvent event;
        private final VPlayer player;
        private final Location at;

        private Respawn(MemorySegment e, VPlayer player) {
            super(e);
            this.player = player;
            VWorld world = world(e, HybridEvents.PlayerWorldEvent.to + HybridCore.Location.world);
            if (world != null) {
                player.world = world;
            }
            at = player.getLocation();
            event = new PlayerRespawnEvent(
                    player, at.clone(), false, false, false, PlayerRespawnEvent.RespawnReason.DEATH);
        }

        static Respawn of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerWorldEvent.player));
            if (player == null) {
                return null;
            }
            // Vanilla's respawn takes the player out of the player list and adds the new one at its end
            Layer.server.joinOrder.remove(player);
            Layer.server.joinOrder.add(player);
            Respawn r = new Respawn(e, player);
            player.resetCompassTarget();
            return r;
        }

        @Override
        void stage(EventPriority p) {
            Layer.server.pluginManager.call(event, p);
        }

        @Override
        void done() {
            if (!event.getRespawnLocation().equals(at)) {
                player.teleport(event.getRespawnLocation(), PlayerTeleportEvent.TeleportCause.PLUGIN);
            }
            // Paper: the new player entity starts without arrows in its body, then the respawn is done.
            if (listens(org.bukkit.event.entity.ArrowBodyCountChangeEvent.class)) {
                Layer.server.pluginManager.callEvent(
                        new org.bukkit.event.entity.ArrowBodyCountChangeEvent(player, 0, 0, true));
            }
            if (listens(com.destroystokyo.paper.event.player.PlayerPostRespawnEvent.class)) {
                Layer.server.pluginManager.callEvent(new com.destroystokyo.paper.event.player.PlayerPostRespawnEvent(
                        player,
                        event.getRespawnLocation().clone(),
                        false,
                        false,
                        false,
                        PlayerRespawnEvent.RespawnReason.DEATH));
            }
        }
    }

    /** A player arrived in another world (portal or teleport); world plugins apply its settings here. */
    private static final class ChangedWorld extends State {
        private final PlayerChangedWorldEvent event;

        private ChangedWorld(MemorySegment e, PlayerChangedWorldEvent event) {
            super(e);
            this.event = event;
        }

        static ChangedWorld of(MemorySegment e) {
            VPlayer player = Layer.server.players.get(uuid(e, HybridEvents.PlayerWorldEvent.player));
            VWorld from = world(e, HybridEvents.PlayerWorldEvent.from);
            if (player == null || from == null) {
                return null;
            }
            VWorld world = world(e, HybridEvents.PlayerWorldEvent.to + HybridCore.Location.world);
            if (world != null) {
                player.world = world;
            }
            return new ChangedWorld(e, new PlayerChangedWorldEvent(player, from));
        }

        @Override
        void stage(EventPriority p) {
            Layer.server.pluginManager.call(event, p);
        }
    }
}
