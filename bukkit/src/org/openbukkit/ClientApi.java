// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_FLOAT;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import java.lang.foreign.MemorySegment;
import java.lang.ref.Cleaner;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.openbukkit.abi.HybridClient;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.jvm.Native;

/**
 * What single players see through {@code hybrid.client}: boss bars, scoreboards, borders,
 * animations and the other views the host keeps per viewer and sends again when a client lost
 * them (a world change, a respawn, a reconfiguration). Without the interface ({@link #on} false)
 * the callers write Vanilla's packets themselves.
 */
final class ClientApi {
    private ClientApi() {}

    /** Releases host handles of bars and boards nobody references any more. */
    static final Cleaner CLEANER = Cleaner.create();

    /**
     * The JVM option {@code -Dopenbukkit.client-views=packets} keeps the layer's own packets even on
     * servers with {@code hybrid.client} (to compare both paths, or to work around a host).
     */
    private static final boolean PACKETS_ONLY = "packets".equals(System.getProperty("openbukkit.client-views"));

    /** Whether the server keeps client views ({@code hybrid.client}). */
    static boolean on() {
        return !PACKETS_ONLY && HybridClient.available();
    }

    /**
     * The outcome of a call: true when done, false when the player (or the one viewer named) is
     * offline; a refused argument throws {@link IllegalArgumentException}, anything else
     * {@link IllegalStateException}.
     */
    static boolean ok(int status) {
        if (status == HybridCore.status.OK) {
            return true;
        }
        if (status == HybridCore.status.NOT_FOUND) {
            return false;
        }
        if (status == HybridCore.status.INVALID_ARGUMENT) {
            throw new IllegalArgumentException(Native.lastError());
        }
        throw new IllegalStateException("hybrid.client: " + Native.lastError());
    }

    /** A record of {@code size} bytes with its size field at {@code sizeField}. */
    private static MemorySegment record(Native.Scratch s, long size, long sizeField) {
        MemorySegment r = s.alloc(size);
        r.set(JAVA_INT, sizeField, (int) size);
        return r;
    }

    private static void text(Native.Scratch s, MemorySegment rec, long offset, Component c) {
        MemorySegment.copy(EntityApi.json(s, Texts.json(c)), 0, rec, offset, HybridCore.Text.SIZE);
    }

    private static void str(Native.Scratch s, MemorySegment rec, long offset, String value) {
        MemorySegment.copy(s.str(value), 0, rec, offset, HybridCore.Str.SIZE);
    }

    /** An {@code Items<Uuid>} of players. */
    static MemorySegment viewers(Native.Scratch s, Collection<UUID> players) {
        MemorySegment data = s.alloc(Math.max(1, players.size()) * HybridCore.Uuid.SIZE);
        int i = 0;
        for (UUID p : players) {
            MemorySegment.copy(s.uuid(p), 0, data, i * HybridCore.Uuid.SIZE, HybridCore.Uuid.SIZE);
            i++;
        }
        return s.items(data, i);
    }

    /** An {@code Items<Str>}. */
    private static MemorySegment strings(Native.Scratch s, Collection<String> values) {
        MemorySegment data = s.alloc(Math.max(1, values.size()) * HybridCore.Str.SIZE);
        int i = 0;
        for (String v : values) {
            MemorySegment.copy(s.str(v), 0, data, i * HybridCore.Str.SIZE, HybridCore.Str.SIZE);
            i++;
        }
        return s.items(data, i);
    }

    /** A {@code Bytes}. */
    static MemorySegment bytes(Native.Scratch s, byte[] value) {
        MemorySegment data = s.alloc(Math.max(1, value.length));
        MemorySegment.copy(value, 0, data, JAVA_BYTE, 0, value.length);
        MemorySegment b = s.alloc(HybridCore.Bytes.SIZE);
        b.set(ADDRESS, HybridCore.Bytes.ptr, data);
        b.set(JAVA_LONG, HybridCore.Bytes.len, value.length);
        return b;
    }

    // ----- Boss bars

    private static MemorySegment barSpec(Native.Scratch s, VBossBars.Look look) {
        MemorySegment spec = record(s, HybridClient.BarSpec.SIZE, HybridClient.BarSpec.size);
        text(s, spec, HybridClient.BarSpec.name, look.name());
        spec.set(JAVA_FLOAT, HybridClient.BarSpec.progress, look.progress());
        spec.set(JAVA_INT, HybridClient.BarSpec.color, look.color());
        spec.set(JAVA_INT, HybridClient.BarSpec.style, look.overlay());
        spec.set(JAVA_INT, HybridClient.BarSpec.flags, look.flags());
        return spec;
    }

