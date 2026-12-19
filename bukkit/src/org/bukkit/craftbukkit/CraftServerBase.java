// SPDX-License-Identifier: GPL-3.0-only
package org.bukkit.craftbukkit;

import org.openbukkit.NmsMode;
import org.openbukkit.VServer;

/**
 * The superclass of the server object, whose generated class is named
 * {@code org.bukkit.craftbukkit.CraftServer}, as on Paper: plugins find the server
 * implementation's package (unversioned, as on current Paper) through that name and cast to it.
 * In NMS mode {@link #getServer()} is the shadow {@code MinecraftServer}.
 */
public abstract class CraftServerBase extends VServer {
    protected CraftServerBase() {}

    /**
     * Paper's {@code CraftServer.worlds} map (WorldEdit's {@code PaperweightAdapter} reads and
     * removes temporary regen worlds from it by reflection), backed live by {@link #getWorlds()}.
     */
    @SuppressWarnings("this-escape")
    @org.openbukkit.Impl.Mirrored
    public final java.util.Map<String, org.bukkit.World> worlds = new WorldMap(this);

    private static final class WorldMap extends java.util.AbstractMap<String, org.bukkit.World> {
        private final CraftServerBase server;

        WorldMap(CraftServerBase server) {
            this.server = server;
        }

        @Override
        public java.util.Set<Entry<String, org.bukkit.World>> entrySet() {
            java.util.List<org.bukkit.World> list = server.getWorlds();
            java.util.Map<String, org.bukkit.World> snapshot = new java.util.LinkedHashMap<>(list.size());
            for (org.bukkit.World w : list) {
                snapshot.put(w.getName(), w);
            }
            return java.util.Collections.unmodifiableMap(snapshot).entrySet();
        }

        @Override
        public org.bukkit.World get(Object key) {
            return key instanceof String name ? server.getWorld(name) : null;
        }

        @Override
        public boolean containsKey(Object key) {
            return get(key) != null;
        }

        @Override
        public org.bukkit.World remove(Object key) {
            if (!(key instanceof String name)) {
                return null;
            }
            org.bukkit.World w = server.getWorld(name);
            if (w != null) {
                server.unloadWorld(w, false);
            }
            return w;
        }
    }

    /** How often the server was reloaded ({@code /reload}); plugins read it to tell a reload from a start. */
    public int reloadCount;

    @Override
    public void reload() {
        reloadCount++;
        super.reload();
    }

    /** Mirrored: plugins look it up as a method of CraftServer itself (SCore, Take It Out). */
    @org.openbukkit.Impl.Mirrored
    public net.minecraft.server.dedicated.DedicatedServer getServer() {
        NmsMode.require("CraftServer.getServer");
        return (net.minecraft.server.dedicated.DedicatedServer) NmsMode.server();
    }

    @org.openbukkit.Impl.Mirrored
    public net.minecraft.server.dedicated.DedicatedPlayerList getHandle() {
        return getServer().getPlayerList();
    }

    /** The chunk generator bukkit.yml names for a world ({@code worlds.<name>.generator}); null when none. */
    public org.bukkit.generator.ChunkGenerator getGenerator(String world) {
        return namedChunkGenerator(world);
    }

    /** The biome provider of the generator bukkit.yml names for a world; null when none. */
    public org.bukkit.generator.BiomeProvider getBiomeProvider(String world) {
        return namedBiomeProvider(world);
    }
}
