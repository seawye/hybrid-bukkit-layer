// SPDX-License-Identifier: GPL-3.0-only
package org.bukkit.craftbukkit.entity;

import java.util.UUID;
import org.openbukkit.VPlayer;
import org.openbukkit.VWorld;

/**
 * When tests compile separately against the packaged layer, javac restores covariant getHandle
 * bridges on the first subclass of VPlayer. Keep those methods in the CraftBukkit hierarchy so
 * LayerLoader removes them in the self test without Mojang's classes, just as in production.
 */
public abstract class PilotHandle extends VPlayer {
    protected PilotHandle(VWorld world) {
        super(world, UUID.randomUUID(), "Pilot");
    }
}