    /** A boss bar shown to nobody yet; released when {@code owner} is gone. */
    static long barCreate(Object owner, VBossBars.Look look) {
        var s = Native.scratch();
        MemorySegment out = s.alloc(Long.BYTES);
        ok(HybridClient.bar_create(Native.plugin, barSpec(s, look), out));
        long handle = out.get(JAVA_LONG, 0);
        CLEANER.register(owner, () -> HybridClient.bar_release(Native.plugin, handle));
        return handle;
    }

    static void barSet(long bar, VBossBars.Look look) {
        var s = Native.scratch();
        ok(HybridClient.bar_set(Native.plugin, bar, barSpec(s, look)));
    }

    static void barShow(long bar, Collection<UUID> players, boolean shown) {
        if (players.isEmpty()) {
            return;
        }
        var s = Native.scratch();
        ok(HybridClient.bar_show(Native.plugin, bar, viewers(s, players), shown ? 1 : 0));
    }

    // ----- Scoreboards

    /** A board shown to nobody yet; released when {@code owner} is gone. */
    static long boardCreate(Object owner) {
        var s = Native.scratch();
        MemorySegment out = s.alloc(Long.BYTES);
        ok(HybridClient.board_create(Native.plugin, out));
        long handle = out.get(JAVA_LONG, 0);
        CLEANER.register(owner, () -> HybridClient.board_release(Native.plugin, handle));
        return handle;
    }

    /** A number format as {@code hybrid.scoreboard} passes it: kind and JSON value. */
    record Format(int kind, Component value) {}

