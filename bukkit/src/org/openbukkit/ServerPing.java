// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.destroystokyo.paper.event.server.PaperServerListPingEvent;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.net.InetSocketAddress;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;
import org.openbukkit.jvm.Native;

/**
 * Paper's server list ping ({@link PaperServerListPingEvent}) from the server's own event
 * ({@code SERVER_LIST_PING}, hybrid.events 1.30): it fires on a thread of the server's network
 * side for each status request, with the status the server would send, and the handlers' changes go
 * back into it. Servers without the event keep the packet path of {@link ServerPackets}.
 */
final class ServerPing {
    private ServerPing() {}

    /** Whether the server fires the ping itself. */
    static boolean supported() {
        return ServerStateEvents.NATIVE;
    }

    /** Subscribes the concurrent handler; whether the server took it. */
    static boolean subscribe() {
        var upcall = Native.upcall(ServerPing.class, "event", HybridEvents.Fn.EventFn);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment spec = arena.allocate(HybridEvents.SubscribeSpec.LAYOUT);
            MemorySegment out = arena.allocate(JAVA_LONG);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.size, (int) HybridEvents.SubscribeSpec.SIZE);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.kind, HybridEvents.event.SERVER_LIST_PING);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.priority, HybridCore.priority.LOWEST);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.flags, HybridEvents.subscribe_flag.CONCURRENT);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.run, upcall);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.drop, MemorySegment.NULL);
            spec.set(ADDRESS, HybridEvents.SubscribeSpec.user, MemorySegment.NULL);
            return HybridEvents.subscribe(Native.plugin, spec, out) == HybridCore.status.OK;
        }
    }

    private static int event(MemorySegment user, MemorySegment ctx, MemorySegment header) {
        try {
            ping(header.reinterpret(HybridEvents.ServerListPingEvent.SIZE));
        } catch (Throwable t) {
            Native.log(HybridCore.log_level.ERROR, "Server list ping dispatch failed: " + Native.trace(t));
        }
        return HybridCore.status.OK;
    }

    private static void ping(MemorySegment e) {
        String motdJson = Events.str(e, HybridEvents.ServerListPingEvent.motd);
        Component motd = motdJson.isEmpty()
                ? Component.empty()
                : GsonComponentSerializer.gson().deserialize(motdJson);
        String favicon = Events.str(e, HybridEvents.ServerListPingEvent.favicon);
        VServerIcon icon = favicon.isEmpty() ? null : new VServerIcon(favicon);
        String hostname = Events.str(e, HybridEvents.ServerListPingEvent.hostname);
        int protocol = e.get(JAVA_INT, HybridEvents.ServerListPingEvent.protocol);
        var client = new ServerPackets.Client(
                ServerPackets.address(Events.str(e, HybridEvents.ServerListPingEvent.address)),
                e.get(JAVA_INT, HybridEvents.ServerListPingEvent.client_protocol),
                virtualHost(hostname));
        String version = Events.str(e, HybridEvents.ServerListPingEvent.version);
        var ping = new ServerPackets.Ping(
                client,
                motd,
                e.get(JAVA_INT, HybridEvents.ServerListPingEvent.online),
                e.get(JAVA_INT, HybridEvents.ServerListPingEvent.max),
                version,
                protocol,
                icon);
        String sample = Events.str(e, HybridEvents.ServerListPingEvent.sample);
        if (!sample.isEmpty()) {
            for (JsonElement el : JsonParser.parseString(sample).getAsJsonArray()) {
                JsonObject p = el.getAsJsonObject();
                ping.getListedPlayers()
                        .add(new PaperServerListPingEvent.ListedPlayerInfo(
                                p.get("name").getAsString(),
                                UUID.fromString(p.get("id").getAsString())));
            }
        }
        ping.setHidePlayers(e.get(JAVA_INT, HybridEvents.ServerListPingEvent.hide_players) != 0);
        Bukkit.getPluginManager().callEvent(ping);
        if (ping.isCancelled()) {
            e.set(JAVA_INT, HybridCore.EventHeader.cancelled, 1);
            return;
        }
        e.set(JAVA_INT, HybridEvents.ServerListPingEvent.online, ping.getNumPlayers());
        e.set(JAVA_INT, HybridEvents.ServerListPingEvent.max, ping.getMaxPlayers());
        e.set(JAVA_INT, HybridEvents.ServerListPingEvent.hide_players, ping.shouldHidePlayers() ? 1 : 0);
        e.set(JAVA_INT, HybridEvents.ServerListPingEvent.protocol, ping.getProtocolVersion());
        String newMotd = GsonComponentSerializer.gson().serialize(ping.motd());
        if (!newMotd.equals(motdJson)) {
            Events.setText(e.get(ADDRESS, HybridEvents.ServerListPingEvent.motd_out), newMotd, HybridCore.text_format.JSON);
        }
        if (!ping.getVersion().equals(version)) {
            Events.setText(
                    e.get(ADDRESS, HybridEvents.ServerListPingEvent.version_out),
                    ping.getVersion(),
                    HybridCore.text_format.PLAIN);
        }
        String newIcon = ping.getServerIcon() instanceof VServerIcon i && i.getData() != null ? i.getData() : "";
        if (!newIcon.equals(favicon)) {
            Events.setText(
                    e.get(ADDRESS, HybridEvents.ServerListPingEvent.favicon_out), newIcon, HybridCore.text_format.PLAIN);
        }
        JsonArray listed = new JsonArray();
        for (PaperServerListPingEvent.ListedPlayerInfo info : ping.getListedPlayers()) {
            JsonObject entry = new JsonObject();
            entry.addProperty("name", info.name());
            entry.addProperty("id", info.id().toString());
            listed.add(entry);
        }
        String newSample = listed.toString();
        if (!newSample.equals(
                sample.isEmpty() ? "[]" : JsonParser.parseString(sample).toString())) {
            Events.setText(
                    e.get(ADDRESS, HybridEvents.ServerListPingEvent.sample_out), newSample, HybridCore.text_format.PLAIN);
        }
    }

    /** The host and port the client connected to ({@code host:port}); null when the server did not tell. */
    static InetSocketAddress virtualHost(String hostname) {
        int colon = hostname.lastIndexOf(':');
        if (hostname.isEmpty() || colon <= 0) {
            return null;
        }
        try {
            return InetSocketAddress.createUnresolved(
                    hostname.substring(0, colon), Integer.parseInt(hostname.substring(colon + 1)));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
