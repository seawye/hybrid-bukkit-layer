// SPDX-License-Identifier: GPL-3.0-only
package net.fabricmc.loader.api;

import java.nio.file.Path;
import java.util.List;
import org.openbukkit.mods.ModDiscovery;

/** Minimal Fabric {@code ModContainer} facade backed by Hybrid's {@link ModDiscovery}. */
public interface ModContainer {
    String getId();

    String getName();

    String getVersion();

    List<Path> getRootPaths();

    static ModContainer of(ModDiscovery.ModInfo info) {
        return new ModContainer() {
            @Override
            public String getId() {
                return info.id();
            }

            @Override
            public String getName() {
                return info.name();
            }

            @Override
            public String getVersion() {
                return info.version();
            }

            @Override
            public List<Path> getRootPaths() {
                return List.of(info.jarFile());
            }
        };
    }
}
