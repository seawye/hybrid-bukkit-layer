// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit.compat.floodgate;

import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/**
 * Forms sent through the Bedrock frontend ({@code bedrock_send_form}) and their answers
 * ({@code BEDROCK_FORM_RESPONSE}, on the global owner): the answer, {@code "null"} when the
 * player closed the form, goes to the form's handler.
 */
final class Forms {
    private Forms() {}

    /** Takes the answer of a form (its JSON, or {@code "null"}). */
    interface Answer {
        void accept(String data) throws Exception;
    }

    private record Pending(UUID player, Answer answer) {}

    /** Sent forms by id; guarded by the class (an answer may come before {@code send} stored it). */
    private static final Map<Integer, Pending> PENDING = new HashMap<>();

    static synchronized boolean send(UUID player, String json, Answer answer) {
        if (!OpenBukkitFloodgateApi.SUPPORTED || player == null || json == null) {
            return false;
        }
        var s = Native.scratch();
        MemorySegment out = s.alloc(4);
        if (HybridBedrock.send_form(Native.plugin, s.uuid(player), s.str(json), out) != HybridCore.status.OK) {
            return false;
        }
        PENDING.put(out.get(JAVA_INT, 0), new Pending(player, answer));
        return true;
    }

    static void answer(MemorySegment header) {
        MemorySegment e = header.reinterpret(HybridEvents.FormResponseEvent.SIZE);
        int id = e.get(JAVA_INT, HybridEvents.FormResponseEvent.form);
        UUID player = Native.uuid(e.asSlice(HybridEvents.FormResponseEvent.player, HybridCore.Uuid.SIZE));
        Pending pending;
        synchronized (Forms.class) {
            pending = PENDING.get(id);
            if (pending == null || !pending.player.equals(player)) {
                return;
            }
            PENDING.remove(id);
        }
        String data = e.get(JAVA_INT, HybridEvents.FormResponseEvent.closed) != 0
                ? "null"
                : Native.string(e.asSlice(HybridEvents.FormResponseEvent.data, HybridCore.Str.SIZE));
        try {
            pending.answer.accept(data);
        } catch (Throwable t) {
            Native.log(HybridCore.log_level.ERROR, "[floodgate] A form handler failed: " + Native.trace(t));
        }
    }

    static synchronized void forget(UUID player) {
        PENDING.values().removeIf(p -> p.player.equals(player));
    }
}