    static void boardObjective(long board, String name, Component display, boolean hearts, Format format) {
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.ObjectiveSpec.SIZE, HybridClient.ObjectiveSpec.size);
        str(s, spec, HybridClient.ObjectiveSpec.name, name);
        text(s, spec, HybridClient.ObjectiveSpec.display, display);
        spec.set(
                JAVA_INT,
                HybridClient.ObjectiveSpec.render_type,
                hearts
                        ? org.openbukkit.abi.HybridScoreboard.render_type.HEARTS
                        : org.openbukkit.abi.HybridScoreboard.render_type.INTEGER);
        spec.set(JAVA_INT, HybridClient.ObjectiveSpec.number_format, format.kind());
        text(s, spec, HybridClient.ObjectiveSpec.format_value, format.value());
        ok(HybridClient.board_objective(Native.plugin, board, spec));
    }

    static void boardObjectiveRemove(long board, String name) {
        var s = Native.scratch();
        ok(HybridClient.board_objective_remove(Native.plugin, board, s.str(name)));
    }

    static void boardDisplay(long board, int slot, String objective) {
        var s = Native.scratch();
        ok(HybridClient.board_display(Native.plugin, board, slot, s.str(objective)));
    }

    static void boardScore(long board, String objective, String holder, int value, Component display, Format format) {
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.ScoreSpec.SIZE, HybridClient.ScoreSpec.size);
        spec.set(JAVA_INT, HybridClient.ScoreSpec.value, value);
        if (display == null) {
            MemorySegment.copy(
                    s.text("", HybridCore.text_format.PLAIN), 0, spec, HybridClient.ScoreSpec.display, HybridCore.Text.SIZE);
        } else {
            text(s, spec, HybridClient.ScoreSpec.display, display);
        }
        spec.set(JAVA_INT, HybridClient.ScoreSpec.number_format, format.kind());
        text(s, spec, HybridClient.ScoreSpec.format_value, format.value());
        ok(HybridClient.board_score(Native.plugin, board, s.str(objective), s.str(holder), spec));
    }

    /** Resets a holder's score; an empty objective: in every objective. */
    static void boardScoreReset(long board, String objective, String holder) {
        var s = Native.scratch();
        ok(HybridClient.board_score_reset(Native.plugin, board, s.str(objective), s.str(holder)));
    }

    /** A team's state as {@code TeamSpec} takes it (the options in their {@code /team modify} forms). */
    record Team(
            String name,
            Component display,
            Component prefix,
            Component suffix,
            String color,
            boolean friendlyFire,
            boolean seeInvisibles,
            String nametag,
            String deathMessages,
            String collision) {}

    static void boardTeam(long board, Team t) {
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.TeamSpec.SIZE, HybridClient.TeamSpec.size);
        str(s, spec, HybridClient.TeamSpec.name, t.name());
        text(s, spec, HybridClient.TeamSpec.display, t.display());
        text(s, spec, HybridClient.TeamSpec.prefix, t.prefix());
        text(s, spec, HybridClient.TeamSpec.suffix, t.suffix());
        str(s, spec, HybridClient.TeamSpec.color, t.color());
        spec.set(
                JAVA_INT,
                HybridClient.TeamSpec.flags,
                (t.friendlyFire() ? HybridClient.team_flag.FRIENDLY_FIRE : 0)
                        | (t.seeInvisibles() ? HybridClient.team_flag.SEE_FRIENDLY_INVISIBLES : 0));
        str(s, spec, HybridClient.TeamSpec.nametag_visibility, t.nametag());
        str(s, spec, HybridClient.TeamSpec.death_message_visibility, t.deathMessages());
        str(s, spec, HybridClient.TeamSpec.collision_rule, t.collision());
        ok(HybridClient.board_team(Native.plugin, board, spec));
    }

    static void boardTeamRemove(long board, String name) {
        var s = Native.scratch();
        ok(HybridClient.board_team_remove(Native.plugin, board, s.str(name)));
    }

    static void boardTeamMembers(long board, String team, Collection<String> holders, boolean add) {
        if (holders.isEmpty()) {
            return;
        }
        var s = Native.scratch();
        ok(HybridClient.board_team_members(Native.plugin, board, s.str(team), strings(s, holders), add ? 1 : 0));
    }

    /** Shows a board to a player; 0 the main scoreboard. */
    static void boardShow(UUID player, long board) {
        var s = Native.scratch();
        ok(HybridClient.board_show(Native.plugin, s.uuid(player), board));
    }

    // ----- Borders

    /** A player's own border; null: its world's again. */
    static void setBorder(
            UUID player, double[] centerSizeTarget, long lerpTicks, int warningBlocks, int warningSeconds) {
        var s = Native.scratch();
        MemorySegment spec = MemorySegment.NULL;
        if (centerSizeTarget != null) {
            spec = record(s, HybridClient.ClientBorder.SIZE, HybridClient.ClientBorder.size);
            spec.set(JAVA_DOUBLE, HybridClient.ClientBorder.center_x, centerSizeTarget[0]);
            spec.set(JAVA_DOUBLE, HybridClient.ClientBorder.center_z, centerSizeTarget[1]);
            spec.set(JAVA_DOUBLE, HybridClient.ClientBorder.diameter, centerSizeTarget[2]);
            spec.set(JAVA_DOUBLE, HybridClient.ClientBorder.target, centerSizeTarget[3]);
            spec.set(JAVA_LONG, HybridClient.ClientBorder.lerp_ticks, lerpTicks);
            spec.set(JAVA_INT, HybridClient.ClientBorder.warning_blocks, warningBlocks);
            spec.set(JAVA_INT, HybridClient.ClientBorder.warning_time, warningSeconds);
        }
        ok(HybridClient.set_border(Native.plugin, s.uuid(player), spec));
    }

    // ----- One-shots

    /** An animation of an entity ({@code animate}). */
    record Animation(int kind, int target, int amount, float yaw, int data) {
        static Animation swing(boolean main) {
            return new Animation(
                    main ? HybridClient.animation.SWING_MAIN_HAND : HybridClient.animation.SWING_OFF_HAND, 0, 0, 0, 0);
        }

        static Animation hurt(float yaw) {
            return new Animation(HybridClient.animation.HURT, 0, 0, yaw, 0);
        }

        static Animation pickup(int item, int amount) {
            return new Animation(HybridClient.animation.PICKUP, item, amount, 0, 0);
        }

        static Animation event(int event) {
            return new Animation(HybridClient.animation.ENTITY_EVENT, 0, 0, 0, event & 0xFF);
        }

        /** Vanilla's packet of the animation, for servers without {@code hybrid.client}. */
        ClientPackets.Packet packet(int entity) {
            if (kind == HybridClient.animation.HURT) {
                return ClientPackets.of(
                        "minecraft:hurt_animation",
                        new ClientPackets.Buf().varInt(entity).f32(yaw));
            }
            if (kind == HybridClient.animation.PICKUP) {
                return ClientPackets.of(
                        "minecraft:take_item_entity",
                        new ClientPackets.Buf().varInt(target).varInt(entity).varInt(amount));
            }
            if (kind == HybridClient.animation.ENTITY_EVENT) {
                return ClientPackets.of(
                        "minecraft:entity_event",
                        new ClientPackets.Buf().i32(entity).u8(data));
            }
            int action = kind == HybridClient.animation.SWING_OFF_HAND ? 3 : 0;
            return ClientPackets.of(
                    "minecraft:animate", new ClientPackets.Buf().varInt(entity).u8(action));
        }
    }

    /** An animation of the entity with network id {@code entity} for players. */
    static void animate(int entity, Animation a, Collection<UUID> players) {
        if (players.isEmpty()) {
            return;
        }
        if (!on()) {
            ClientPackets.Packet p = a.packet(entity);
            for (UUID v : players) {
                ClientPackets.send(v, p);
            }
            return;
        }
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.AnimationSpec.SIZE, HybridClient.AnimationSpec.size);
        spec.set(JAVA_INT, HybridClient.AnimationSpec.kind, a.kind());
        spec.set(JAVA_INT, HybridClient.AnimationSpec.target, a.target());
        spec.set(JAVA_INT, HybridClient.AnimationSpec.amount, a.amount());
        spec.set(JAVA_FLOAT, HybridClient.AnimationSpec.yaw, a.yaw());
        spec.set(JAVA_INT, HybridClient.AnimationSpec.data, a.data());
        ok(HybridClient.animate(Native.plugin, entity, spec, viewers(s, players)));
    }

    static void blockDamage(UUID player, Location at, int source, int stage) {
        // Keys and world handles first: looking them up may use this thread's scratch memory.
        long world = Api.handle(((VWorld) at.getWorld()).id);
        var s = Native.scratch();
        ok(HybridClient.block_damage(
                Native.plugin,
                s.world(world),
                s.pos(at.getBlockX(), at.getBlockY(), at.getBlockZ()),
                source,
                stage,
                viewers(s, List.of(player))));
    }

    /** A level event for players; none: the world's players within 64 blocks. */
    static void levelEvent(Location at, int event, int data, Collection<UUID> players) {
        long world = Api.handle(((VWorld) at.getWorld()).id);
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.LevelEventSpec.SIZE, HybridClient.LevelEventSpec.size);
        MemorySegment.copy(
                s.pos(at.getBlockX(), at.getBlockY(), at.getBlockZ()),
                0,
                spec,
                HybridClient.LevelEventSpec.pos,
                HybridCore.BlockPos.SIZE);
        spec.set(JAVA_INT, HybridClient.LevelEventSpec.event, event);
        spec.set(JAVA_INT, HybridClient.LevelEventSpec.data, data);
        ok(HybridClient.level_event(Native.plugin, s.world(world), spec, viewers(s, players)));
    }

    static void showHealth(UUID player, float health, int food, float saturation) {
        var s = Native.scratch();
        ok(HybridClient.show_health(Native.plugin, s.uuid(player), health, food, saturation));
    }

    static void showExperience(UUID player, float progress, int level, int total) {
        var s = Native.scratch();
        ok(HybridClient.show_experience(Native.plugin, s.uuid(player), progress, level, total));
    }

    static void showEffect(UUID player, int entity, String effect, int amplifier, int duration, int flags) {
        int key = Api.key(effect);
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.ShownEffect.SIZE, HybridClient.ShownEffect.size);
        spec.set(JAVA_INT, HybridClient.ShownEffect.effect, key);
        spec.set(JAVA_INT, HybridClient.ShownEffect.amplifier, amplifier);
        spec.set(JAVA_INT, HybridClient.ShownEffect.duration, duration);
        spec.set(JAVA_INT, HybridClient.ShownEffect.flags, flags);
        ok(HybridClient.show_effect(Native.plugin, s.uuid(player), entity, spec));
    }

    static void hideEffect(UUID player, int entity, String effect) {
        int key = Api.key(effect);
        var s = Native.scratch();
        ok(HybridClient.hide_effect(Native.plugin, s.uuid(player), entity, key));
    }

    static void clearTitle(UUID player, boolean reset) {
        var s = Native.scratch();
        ok(HybridClient.clear_title(Native.plugin, s.uuid(player), reset ? 1 : 0));
    }

    static void showScreen(UUID player, int screen) {
        var s = Native.scratch();
        ok(HybridClient.show_screen(Native.plugin, s.uuid(player), screen));
    }

    /** Turns a player's view to a point or (entity id 0 or more) an entity. */
    static void lookAt(UUID player, int anchor, double x, double y, double z, int entity, int entityAnchor) {
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.LookSpec.SIZE, HybridClient.LookSpec.size);
        spec.set(JAVA_INT, HybridClient.LookSpec.flags, entity >= 0 ? HybridClient.look_flag.AT_ENTITY : 0);
        spec.set(JAVA_INT, HybridClient.LookSpec.anchor, anchor);
        MemorySegment.copy(s.vec3(x, y, z), 0, spec, HybridClient.LookSpec.pos, HybridCore.Vec3.SIZE);
        spec.set(JAVA_INT, HybridClient.LookSpec.entity, Math.max(0, entity));
        spec.set(JAVA_INT, HybridClient.LookSpec.entity_anchor, entityAnchor);
        ok(HybridClient.look_at(Native.plugin, s.uuid(player), spec));
    }

    static void showOpLevel(UUID player, int level) {
        var s = Native.scratch();
        ok(HybridClient.show_op_level(Native.plugin, s.uuid(player), level));
    }

    static void showBlockEntity(UUID player, Location at, String kind, byte[] namedNbt) {
        int key = Api.key(kind);
        var s = Native.scratch();
        ok(HybridClient.show_block_entity(
                Native.plugin,
                s.uuid(player),
                s.pos(at.getBlockX(), at.getBlockY(), at.getBlockZ()),
                key,
                bytes(s, namedNbt)));
    }

    /** The colours of an area of a map for a player (no cursors). */
    static void mapColors(
            UUID player, int map, int scale, boolean locked, int x, int z, int width, int height, byte[] colors) {
        var s = Native.scratch();
        MemorySegment spec = record(s, HybridClient.MapUpdate.SIZE, HybridClient.MapUpdate.size);
        spec.set(
                JAVA_INT,
                HybridClient.MapUpdate.flags,
                HybridClient.map_update_flag.COLORS | (locked ? HybridClient.map_update_flag.LOCKED : 0));
        spec.set(JAVA_INT, HybridClient.MapUpdate.scale, scale);
        spec.set(JAVA_INT, HybridClient.MapUpdate.x, x);
        spec.set(JAVA_INT, HybridClient.MapUpdate.z, z);
        spec.set(JAVA_INT, HybridClient.MapUpdate.width, width);
        spec.set(JAVA_INT, HybridClient.MapUpdate.height, height);
        MemorySegment data = s.alloc(Math.max(1, colors.length));
        MemorySegment.copy(colors, 0, data, JAVA_BYTE, 0, colors.length);
        MemorySegment.copy(s.items(data, colors.length), 0, spec, HybridClient.MapUpdate.colors, HybridCore.Items.SIZE);
        MemorySegment.copy(s.items(data, 0), 0, spec, HybridClient.MapUpdate.cursors, HybridCore.Items.SIZE);
        ok(HybridClient.map_update(Native.plugin, map, spec, viewers(s, List.of(player))));
    }

    static void storeCookie(UUID player, String key, byte[] value) {
        var s = Native.scratch();
        ok(HybridClient.store_cookie(Native.plugin, s.uuid(player), s.str(key), bytes(s, value)));
    }

    /** A link of the pause menu: a known kind ({@code server_link}) or a label. */
    record Link(int kind, Component label, String url) {}

    static void serverLinks(UUID player, List<Link> links) {
        var s = Native.scratch();
        MemorySegment data = s.alloc(Math.max(1, links.size()) * HybridClient.ServerLink.SIZE);
        for (int i = 0; i < links.size(); i++) {
            Link l = links.get(i);
            long at = i * HybridClient.ServerLink.SIZE;
            data.set(JAVA_INT, at + HybridClient.ServerLink.kind, l.kind());
            MemorySegment.copy(
                    EntityApi.json(s, Texts.json(l.label() == null ? Component.empty() : l.label())),
                    0,
                    data,
                    at + HybridClient.ServerLink.label,
                    HybridCore.Text.SIZE);
            MemorySegment.copy(s.str(l.url()), 0, data, at + HybridClient.ServerLink.url, HybridCore.Str.SIZE);
        }
        ok(HybridClient.server_links(Native.plugin, s.uuid(player), s.items(data, links.size())));
    }

    static void chatCompletions(UUID player, int action, Collection<String> entries) {
        var s = Native.scratch();
        ok(HybridClient.chat_completions(Native.plugin, s.uuid(player), action, strings(s, entries)));
    }

    static boolean tabListed(UUID viewer, UUID player, boolean listed) {
        var s = Native.scratch();
        return ok(HybridClient.tab_listed(Native.plugin, s.uuid(viewer), s.uuid(player), listed ? 1 : 0));
    }
}
