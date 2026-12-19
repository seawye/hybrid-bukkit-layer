// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.UUID;
import org.bukkit.entity.Player;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/** A player's properties as the server keeps them (read and written), its statistics, food, experience and hands. */
public abstract class VPlayerProps extends org.bukkit.craftbukkit.entity.CraftPlayer implements Player {
    protected VPlayerProps(VWorld world, UUID uuid) {
        super(world, uuid);
    }

    volatile String name;

    /** Re-declared with Player's return type: {@link VPlayer} implements it. */
    @Override
    public abstract org.bukkit.entity.Player.Spigot spigot();

    /** Global roster data for this session. Keep any scratch arguments of the caller. */
    MemorySegment info() {
        requireSession();
        var s = Native.scratchKept();
        MemorySegment info = s.alloc(HybridPlayers.PlayerInfo.SIZE);
        info.set(JAVA_INT, HybridPlayers.PlayerInfo.size, (int) HybridPlayers.PlayerInfo.SIZE);
        int status = HybridPlayers.info(Native.plugin, s.uuid(uuid), info);
        if (status == HybridCore.status.NOT_FOUND && (disconnected || leaving || everJoined)) {
            info.fill((byte) 0);
            info.set(JAVA_INT, HybridPlayers.PlayerInfo.size, (int) HybridPlayers.PlayerInfo.SIZE);
            return info;
        }
        Ctx.check(status, "Player info");
        return info;
    }

    boolean isSessionInactive() {
        return disconnected || (leaving && !isValid());
    }

    void markConnected() {
        disconnected = false;
        leaving = false;
        everJoined = true;
    }

    void markDisconnected() {
        leaving = true;
        disconnected = true;
    }

    void requireSession() {
        if (disconnected || leaving || everJoined || isValid() || Layer.server.joining(uuid) == this) {
            return;
        }
        throw new IllegalStateException("Player is not online");
    }

    /** Keep a read-modify-write operation together on the owner, including the session check. */
    <T> T live(java.util.function.Supplier<T> action) {
        if (isSessionInactive()) {
            return action.get();
        }
        requireSession();
        if (Ctx.asyncTask()) {
            int id = worldId();
            return Layer.server.scheduler.onWorldAndWait(id, () -> {
                if (isSessionInactive()) {
                    return action.get();
                }
                if (worldId() != id) {
                    throw new IllegalStateException("Player changed worlds");
                }
                requireSession();
                return action.get();
            });
        }
        return action.get();
    }

