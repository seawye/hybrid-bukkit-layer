// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_INT;

import io.papermc.paper.math.Angle;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Pose;
import org.bukkit.event.entity.EntityTeleportEvent;
import org.bukkit.event.player.PlayerTeleportEvent.TeleportCause;
import org.bukkit.util.Vector;
import org.openbukkit.abi.SoulEntities;
import org.openbukkit.abi.SoulPlayers;

/** Bukkit movement calls without a server. Only the player property store and the final move are stand-ins. */
final class SelfTestMovement {
    private SelfTestMovement() {}

    public abstract static class Pilot extends org.bukkit.craftbukkit.entity.PilotHandle {
        private final MemorySegment data = MemorySegment.ofArray(new int[(int) SoulPlayers.PlayerInfo.SIZE / 4]);
        private boolean flight;
        private boolean flying;
        private boolean cancel;
        private Integer overlay;

        @Override
        Integer ownerGameMode() {
            return overlay;
        }

        private float yaw;
        private float pitch;
        private byte[] packet;

        @Override
        public Location getLocation() {
            return new Location(world, 0, 64, 0, yaw, pitch);
        }

        @Override
        protected void setProp(int key, double value, String what) {
            switch (key) {
                case SoulEntities.prop.YAW -> yaw = (float) value;
                case SoulEntities.prop.PITCH -> pitch = (float) value;
                default -> throw new AssertionError(key);
            }
        }

        @Override
        boolean teleport(Location at, TeleportCause cause, boolean fireEvent) {
            throw new AssertionError("turning must not teleport the player");
        }

        @Override
        void sendRotation(ClientPackets.Buf fields) {
            packet = fields.out.toByteArray();
        }

        protected Pilot(VWorld world) {
            super(world);
        }

        @Override
        public boolean isOnline() {
            return true;
        }

        @Override
        MemorySegment info() {
            return data;
        }

        @Override
        double get(int key) {
            return switch (key) {
                case SoulEntities.prop.PLAYER_MAY_FLY -> flight ? 1 : 0;
                case SoulEntities.prop.PLAYER_FLYING -> flying ? 1 : 0;
                default -> throw new AssertionError(key);
            };
        }

        @Override
        void set(int key, double value, boolean refusable) {
            switch (key) {
                case SoulEntities.prop.PLAYER_GAME_MODE -> {
                    if (!refusable || !Boolean.TRUE.equals(PlayerEvents.GAME_MODE_BY_PLUGIN.get())) {
                        throw new AssertionError("game mode change must be cancellable and attributed to the plugin");
                    }
                    if (!cancel) data.set(JAVA_INT, SoulPlayers.PlayerInfo.game_mode, (int) value);
                }
                case SoulEntities.prop.PLAYER_MAY_FLY -> {
                    flight = value != 0;
                    flying &= flight;
                }
                case SoulEntities.prop.PLAYER_FLYING -> flying = value != 0;
                default -> throw new AssertionError(key);
            }
        }
    }

    public abstract static class Carrier extends VEntity {
        int moves;

        @Override
        public Location getLocation() {
            return new Location(world, 4, 64, 3);
        }

        boolean accepted;

        protected Carrier(VWorld world) {
            super(world, UUID.randomUUID());
        }

        @Override
        public List<Entity> getPassengers() {
            return List.of(VEntityBase.create(world, UUID.randomUUID()));
        }

        @Override
        public boolean isValid() {
            return true;
        }

        @Override
        boolean moveToHost(Location to) {
            moves++;
            return accepted;
        }
    }

    private static void check(boolean ok, String what) {
        if (!ok) throw new AssertionError(what);
        System.out.println("ok: " + what);
    }

