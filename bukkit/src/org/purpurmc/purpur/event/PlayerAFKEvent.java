// SPDX-License-Identifier: GPL-3.0-only
package org.purpurmc.purpur.event;

import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Fired when a player enters or leaves AFK state on Purpur-compatible servers.
 */
public class PlayerAFKEvent extends PlayerEvent implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();

    private final boolean setAfk;
    private final boolean shouldBroadcast;
    private String broadcastMsg;
    private boolean cancel;

    public PlayerAFKEvent(
            @NotNull Player player, boolean setAfk, boolean shouldBroadcast, @Nullable String broadcastMsg) {
        super(player);
        this.setAfk = setAfk;
        this.shouldBroadcast = shouldBroadcast;
        this.broadcastMsg = broadcastMsg;
    }

    public boolean isGoingAfk() {
        return setAfk;
    }

    public boolean shouldBroadcast() {
        return shouldBroadcast;
    }

    @Nullable
    public String getBroadcastMsg() {
        return broadcastMsg;
    }

    public void setBroadcastMsg(@Nullable String broadcastMsg) {
        this.broadcastMsg = broadcastMsg;
    }

    @Override
    public boolean isCancelled() {
        return cancel;
    }

    @Override
    public void setCancelled(boolean cancel) {
        this.cancel = cancel;
    }

    @Override
    @NotNull
    public HandlerList getHandlers() {
        return HANDLERS;
    }

    @NotNull
    public static HandlerList getHandlerList() {
        return HANDLERS;
    }
}
