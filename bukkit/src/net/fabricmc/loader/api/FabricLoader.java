// SPDX-License-Identifier: GPL-3.0-only
package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.Collection;
import java.util.Optional;
import org.openbukkit.mods.ModDiscovery;

/**
 * Minimal {@code FabricLoader} facade for Phase M1 hybrid server mod discovery on Hybrid.
 */
public final class FabricLoader {
    private static final FabricLoader INSTANCE = new FabricLoader();

    private FabricLoader() {}

    public static FabricLoader getInstance() {
        return INSTANCE;
    }

    public boolean isModLoaded(String id) {
        return ModDiscovery.isLoaded(id);
    }

    public Optional<ModContainer> getModContainer(String id) {
        return ModDiscovery.find(id).map(ModContainer::of);
    }

    public Collection<ModContainer> getAllMods() {
        return ModDiscovery.all().stream().map(ModContainer::of).toList();
    }

    public Path getGameDir() {
        return ModDiscovery.gameDir();
    }

    public Path getConfigDir() {
        return ModDiscovery.gameDir().resolve("config");
    }

    public boolean isDevelopmentEnvironment() {
        return false;
    }
}