    private static void cancelTeleport(Carrier carrier, Location at) {
        var plugin = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                SelfTestMovement.class.getClassLoader(),
                new Class<?>[] {org.bukkit.plugin.Plugin.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getName" -> "Test";
                    case "isEnabled" -> true;
                    default -> null;
                });
        var handlers = EntityTeleportEvent.getHandlerList();
        int[] calls = {0};
        var listener = new org.bukkit.plugin.RegisteredListener(
                new org.bukkit.event.Listener() {},
                (l, e) -> {
                    calls[0]++;
                    ((EntityTeleportEvent) e).setCancelled(true);
                },
                org.bukkit.event.EventPriority.NORMAL,
                plugin,
                false);
        handlers.register(listener);
        try {
            check(
                    !carrier.teleport(at) && calls[0] == 1 && carrier.moves == 0,
                    "a cancelled passenger stack never moves");
        } finally {
            handlers.unregister(listener);
        }
    }

    static void run(VWorld world) throws Throwable {
        Pilot pilot = (Pilot) Impl.constructor(Pilot.class, VWorld.class).invokeExact(world);
        pilot.setGameMode(GameMode.SPECTATOR);
        pilot.overlay = 0;
        check(pilot.getGameMode() == GameMode.SURVIVAL, "pending owner mode precedes the roster snapshot");
        pilot.overlay = null;
        check(pilot.getGameMode() == GameMode.SPECTATOR, "roster mode when the world is unavailable");
        pilot.setAllowFlight(true);
        pilot.setFlying(true);
        pilot.cancel = true;
        pilot.setGameMode(GameMode.SURVIVAL);
        check(pilot.getGameMode() == GameMode.SPECTATOR && pilot.isFlying(), "cancelled spectator exit");
        pilot.cancel = false;
        pilot.setGameMode(GameMode.SURVIVAL);
        pilot.setAllowFlight(false);
        pilot.setFlying(false);
        check(
                pilot.getGameMode() == GameMode.SURVIVAL
                        && !pilot.isFlying()
                        && !pilot.getAllowFlight()
                        && SelfTest.refuses(() -> pilot.setFlying(true), IllegalArgumentException.class),
                "ground control after spectator exit");
        pilot.setAllowFlight(true);
        pilot.setFlying(true);
        check(pilot.isFlying() && pilot.getAllowFlight(), "flight explicitly granted for a flying mob");
        pilot.setRotation(30, 20);
        pilot.setRotation(Angle.relative(15), Angle.absolute(-110));
        var rotation = java.nio.ByteBuffer.wrap(pilot.packet);
        check(
                pilot.getYaw() == 45
                        && pilot.getPitch() == -90
                        && rotation.getFloat() == 15
                        && rotation.get() == 1
                        && rotation.getFloat() == -90
                        && rotation.get() == 0
                        && !rotation.hasRemaining(),
                "player rotation updates view without teleport or velocity reset");
        for (int bits = 0; bits < 128; bits++) {
            var input = new VPlayerMore.Input(bits);
            int read = (input.isForward() ? 1 : 0)
                    | (input.isBackward() ? 2 : 0)
                    | (input.isLeft() ? 4 : 0)
                    | (input.isRight() ? 8 : 0)
                    | (input.isJump() ? 16 : 0)
                    | (input.isSneak() ? 32 : 0)
                    | (input.isSprint() ? 64 : 0);
            if (read != bits) throw new AssertionError("input " + bits);
        }
        System.out.println("ok: all 128 player input masks");
        var at = new Location(world, 3, 70, -2, 30, 15);
        var mob = (Mob) VWorldGaps.Unspawned.create(world, EntityType.ZOMBIE, at, Map.of());
        mob.setAI(false);
        mob.setGravity(false);
        mob.setFallDistance(0);
        mob.setVelocity(new Vector());
        mob.setRotation(at.getYaw(), at.getPitch());
        check(
                !mob.hasAI()
                        && !mob.hasGravity()
                        && mob.getVelocity().isZero()
                        && mob.getLocation().equals(at),
                "mob control tick fields");
        mob.setRotation(Angle.relative(12), Angle.relative(-5));
        check(mob.getYaw() == 42 && mob.getPitch() == 10, "relative yaw and pitch accumulate");
        mob.setRotation(Angle.absolute(390), Angle.relative(110));
        check(mob.getYaw() == 30 && mob.getPitch() == 90, "mixed absolute and relative angles");
        check(SelfTest.refuses(() -> mob.setVelocity(null), IllegalArgumentException.class), "null velocity rejected");
        check(
                SelfTest.refuses(() -> mob.teleport(new Location(null, 1, 2, 3)), IllegalArgumentException.class)
                        && SelfTest.refuses(
                                () -> mob.teleport(new Location(world, Double.NaN, 0, 0)),
                                IllegalArgumentException.class)
                        && !mob.teleport(at),
                "invalid targets rejected before teleport, unspawned mob stays put");
        mob.setPose(Pose.SWIMMING, true);
        check(mob.hasFixedPose() && mob.getPose() == Pose.SWIMMING, "fixed pose on a draft mob");
        mob.setPose(Pose.STANDING, false);
        check(!mob.hasFixedPose() && mob.getPose() == Pose.STANDING, "pose release on a draft mob");
        ((VEntity) mob).removedData = VWorldGaps.Unspawned.release(mob);
        mob.setPose(Pose.SLEEPING, true);
        check(mob.hasFixedPose() && mob.getPose() == Pose.SLEEPING, "removed mob retains a new fixed pose");
        Carrier carrier =
                (Carrier) Impl.constructor(Carrier.class, VWorld.class).invokeExact(world);
        cancelTeleport(carrier, at);
        check(!carrier.teleport(at) && carrier.moves == 1, "a host refusal reaches the caller for a carrier");
        carrier.accepted = true;
        check(
                carrier.teleport(at)
                        && carrier.teleport(at, TeleportCause.PLUGIN, new io.papermc.paper.entity.TeleportFlag[0])
                        && carrier.moves == 3,
                "mob teleports include passengers, with or without the varargs overload");
    }
}