    void change(Runnable action) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            return;
        }
        if (Ctx.asyncTask()) {
            requireSession();
            int id = worldId();
            Layer.server.scheduler.onWorldAndWait(id, () -> {
                if (isSessionInactive() || (!isOnline() && everJoined)) {
                    return null;
                }
                if (worldId() != id) {
                    throw new IllegalStateException("Player changed worlds");
                }
                requireSession();
                action.run();
                return null;
            });
            return;
        }
        requireSession();
        action.run();
    }

    /** A client request may run later, but only for its original session and world. */
    void request(java.util.function.IntSupplier call, String what) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            return;
        }
        requireSession();
        if (Ctx.mine()) {
            int status = call.getAsInt();
            if (status != HybridCore.status.WRONG_OWNER) {
                if (status != HybridCore.status.NOT_FOUND || !everJoined) {
                    Ctx.check(status, what);
                }
                return;
            }
        }
        int id = worldId();
        Layer.server.scheduler.onWorld(id, () -> {
            if (!disconnected && !leaving && isOnline() && worldId() == id) {
                int status = call.getAsInt();
                if (status != HybridCore.status.NOT_FOUND) {
                    Ctx.check(status, what);
                }
            }
        });
    }

    /** What the client last reported in {@code client_information}; null before it said. */
    volatile ClientEvents.Options clientOptions;

    ClientEvents.Options options() {
        ClientEvents.Options o = clientOptions;
        return o == null ? ClientEvents.Options.DEFAULT : o;
    }

    // Food regeneration and starvation rates (hybrid.entities 1.3); a server without them runs
    // Vanilla's fixed 10, 80 and 80 ticks.

    /**
     * Whether the server keeps per-player food rates (asked once the first rate is used), and
     * their properties (hybrid.entities 1.3, newer than the generated bindings).
     */
    private static final class FoodRates {
        static final boolean ON =
                !Native.table(HybridEntities.NAME, HybridEntities.MAJOR, 3).equals(MemorySegment.NULL);
        static final int SATURATED = 80;
        static final int UNSATURATED = 81;
        static final int STARVATION = 82;
    }

    @Override
    public int getSaturatedRegenRate() {
        return foodRate(FoodRates.SATURATED, 10);
    }

    @Override
    public void setSaturatedRegenRate(int ticks) {
        setFoodRate(FoodRates.SATURATED, ticks, 10, "HumanEntity.setSaturatedRegenRate");
    }

    @Override
    public int getUnsaturatedRegenRate() {
        return foodRate(FoodRates.UNSATURATED, 80);
    }

    @Override
    public void setUnsaturatedRegenRate(int ticks) {
        setFoodRate(FoodRates.UNSATURATED, ticks, 80, "HumanEntity.setUnsaturatedRegenRate");
    }

    @Override
    public int getStarvationRate() {
        return foodRate(FoodRates.STARVATION, 80);
    }

    @Override
    public void setStarvationRate(int ticks) {
        setFoodRate(FoodRates.STARVATION, ticks, 80, "HumanEntity.setStarvationRate");
    }

    private int foodRate(int prop, int vanilla) {
        return FoodRates.ON ? (int) get(prop) : vanilla;
    }

    private void setFoodRate(int prop, int ticks, int vanilla, String what) {
        if (FoodRates.ON) {
            set(prop, Math.max(ticks, 0));
        } else if (ticks != vanilla) {
            throw new UnsupportedOperationException(
                    "Open Bukkit Layer: " + what + " is not implemented yet (only Vanilla's " + vanilla + " ticks)");
        }
    }

    @Override
    public void resetPlayerTime() {
        setPlayerTime(0, true);
    }

    @Override
    public void resetPlayerWeather() {
        change(() -> {
            if (getPlayerWeather() != null) {
                set(HybridEntities.prop.PLAYER_WEATHER, 0);
            }
        });
    }

    /** The connection has ended, but the world keeps the player until the quit handlers return. */
    volatile boolean leaving;
    /** Whether this player has ever entered an online session. */
    volatile boolean everJoined;
    /** Whether this player has finished disconnecting and is now in {@code [DISCONNECTED]} state. */
    volatile boolean disconnected;
    /** Last known ping and timestamp captured while online. */
    volatile int lastPing;
    volatile long lastSeenTime;
    /** Last non-blocking global snapshot from {@link HybridPlayers#snapshot}. */
    volatile SnapshotCache lastSnapshot;

    record SnapshotCache(
            int flags,
            int worldIndex,
            int entityId,
            int gameMode,
            int opLevel,
            int ping,
            int clientViewDistance,
            double x,
            double y,
            double z,
            float yaw,
            float pitch,
            float health,
            float maxHealth,
            float absorption,
            int food,
            float saturation,
            float exhaustion,
            int xpLevel,
            float xpProgress,
            int xpTotal,
            float walkSpeed,
            float flySpeed,
            int heldSlot) {
        Double propValue(int prop) {
            if (prop == HybridEntities.prop.HEALTH) return (double) health;
            if (prop == HybridEntities.prop.MAX_HEALTH) return (double) maxHealth;
            if (prop == HybridEntities.prop.ABSORPTION) return (double) absorption;
            if (prop == HybridEntities.prop.PLAYER_FOOD) return (double) food;
            if (prop == HybridEntities.prop.PLAYER_SATURATION) return (double) saturation;
            if (prop == HybridEntities.prop.PLAYER_EXHAUSTION) return (double) exhaustion;
            if (prop == HybridEntities.prop.PLAYER_XP_LEVEL) return (double) xpLevel;
            if (prop == HybridEntities.prop.PLAYER_XP_PROGRESS) return (double) xpProgress;
            if (prop == HybridEntities.prop.PLAYER_XP_TOTAL) return (double) xpTotal;
            if (prop == HybridEntities.prop.PLAYER_WALK_SPEED) return (double) walkSpeed;
            if (prop == HybridEntities.prop.PLAYER_FLY_SPEED) return (double) flySpeed;
            if (prop == HybridEntities.prop.PLAYER_SELECTED_SLOT) return (double) heldSlot;
            if (prop == HybridEntities.prop.PLAYER_GAME_MODE) return (double) gameMode;
            if (prop == HybridEntities.prop.SNEAKING) {
                return (flags & HybridPlayers.snapshot_flag.SNEAKING) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.SPRINTING) {
                return (flags & HybridPlayers.snapshot_flag.SPRINTING) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.GLIDING) {
                return (flags & HybridPlayers.snapshot_flag.GLIDING) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.SWIMMING) {
                return (flags & HybridPlayers.snapshot_flag.SWIMMING) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.PLAYER_FLYING) {
                return (flags & HybridPlayers.snapshot_flag.FLYING) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.PLAYER_MAY_FLY) {
                return (flags & HybridPlayers.snapshot_flag.MAY_FLY) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.ON_GROUND) {
                return (flags & HybridPlayers.snapshot_flag.ON_GROUND) != 0 ? 1.0 : 0.0;
            }
            if (prop == HybridEntities.prop.NETWORK_ID) return (double) entityId;
            return null;
        }
    }

    /** Reads the global player snapshot without blocking or acquiring world ownership. */
    SnapshotCache readLiveSnapshot() {
        if (isSessionInactive()) {
            return lastSnapshot;
        }
        if (Native.host.byteSize() != 0 && HybridPlayers.hostMinor() >= 20) {
            var s = Native.scratch();
            MemorySegment out = s.alloc(HybridPlayers.PlayerSnapshot.SIZE);
            out.set(JAVA_INT, HybridPlayers.PlayerSnapshot.size, (int) HybridPlayers.PlayerSnapshot.SIZE);
            if (HybridPlayers.snapshot(Native.plugin, s.uuid(uuid), out) == HybridCore.status.OK) {
                SnapshotCache snap = new SnapshotCache(
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.flags),
                        EntityApi.worldIndex(out, HybridPlayers.PlayerSnapshot.world),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.entity_id),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.game_mode),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.op_level),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.ping),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.client_view_distance),
                        out.get(
                                java.lang.foreign.ValueLayout.JAVA_DOUBLE,
                                HybridPlayers.PlayerSnapshot.pos + HybridCore.Vec3.x),
                        out.get(
                                java.lang.foreign.ValueLayout.JAVA_DOUBLE,
                                HybridPlayers.PlayerSnapshot.pos + HybridCore.Vec3.y),
                        out.get(
                                java.lang.foreign.ValueLayout.JAVA_DOUBLE,
                                HybridPlayers.PlayerSnapshot.pos + HybridCore.Vec3.z),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.yaw),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.pitch),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.health),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.max_health),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.absorption),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.food),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.saturation),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.exhaustion),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.xp_level),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.xp_progress),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.xp_total),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.walk_speed),
                        out.get(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.PlayerSnapshot.fly_speed),
                        out.get(JAVA_INT, HybridPlayers.PlayerSnapshot.held_slot));
                lastSnapshot = snap;
                lastPing = snap.ping();
                return snap;
            }
        }
        return lastSnapshot;
    }

    /** Last known game mode, kept after disconnect for quit/async listeners (LuckPerms, etc.). */
    volatile org.bukkit.GameMode lastGameMode = org.bukkit.GameMode.SURVIVAL;

    /** Last known entity properties captured at quit so post-quit readers match Paper's CraftPlayer. */
    final java.util.Map<Integer, Double> quitProps = new java.util.concurrent.ConcurrentHashMap<>();

    private static final int[] QUIT_SNAPSHOT_PROPS = {
        HybridEntities.prop.HEALTH,
        HybridEntities.prop.PLAYER_WALK_SPEED,
        HybridEntities.prop.PLAYER_FLY_SPEED,
        HybridEntities.prop.PLAYER_FOOD,
        HybridEntities.prop.PLAYER_SATURATION,
        HybridEntities.prop.PLAYER_EXHAUSTION,
        HybridEntities.prop.PLAYER_MAY_FLY,
        HybridEntities.prop.PLAYER_FLYING,
        HybridEntities.prop.PLAYER_XP_LEVEL,
        HybridEntities.prop.PLAYER_XP_PROGRESS,
        HybridEntities.prop.PLAYER_XP_TOTAL,
        HybridEntities.prop.GLIDING,
        HybridEntities.prop.SWIMMING,
        HybridEntities.prop.SNEAKING,
        HybridEntities.prop.SPRINTING,
        HybridEntities.prop.NO_DAMAGE_TICKS,
    };

    private static double defaultQuitProp(int prop) {
        if (prop == HybridEntities.prop.HEALTH) return 20.0;
        if (prop == HybridEntities.prop.PLAYER_WALK_SPEED) return 0.1;
        if (prop == HybridEntities.prop.PLAYER_FLY_SPEED) return 0.05;
        if (prop == HybridEntities.prop.PLAYER_FOOD) return 20.0;
        if (prop == HybridEntities.prop.PLAYER_SATURATION) return 5.0;
        return 0.0;
    }

    double quitProp(int prop) {
        return quitProps.getOrDefault(prop, defaultQuitProp(prop));
    }

    /** Captures the player's last live state right before {@link #leaving} / {@link #disconnected} is set. */
    void snapshotForQuit() {
        everJoined = true;
        lastSeenTime = System.currentTimeMillis();
        SnapshotCache snap = readLiveSnapshot();
        if (snap != null) {
            quitProps.put(HybridEntities.prop.HEALTH, (double) snap.health());
            quitProps.put(HybridEntities.prop.MAX_HEALTH, (double) snap.maxHealth());
            quitProps.put(HybridEntities.prop.ABSORPTION, (double) snap.absorption());
            quitProps.put(HybridEntities.prop.PLAYER_FOOD, (double) snap.food());
            quitProps.put(HybridEntities.prop.PLAYER_SATURATION, (double) snap.saturation());
            quitProps.put(HybridEntities.prop.PLAYER_EXHAUSTION, (double) snap.exhaustion());
            quitProps.put(HybridEntities.prop.PLAYER_XP_LEVEL, (double) snap.xpLevel());
            quitProps.put(HybridEntities.prop.PLAYER_XP_PROGRESS, (double) snap.xpProgress());
            quitProps.put(HybridEntities.prop.PLAYER_XP_TOTAL, (double) snap.xpTotal());
            quitProps.put(HybridEntities.prop.PLAYER_WALK_SPEED, (double) snap.walkSpeed());
            quitProps.put(HybridEntities.prop.PLAYER_FLY_SPEED, (double) snap.flySpeed());
            quitProps.put(HybridEntities.prop.PLAYER_SELECTED_SLOT, (double) snap.heldSlot());
            quitProps.put(HybridEntities.prop.PLAYER_GAME_MODE, (double) snap.gameMode());
            quitProps.put(
                    HybridEntities.prop.PLAYER_MAY_FLY,
                    (snap.flags() & HybridPlayers.snapshot_flag.MAY_FLY) != 0 ? 1.0 : 0.0);
            quitProps.put(
                    HybridEntities.prop.PLAYER_FLYING,
                    (snap.flags() & HybridPlayers.snapshot_flag.FLYING) != 0 ? 1.0 : 0.0);
            quitProps.put(
                    HybridEntities.prop.GLIDING,
                    (snap.flags() & HybridPlayers.snapshot_flag.GLIDING) != 0 ? 1.0 : 0.0);
            quitProps.put(
                    HybridEntities.prop.SWIMMING,
                    (snap.flags() & HybridPlayers.snapshot_flag.SWIMMING) != 0 ? 1.0 : 0.0);
            quitProps.put(
                    HybridEntities.prop.SNEAKING,
                    (snap.flags() & HybridPlayers.snapshot_flag.SNEAKING) != 0 ? 1.0 : 0.0);
            quitProps.put(
                    HybridEntities.prop.SPRINTING,
                    (snap.flags() & HybridPlayers.snapshot_flag.SPRINTING) != 0 ? 1.0 : 0.0);
        }
        try {
            getWorld();
        } catch (RuntimeException ignored) {
            if (snap != null) {
                VWorld w = Layer.server.world(snap.worldIndex());
                if (w != null) {
                    world = w;
                }
            }
        }
        try {
            getLocation();
        } catch (RuntimeException ignored) {
            if (snap != null) {
                VWorld w = Layer.server.world(snap.worldIndex());
                remember(
                        w != null ? w : world,
                        snap.x(),
                        snap.y(),
                        snap.z(),
                        snap.yaw(),
                        snap.pitch());
            }
        }
        try {
            lastGameMode = getGameMode();
        } catch (RuntimeException ignored) {
            // keep last known game mode
        }
        if (Ctx.mine()) {
            int[] status = new int[1];
            for (int prop : QUIT_SNAPSHOT_PROPS) {
                try {
                    Native.scratch();
                    double value = Api.prop(uuid, prop, status);
                    if (status[0] == HybridCore.status.OK) {
                        quitProps.put(prop, value);
                    }
                } catch (RuntimeException ignored) {
                    // skip unreadable property
                }
            }
        }
    }

    private double readProp(int prop) {
        Native.scratch();
        int[] status = new int[1];
        double value = Api.prop(uuid, prop, status);
        if (status[0] != HybridCore.status.OK
                && (leaving || disconnected || (everJoined && status[0] == HybridCore.status.NOT_FOUND))) {
            return quitProp(prop);
        }
        Ctx.check(status[0], "Player property " + prop);
        return value;
    }

    private void writeProp(int prop, double value, boolean refusable) {
        Native.scratch();
        int status = Api.setProp(uuid, prop, value);
        if (status != HybridCore.status.OK && (leaving || disconnected)) {
            quitProps.put(prop, value);
            return;
        }
        if (!refusable || status != HybridCore.status.ERROR) {
            Ctx.check(status, "Player property " + prop);
        }
        if (leaving || disconnected) {
            quitProps.put(prop, value);
        }
    }

    double get(int prop) {
        if (isSessionInactive()) {
            return quitProp(prop);
        }
        if (Ctx.asyncTask()) {
            SnapshotCache snap = readLiveSnapshot();
            if (snap != null) {
                Double value = snap.propValue(prop);
                if (value != null) {
                    return value;
                }
            }
            requireSession();
            int id = worldId();
            return Layer.server.scheduler.onWorldAndWait(id, () -> {
                if (isSessionInactive()) {
                    return quitProp(prop);
                }
                if (worldId() != id) {
                    throw new IllegalStateException("Player changed worlds");
                }
                requireSession();
                return readProp(prop);
            });
        }
        requireSession();
        return readProp(prop);
    }

    void set(int prop, double value) {
        set(prop, value, false);
    }

    void set(int prop, double value, boolean refusable) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            quitProps.put(prop, value);
            return;
        }
        if (Ctx.asyncTask()) {
            requireSession();
            int id = worldId();
            Layer.server.scheduler.onWorldAndWait(id, () -> {
                if (isSessionInactive() || (!isOnline() && everJoined)) {
                    quitProps.put(prop, value);
                    return null;
                }
                if (worldId() != id) {
                    throw new IllegalStateException("Player changed worlds");
                }
                requireSession();
                writeProp(prop, value, refusable);
                return null;
            });
            return;
        }
        requireSession();
        writeProp(prop, value, refusable);
    }

    /** The base entity of a lent player can lack its survival data, including the mandatory XP level. */
    java.util.Map<String, Object> savedPlayer() {
        if (isSessionInactive()) {
            return java.util.Map.of();
        }
        return live(() -> {
            if (isSessionInactive()) {
                return java.util.Map.of();
            }
            String snbt = NativeAccess.entityData(this);
            if (snbt == null
                    || !(Snbt.parse(snbt) instanceof java.util.Map<?, ?> data)
                    || !data.containsKey("XpLevel")) {
                if (disconnected || leaving) {
                    return java.util.Map.of();
                }
                throw new IllegalStateException("Player data is unavailable");
            }
            @SuppressWarnings("unchecked")
            var result = (java.util.Map<String, Object>) data;
            return result;
        });
    }

    // ----- Statistics

    private int statistic(String criteria) {
        if (isSessionInactive()) {
            return 0;
        }
        return live(() -> {
            if (isSessionInactive()) {
                return 0;
            }
            var s = Native.scratch();
            MemorySegment out = s.alloc(4);
            int status = HybridPlayers.statistic(Ctx.current(), s.uuid(uuid), s.str(criteria), out);
            if (status == HybridCore.status.NOT_FOUND && (disconnected || leaving || everJoined)) {
                return 0;
            }
            Ctx.check(status, "Player statistic " + criteria);
            return out.get(JAVA_INT, 0);
        });
    }

    private void statistic(String criteria, int value) {
        if (value < 0) {
            throw new IllegalArgumentException("Value must be greater than or equal to 0");
        }
        change(() -> {
            var s = Native.scratch();
            Ctx.check(
                    HybridPlayers.set_statistic(Ctx.current(), s.uuid(uuid), s.str(criteria), value),
                    "Player statistic " + criteria);
        });
    }

    private void add(String criteria, int amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("Amount must be greater than 0");
        }
        change(() -> statistic(criteria, (int) Math.min(Integer.MAX_VALUE, (long) statistic(criteria) + amount)));
    }

    private void subtract(String criteria, int amount) {
        if (amount <= 0) {
            throw new IllegalArgumentException("Amount must be greater than 0");
        }
        change(() -> statistic(criteria, statistic(criteria) - amount));
    }

    @Override
    public int getStatistic(org.bukkit.Statistic statistic) {
        return statistic(VStatistics.criteria(statistic));
    }

    @Override
    public int getStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material) {
        return statistic(VStatistics.criteria(statistic, material));
    }

    @Override
    public int getStatistic(org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType) {
        return statistic(VStatistics.criteria(statistic, entityType));
    }

    @Override
    public void setStatistic(org.bukkit.Statistic statistic, int newValue) {
        statistic(VStatistics.criteria(statistic), newValue);
    }

    @Override
    public void setStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material, int newValue) {
        statistic(VStatistics.criteria(statistic, material), newValue);
    }

    @Override
    public void setStatistic(org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType, int newValue) {
        statistic(VStatistics.criteria(statistic, entityType), newValue);
    }

    @Override
    public void incrementStatistic(org.bukkit.Statistic statistic) {
        add(VStatistics.criteria(statistic), 1);
    }

    @Override
    public void incrementStatistic(org.bukkit.Statistic statistic, int amount) {
        add(VStatistics.criteria(statistic), amount);
    }

    @Override
    public void incrementStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material) {
        add(VStatistics.criteria(statistic, material), 1);
    }

    @Override
    public void incrementStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material, int amount) {
        add(VStatistics.criteria(statistic, material), amount);
    }

    @Override
    public void incrementStatistic(org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType) {
        add(VStatistics.criteria(statistic, entityType), 1);
    }

    @Override
    public void incrementStatistic(
            org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType, int amount) {
        add(VStatistics.criteria(statistic, entityType), amount);
    }

    @Override
    public void decrementStatistic(org.bukkit.Statistic statistic) {
        subtract(VStatistics.criteria(statistic), 1);
    }

    @Override
    public void decrementStatistic(org.bukkit.Statistic statistic, int amount) {
        subtract(VStatistics.criteria(statistic), amount);
    }

    @Override
    public void decrementStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material) {
        subtract(VStatistics.criteria(statistic, material), 1);
    }

    @Override
    public void decrementStatistic(org.bukkit.Statistic statistic, org.bukkit.Material material, int amount) {
        subtract(VStatistics.criteria(statistic, material), amount);
    }

    @Override
    public void decrementStatistic(org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType) {
        subtract(VStatistics.criteria(statistic, entityType), 1);
    }

    @Override
    public void decrementStatistic(
            org.bukkit.Statistic statistic, org.bukkit.entity.EntityType entityType, int amount) {
        subtract(VStatistics.criteria(statistic, entityType), amount);
    }

    // ----- Food, experience, hands

    @Override
    public float getSaturation() {
        return (float) get(HybridEntities.prop.PLAYER_SATURATION);
    }

    @Override
    public void setSaturation(float value) {
        change(() -> set(HybridEntities.prop.PLAYER_SATURATION, Math.max(0, Math.min(value, getFoodLevel()))));
    }

    @Override
    public float getExhaustion() {
        return (float) get(HybridEntities.prop.PLAYER_EXHAUSTION);
    }

    @Override
    public void setExhaustion(float value) {
        set(HybridEntities.prop.PLAYER_EXHAUSTION, Math.max(0, Math.min(value, 40)));
    }

    @Override
    public void setLevel(int level) {
        set(HybridEntities.prop.PLAYER_XP_LEVEL, Math.max(0, level));
    }

    @Override
    public void setExp(float exp) {
        if (exp < 0 || exp > 1) {
            throw new IllegalArgumentException("Experience progress must be between 0.0 and 1.0 (" + exp + ")");
        }
        set(HybridEntities.prop.PLAYER_XP_PROGRESS, exp);
    }

    /** Points from a level to the next (Vanilla's getXpNeededForNextLevel). */
    private static int xpNeeded(int level) {
        return level >= 30 ? 112 + (level - 30) * 9 : level >= 15 ? 37 + (level - 15) * 5 : 7 + level * 2;
    }

    @Override
    public int getExpToLevel() {
        return xpNeeded(getLevel());
    }

    /** Vanilla's giveExperiencePoints: level and progress, and the death screen score grows by the points. */
    @Override
    public void giveExp(int amount, boolean applyMending) {
        change(() -> givePoints(amount));
    }

    private void givePoints(int amount) {
        int score = getDeathScreenScore();
        int total = Math.clamp((long) getTotalExperience() + amount, 0, Integer.MAX_VALUE);
        int level = getLevel();
        float progress = getExp() + (float) amount / xpNeeded(level);
        while (progress < 0) {
            float points = progress * xpNeeded(level);
            if (level > 0) {
                level--;
                progress = 1 + points / xpNeeded(level);
            } else {
                progress = 0;
                total = 0;
            }
        }
        while (progress >= 1) {
            progress = (progress - 1) * xpNeeded(level);
            level++;
            progress /= xpNeeded(level);
        }
        setDeathScreenScore(score + amount);
        setTotalExperience(total);
        setLevel(level);
        set(HybridEntities.prop.PLAYER_XP_PROGRESS, progress);
    }

    @Override
    public void giveExpLevels(int amount) {
        change(() -> addLevels(amount));
    }

    private void addLevels(int amount) {
        int level = (int) Math.min((long) getLevel() + amount, Integer.MAX_VALUE);
        if (level < 0) {
            setLevel(0);
            setTotalExperience(0);
            set(HybridEntities.prop.PLAYER_XP_PROGRESS, 0);
        } else {
            setLevel(level);
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public org.bukkit.inventory.ItemStack getItemInHand() {
        return getInventory().getItemInMainHand();
    }

    @Override
    @SuppressWarnings("deprecation")
    public void setItemInHand(org.bukkit.inventory.ItemStack item) {
        getInventory().setItemInMainHand(item);
    }

    @Override
    public org.bukkit.inventory.MainHand getMainHand() {
        return options().mainHand();
    }

    @Override
    public String getScoreboardEntryName() {
        return name;
    }

    @Override
    public void remove() {
        throw new UnsupportedOperationException("Calling Entity#remove on players produces undefined (bad) behavior");
    }

    /** CraftBukkit's {@code getPlayerTime}: the world's time plus the offset, or its day start plus it. */
    @Override
    public long getPlayerTime() {
        long time = getWorld().getFullTime();
        long offset = getPlayerTimeOffset();
        return isPlayerTimeRelative() ? time + offset : time - Math.floorMod(time, 24000L) + offset;
    }

    @Override
    public int getPing() {
        if (isSessionInactive()) {
            return lastPing;
        }
        SnapshotCache snap = readLiveSnapshot();
        if (snap != null) {
            lastPing = snap.ping();
            return lastPing;
        }
        Native.scratch();
        lastPing = info().get(JAVA_INT, HybridPlayers.PlayerInfo.ping);
        return lastPing;
    }

    @Override
    public int getProtocolVersion() {
        var s = Native.scratch();
        MemorySegment out = s.alloc(4);
        Ctx.check(HybridNetwork.protocol_version(Native.plugin, out), "Player.getProtocolVersion");
        return out.get(JAVA_INT, 0);
    }
}
