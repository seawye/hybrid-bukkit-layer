// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.destroystokyo.paper.event.server.AsyncTabCompleteEvent;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.List;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;
import org.openbukkit.jvm.Native;

/**
 * Paper's {@link AsyncTabCompleteEvent} for the commands that are not Bukkit's (Vanilla's, the
 * server's, native plugins'), from the server's {@code TAB_COMPLETE} (hybrid.events 1.30) on a
 * thread off the tick: a handler that sets it handled answers with its completions, one that
 * cancels it answers with none. Bukkit commands fire it in {@link Commands} with their completer.
 */
final class TabCompletes {
    private TabCompletes() {}

    /** Subscribes the concurrent handler; whether the server took it. */
    static boolean subscribe() {
        if (!ServerStateEvents.NATIVE) {
            return false;
        }
        var upcall = Native.upcall(TabCompletes.class, "event", HybridEvents.Fn.EventFn);
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment spec = arena.allocate(HybridEvents.SubscribeSpec.LAYOUT);
            MemorySegment out = arena.allocate(JAVA_LONG);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.size, (int) HybridEvents.SubscribeSpec.SIZE);
            spec.set(JAVA_INT, HybridEvents.SubscribeSpec.kind, HybridEvents.event.TAB_COMPLETE);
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
            complete(header.reinterpret(HybridEvents.TabCompleteEvent.SIZE));
        } catch (Throwable t) {
            Native.log(HybridCore.log_level.WARN, "Tab completion failed: " + Native.trace(t));
        }
        return HybridCore.status.OK;
    }

    private static void complete(MemorySegment e) {
        Player player = Bukkit.getPlayer(Events.uuid(e, HybridEvents.TabCompleteEvent.player));
        String line = Events.str(e, HybridEvents.TabCompleteEvent.line);
        String command = line.startsWith("/") ? line.substring(1) : line;
        int space = command.indexOf(' ');
        // A Bukkit command fires the event with its completer ({@link Commands}).
        if (player == null || (space > 0 && Commands.command(command.substring(0, space)) != null)) {
            return;
        }
        var event = new AsyncTabCompleteEvent(player, "/" + command, true, null);
        Layer.server.pluginManager.callEvent(event);
        if (event.isCancelled()) {
            e.set(JAVA_INT, HybridCore.EventHeader.cancelled, 1);
            return;
        }
        if (!event.isHandled()) {
            return;
        }
        e.set(JAVA_INT, HybridEvents.TabCompleteEvent.start, start(line));
        Events.setText(
                e.get(ADDRESS, HybridEvents.TabCompleteEvent.suggestions_out),
                json(event.completions()),
                HybridCore.text_format.PLAIN);
    }

    /** The byte offset the completions replace from: the last word of the line, as on Paper. */
    static int start(String line) {
        return line.substring(0, line.lastIndexOf(' ') + 1).getBytes(StandardCharsets.UTF_8).length;
    }

    /** The completions as the server takes them: strings, or text and tooltip. */
    static String json(List<AsyncTabCompleteEvent.Completion> completions) {
        JsonArray list = new JsonArray();
        for (AsyncTabCompleteEvent.Completion c : completions) {
            if (c.tooltip() == null) {
                list.add(c.suggestion());
            } else {
                JsonObject o = new JsonObject();
                o.addProperty("text", c.suggestion());
                o.add("tooltip", GsonComponentSerializer.gson().serializeToTree(c.tooltip()));
                list.add(o);
            }
        }
        return list.toString();
    }
}
