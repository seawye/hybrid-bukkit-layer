// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.io.ByteArrayOutputStream;
import java.util.UUID;

/**
 * Network packet events that run on the network thread: a short or malformed body is ignored
 * without an error, and a spawn packet builds the tracked entity from the packet itself instead
 * of asking the server for its location outside the world's owner.
 */
final class SelfTestPackets {
    private SelfTestPackets() {}

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    static void run(VWorld world) {
        UUID tracked = UUID.randomUUID();
        byte[] valid = spawnBody(7, 300, tracked, 42, 1.5, 64.25, -3.75, 15f, 90f);
        ServerPackets.Spawn spawn = ServerPackets.parseSpawn(valid);
        check(
                spawn != null
                        && spawn.networkId() == 300
                        && spawn.id().equals(tracked)
                        && spawn.typeId() == 42
                        && spawn.x() == 1.5
                        && spawn.y() == 64.25
                        && spawn.z() == -3.75
                        && Math.abs(spawn.yaw() - 90f) < 1f
                        && Math.abs(spawn.pitch() - 15f) < 1f,
                "add_entity body parsed");
        byte[] badVarInt = new byte[60];
        java.util.Arrays.fill(badVarInt, (byte) 0x80);
        check(
                ServerPackets.parseSpawn(null) == null
                        && ServerPackets.parseSpawn(new byte[0]) == null
                        && ServerPackets.parseSpawn(new byte[] {1, 2, 3}) == null
                        && ServerPackets.parseSpawn(java.util.Arrays.copyOf(valid, 20)) == null
                        && ServerPackets.parseSpawn(java.util.Arrays.copyOf(valid, 44)) == null
                        && ServerPackets.parseSpawn(badVarInt) == null,
                "short, empty or malformed add_entity body is ignored");

        UUID viewerId = UUID.randomUUID();
        VPlayer viewer = VPlayer.create(world, viewerId, "Viewer");
        Layer.server.players.put(viewerId, viewer);
        try {
            check(
                    ServerPackets.track(0, viewerId, "127.0.0.1", new byte[0]) == null
                            && ServerPackets.track(0, viewerId, "127.0.0.1", new byte[] {1}) == null
                            && ServerPackets.track(0, viewerId, "127.0.0.1", java.util.Arrays.copyOf(valid, 20))
                                    == null,
                    "track ignores a short body");
            check(
                    ServerPackets.track(0, viewerId, "127.0.0.1", valid) == null,
                    "track outside the world owner does not throw");
            org.bukkit.entity.Entity entity = ServerPackets.entityFor(
                    viewer, tracked, 300, 42, world, 1.5, 64.25, -3.75, 90f, 15f);
            org.bukkit.Location at = entity == null ? null : entity.getLocation();
            check(
                    entity != null
                            && entity.getUniqueId().equals(tracked)
                            && entity.getType() == org.bukkit.entity.EntityType.UNKNOWN
                            && entity.getWorld() == world
                            && entity.getEntityId() == 300
                            && entity.isValid()
                            && at != null
                            && at.getWorld() == world
                            && at.getX() == 1.5
                            && at.getY() == 64.25
                            && at.getZ() == -3.75
                            && Math.abs(at.getYaw() - 90f) < 1f
                            && Math.abs(at.getPitch() - 15f) < 1f,
                    "tracked entity built from the packet without a server lookup");
        } finally {
            Layer.server.players.remove(viewerId, viewer);
        }
    }

    private static byte[] spawnBody(
            int packetId,
            int networkId,
            UUID id,
            int typeId,
            double x,
            double y,
            double z,
            float pitch,
            float yaw) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        writeVarInt(out, packetId);
        writeVarInt(out, networkId);
        for (int i = 7; i >= 0; i--) {
            out.write((int) (id.getMostSignificantBits() >>> (i * 8)) & 0xff);
        }
        for (int i = 7; i >= 0; i--) {
            out.write((int) (id.getLeastSignificantBits() >>> (i * 8)) & 0xff);
        }
        writeVarInt(out, typeId);
        writeDouble(out, x);
        writeDouble(out, y);
        writeDouble(out, z);
        out.write(0); // movement: LpVec3 zero
        out.write(Math.round(pitch * 256.0f / 360.0f) & 0xff);
        out.write(Math.round(yaw * 256.0f / 360.0f) & 0xff);
        out.write(0); // head yaw
        writeVarInt(out, 0); // data
        return out.toByteArray();
    }

    private static void writeVarInt(ByteArrayOutputStream out, int value) {
        while ((value & ~0x7f) != 0) {
            out.write((value & 0x7f) | 0x80);
            value >>>= 7;
        }
        out.write(value);
    }

    private static void writeDouble(ByteArrayOutputStream out, double value) {
        long bits = Double.doubleToLongBits(value);
        for (int i = 7; i >= 0; i--) {
            out.write((int) (bits >>> (i * 8)) & 0xff);
        }
    }
}
