// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.destroystokyo.paper.profile.PlayerProfile;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.net.InetAddress;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerPreLoginEvent;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * Bukkit's pre-login events ({@code AsyncPlayerPreLoginEvent}, then the deprecated {@code
 * PlayerPreLoginEvent}) on the server's login threads ({@code PLAYER_PRE_LOGIN}, hybrid.events
 * 1.10), as on Paper: handlers may wait (a ban database, an address lookup) without holding up a
 * tick, and several logins run at once. The handler runs outside the layer's lock and touches no
 * shared event state. A refusal is final: the server disconnects the player.
 */
final class PreLogin {
    private PreLogin() {}

    /** Whether the server fires the pre-login on its login threads (hybrid.events 1.10). */
    static final boolean SUPPORTED =
            !Native.table(HybridEvents.NAME, HybridEvents.MAJOR, 10).equals(MemorySegment.NULL);

    /** The native kind the pre-login events come with: their own one where the server has it. */
    static final int KIND = SUPPORTED ? HybridEvents.event.PLAYER_PRE_LOGIN : HybridEvents.event.PLAYER_LOGIN;

    /** Whether the pre-login events come on the login threads (else with the login on the tick). */
    static volatile boolean async;

    /** Subscribes the concurrent handler; whether the server took it. */
    static boolean subscribe() {
        var upcall = Native.upcall(PreLogin.class, "event", HybridEvents.Fn.EventFn);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment spec = arena.allocate(HybridEvents.SubscribeSpec.LAYOUT);
            MemorySegment out = arena.allocate(JAVA_LONG);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.size, (int) HybridEvents.SubscribeSpec.SIZE);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.kind, HybridEvents.event.PLAYER_PRE_LOGIN);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.priority, HybridCore.priority.LOWEST);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.flags, HybridEvents.subscribe_flag.CONCURRENT);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.run, upcall);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.drop, MemorySegment.NULL);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.user, MemorySegment.NULL);
            async = HybridEvents.subscribe(Native.plugin, spec, out) == HybridCore.status.OK;
        }
        return async;
    }

    private static int event(MemorySegment user, MemorySegment ctx, MemorySegment header) {
        try {
            MemorySegment e = header.reinterpret(HybridEvents.LoginEvent.SIZE);
            Component refusal = refusal(
                    Events.uuid(e, HybridEvents.LoginEvent.player),
                    Events.str(e, HybridEvents.LoginEvent.name),
                    Events.str(e, HybridEvents.LoginEvent.address),
                    hostname(e));
            if (refusal != null) {
                e.set(JAVA_INT, HybridCore.EventHeader.cancelled, 1);
                Events.setText(
                        e.get(ADDRESS, HybridEvents.LoginEvent.message_out),
                        Texts.json(refusal),
                        HybridCore.text_format.JSON);
            }
        } catch (Throwable t) {
            Native.log(HybridCore.log_level.ERROR, "Pre-login dispatch failed: " + Native.trace(t));
        }
        return HybridCore.status.OK;
    }

    /** The address and port the client connected to (its handshake), empty when the server does not tell. */
    static String hostname(MemorySegment e) {
        return NativeProps.hasEvents18() ? Events.str(e, HybridEvents.LoginEvent.hostname) : "";
    }

    /**
     * Paper's {@code AsyncPlayerPreLoginEvent} with the login's connection and handshake host: the
     * refusal message, or null when the login goes on.
     */
    static Component preLogin(String name, InetAddress inet, UUID id, PlayerProfile profile, String hostname) {
        VLoginConnection connection = new VLoginConnection(profile, inet);
        AsyncPlayerPreLoginEvent pre = new AsyncPlayerPreLoginEvent(
                name, inet, new java.net.InetSocketAddress(inet, 0), id, false, profile, hostname, connection);
        Layer.server.pluginManager.callEvent(pre);
        if (pre.getLoginResult() != AsyncPlayerPreLoginEvent.Result.ALLOWED) {
            return pre.kickMessage();
        }
        return connection.kick();
    }

    private static volatile boolean forwardingWarned;

    /**
     * Paper's {@code PlayerHandshakeEvent} of a login (before its pre-login, as Paper fires it after the
     * handshake): the fail message when a listener let the handshake fail, else null. Forwarding data a
     * listener sets (a proxy's player address, id and properties) is not taken over: the server takes a
     * proxy's forwarding from its own settings.
     */
    static Component handshake(String address, String hostname) {
        if (!Events.listens(com.destroystokyo.paper.event.player.PlayerHandshakeEvent.class)) {
            return null;
        }
        int colon = hostname.lastIndexOf(':');
        String host = colon > 0 ? hostname.substring(0, colon) : hostname;
        var event = new com.destroystokyo.paper.event.player.PlayerHandshakeEvent(host, address, true);
        Layer.server.pluginManager.callEvent(event);
        if (event.isCancelled()) {
            return null;
        }
        if (event.isFailed()) {
            return event.failMessage();
        }
        if (!forwardingWarned
                && (event.getServerHostname() != null
                        || event.getSocketAddressHostname() != null
                        || event.getUniqueId() != null
                        || event.getPropertiesJson() != null)) {
            forwardingWarned = true;
            Native.log(
                    HybridCore.log_level.WARN,
                    "A plugin's PlayerHandshakeEvent set proxy forwarding data: it is not used,"
                            + " the server takes a proxy's forwarding from its own settings");
        }
        return null;
    }

    /** Runs the pre-login listeners of a login: the refusal message, or null to let it go on. */
    @SuppressWarnings("deprecation")
    static Component refusal(UUID id, String name, String address, String hostname) {
        InetAddress inet;
        try {
            inet = InetAddress.getByName(address.isEmpty() ? "127.0.0.1" : address);
        } catch (java.net.UnknownHostException ex) {
            inet = InetAddress.getLoopbackAddress();
        }
        Component failed = handshake(address.isEmpty() ? "127.0.0.1" : address, hostname);
        if (failed != null) {
            return failed;
        }
        if (Events.listens(AsyncPlayerPreLoginEvent.class)) {
            Component refused = preLogin(name, inet, id, VProfile.create(id, name), hostname);
            if (refused != null) {
                return refused;
            }
        }
        if (Events.listens(PlayerPreLoginEvent.class)) {
            PlayerPreLoginEvent pre = new PlayerPreLoginEvent(name, inet, id);
            Layer.server.pluginManager.callEvent(pre);
            if (pre.getResult() != PlayerPreLoginEvent.Result.ALLOWED) {
                return pre.kickMessage() == null
                        ? Component.translatable("multiplayer.disconnect.generic")
                        : pre.kickMessage();
            }
        }
        return null;
    }
}
