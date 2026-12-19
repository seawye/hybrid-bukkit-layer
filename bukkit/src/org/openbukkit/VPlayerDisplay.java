// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.JAVA_DOUBLE;
import static java.lang.foreign.ValueLayout.JAVA_INT;

import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.openbukkit.abi.*;
import org.openbukkit.jvm.Native;

/** What a player is told, shown and hears: messages, conversations, what it looks at, titles, the tab list, boss bars and sounds. */
public abstract class VPlayerDisplay extends VPlayerMenus {
    protected VPlayerDisplay(VWorld world, UUID uuid) {
        super(world, uuid);
    }

    // ----- Messages

    private void send(String text, int format) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            return;
        }
        var s = Native.scratch();
        HybridPlayers.send_message(Native.plugin, s.uuid(uuid), s.text(text, format));
    }

    @Override
    public void sendMessage(String message) {
        if (message == null) {
            return;
        }
        if (message.indexOf('§') < 0) {
            send(message, HybridCore.text_format.PLAIN);
        } else {
            send(Texts.legacyJson(message), HybridCore.text_format.JSON);
        }
    }

    @Override
    public void sendMessage(String... messages) {
        for (String m : messages) {
            sendMessage(m);
        }
    }

    @Override
    public void sendMessage(UUID sender, String message) {
        sendMessage(message);
    }

    @Override
    public void sendMessage(UUID sender, String... messages) {
        sendMessage(messages);
    }

    @Override
    public void sendMessage(Component message) {
        send(Texts.json(message), HybridCore.text_format.JSON);
    }

    /** Whether the server sends chat of a chat type and deletes signed messages (players 1.16). */
    private static final boolean CHAT_TYPES = Native.minor(HybridPlayers.NAME, HybridPlayers.MAJOR) >= 16;

    @Override
    public void sendMessage(Component message, net.kyori.adventure.chat.ChatType.Bound boundChatType) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            return;
        }
        if (!CHAT_TYPES) {
            sendMessage(message);
            return;
        }
        var s = Native.scratch();
        MemorySegment spec = s.alloc(HybridPlayers.ChatSpec.SIZE);
        spec.set(JAVA_INT, HybridPlayers.ChatSpec.size, (int) HybridPlayers.ChatSpec.SIZE);
        MemorySegment.copy(
                s.str(boundChatType.type().key().asString()),
                0,
                spec,
                HybridPlayers.ChatSpec.chat_type,
                HybridCore.Str.SIZE);
        Component target = boundChatType.target();
        MemorySegment.copy(
                s.text(Texts.json(message), HybridCore.text_format.JSON),
                0,
                spec,
                HybridPlayers.ChatSpec.message,
                HybridCore.Text.SIZE);
        MemorySegment.copy(
                s.text(Texts.json(boundChatType.name()), HybridCore.text_format.JSON),
                0,
                spec,
                HybridPlayers.ChatSpec.sender,
                HybridCore.Text.SIZE);
        MemorySegment.copy(
                target == null
                        ? s.text("", HybridCore.text_format.PLAIN)
                        : s.text(Texts.json(target), HybridCore.text_format.JSON),
                0,
                spec,
                HybridPlayers.ChatSpec.target,
                HybridCore.Text.SIZE);
        int status = HybridPlayers.send_chat(Native.plugin, s.uuid(uuid), spec);
        if (status == HybridCore.status.NOT_FOUND) {
            if (isSessionInactive() || leaving || disconnected || !isOnline()) {
                return;
            }
            throw new IllegalArgumentException(
                    "Unknown chat type " + boundChatType.type().key());
        }
    }

    @Override
    public void deleteMessage(net.kyori.adventure.chat.SignedMessage.Signature signature) {
        if (isSessionInactive() || (!isOnline() && everJoined)) {
            return;
        }
        if (CHAT_TYPES) {
            var s = Native.scratch();
            HybridPlayers.delete_chat(Native.plugin, s.uuid(uuid), ClientApi.bytes(s, signature.bytes()));
        }
    }

    @Override
    public void sendRawMessage(String message) {
        sendMessage(message);
    }

    final VConversations conversations = new VConversations();

    // ----- Conversations (VConversations)

    @Override
    public boolean isConversing() {
        return conversations.isConversing();
    }

    @Override
    public void acceptConversationInput(String input) {
        conversations.accept(input);
    }

    @Override
    public boolean beginConversation(org.bukkit.conversations.Conversation conversation) {
        return conversations.begin(conversation);
    }

    @Override
    public void abandonConversation(org.bukkit.conversations.Conversation conversation) {
        conversations.remove(conversation);
    }

    @Override
    public void abandonConversation(
            org.bukkit.conversations.Conversation conversation,
            org.bukkit.conversations.ConversationAbandonedEvent details) {
        conversations.abandon(conversation, details);
    }

    // ----- Eyes and what the player looks at

    @Override
    public double getEyeHeight() {
        return getEyeHeight(false);
    }

    @Override
    public double getEyeHeight(boolean ignorePose) {
        // Vanilla's player dimensions: standing 1.62, crouching 1.27.
        return !ignorePose && isSneaking() ? 1.27 : 1.62;
    }

    @Override
    public Location getEyeLocation() {
        Location at = getLocation();
        at.setY(at.getY() + getEyeHeight());
        return at;
    }

    private List<org.bukkit.block.Block> lineOfSight(
            java.util.Set<org.bukkit.Material> transparent, int maxDistance, int maxLength) {
        if (maxDistance > 120) {
            maxDistance = 120;
        }
        List<org.bukkit.block.Block> blocks = new ArrayList<>();
        java.util.Iterator<org.bukkit.block.Block> it = new org.bukkit.util.BlockIterator(this, maxDistance);
        while (it.hasNext()) {
            org.bukkit.block.Block block = it.next();
            blocks.add(block);
            if (maxLength != 0 && blocks.size() > maxLength) {
                blocks.remove(0);
            }
            org.bukkit.Material type = block.getType();
            if (transparent == null ? !type.isAir() : !transparent.contains(type)) {
                break;
            }
        }
        return blocks;
    }

    @Override
    public List<org.bukkit.block.Block> getLineOfSight(
            java.util.Set<org.bukkit.Material> transparent, int maxDistance) {
        return lineOfSight(transparent, maxDistance, 0);
    }

    @Override
    public org.bukkit.block.Block getTargetBlock(java.util.Set<org.bukkit.Material> transparent, int maxDistance) {
        List<org.bukkit.block.Block> blocks = lineOfSight(transparent, maxDistance, 1);
        return blocks.get(0);
    }

    @Override
    public List<org.bukkit.block.Block> getLastTwoTargetBlocks(
            java.util.Set<org.bukkit.Material> transparent, int maxDistance) {
        return lineOfSight(transparent, maxDistance, 2);
    }

    @Override
    public org.bukkit.block.Block getTargetBlockExact(int maxDistance, org.bukkit.FluidCollisionMode mode) {
        org.bukkit.util.RayTraceResult hit = rayTraceBlocks(maxDistance, mode);
        return hit == null ? null : hit.getHitBlock();
    }

    @Override
    public org.bukkit.util.RayTraceResult rayTraceBlocks(double maxDistance, org.bukkit.FluidCollisionMode mode) {
        if (mode == null) {
            throw new IllegalArgumentException("Fluid collision mode cannot be null");
        }
        Location eye = getEyeLocation();
        return getWorld().rayTraceBlocks(eye, eye.getDirection(), maxDistance, mode, false);
    }

    // ----- Titles, action bar, tab list

    @Override
    @SuppressWarnings("deprecation")
    public void sendTitle(String title, String subtitle) {
        sendTitle(title, subtitle, 10, 70, 20);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void sendTitle(String title, String subtitle, int fadeIn, int stay, int fadeOut) {
        var s = Native.scratch();
        MemorySegment spec = s.alloc(HybridPlayers.TitleSpec.SIZE);
        spec.fill((byte) 0);
        spec.set(JAVA_INT, HybridPlayers.TitleSpec.size, (int) HybridPlayers.TitleSpec.SIZE);
        spec.asSlice(HybridPlayers.TitleSpec.title, HybridCore.Text.SIZE)
                .copyFrom(EntityApi.json(s, title == null || title.isEmpty() ? "" : Texts.legacyJson(title)));
        spec.asSlice(HybridPlayers.TitleSpec.subtitle, HybridCore.Text.SIZE)
                .copyFrom(EntityApi.json(s, subtitle == null || subtitle.isEmpty() ? "" : Texts.legacyJson(subtitle)));
        spec.set(JAVA_INT, HybridPlayers.TitleSpec.fade_in_ticks, fadeIn < 0 ? 10 : fadeIn);
        spec.set(JAVA_INT, HybridPlayers.TitleSpec.stay_ticks, stay < 0 ? 70 : stay);
        spec.set(JAVA_INT, HybridPlayers.TitleSpec.fade_out_ticks, fadeOut < 0 ? 20 : fadeOut);
        HybridPlayers.send_title(Native.plugin, s.uuid(uuid), spec);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void sendActionBar(String message) {
        var s = Native.scratch();
        HybridPlayers.send_action_bar(
                Native.plugin, s.uuid(uuid), EntityApi.json(s, Texts.legacyJson(message == null ? "" : message)));
    }

    // ----- Adventure's boss bars (VBossBars sends them)

    @Override
    public void showBossBar(net.kyori.adventure.bossbar.BossBar bar) {
        VBossBars.show(uuid, VEntityKinds.notNull(bar, "Boss bar"));
    }

    @Override
    public void hideBossBar(net.kyori.adventure.bossbar.BossBar bar) {
        VBossBars.hide(uuid, VEntityKinds.notNull(bar, "Boss bar"));
    }

    @Override
    public Iterable<? extends net.kyori.adventure.bossbar.BossBar> activeBossBars() {
        return VBossBars.shownTo(uuid);
    }

    @Override
    public void sendActionBar(Component message) {
        var s = Native.scratch();
        HybridPlayers.send_action_bar(
                Native.plugin,
                s.uuid(uuid),
                EntityApi.json(s, Texts.json(message == null ? Component.empty() : message)));
    }

    @Override
    @SuppressWarnings("deprecation")
    public void sendActionBar(char alternateChar, String message) {
        sendActionBar(org.bukkit.ChatColor.translateAlternateColorCodes(alternateChar, message));
    }

    private String tabHeader = "";
    private String tabFooter = "";

    @Override
    @SuppressWarnings("deprecation")
    public void setPlayerListHeaderFooter(String header, String footer) {
        tabHeader = header == null ? "" : header;
        tabFooter = footer == null ? "" : footer;
        VPlayerClient.TAB_LISTS.remove(uuid);
        var s = Native.scratch();
        HybridPlayers.set_tab_list(
                Native.plugin,
                s.uuid(uuid),
                EntityApi.json(s, Texts.legacyJson(tabHeader)),
                EntityApi.json(s, Texts.legacyJson(tabFooter)));
    }

    @Override
    @SuppressWarnings("deprecation")
    public void setPlayerListHeader(String header) {
        setPlayerListHeaderFooter(header, tabFooter);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void setPlayerListFooter(String footer) {
        setPlayerListHeaderFooter(tabHeader, footer);
    }

    @Override
    @SuppressWarnings("deprecation")
    public String getPlayerListHeader() {
        return tabText(0, tabHeader);
    }

    /** A part of the tab list as a legacy string: the one last sent as a component, else the one set; null when empty. */
    private String tabText(int part, String set) {
        net.kyori.adventure.text.Component[] tab = VPlayerClient.TAB_LISTS.get(uuid);
        if (tab != null) {
            String text = tab[part] == null
                    ? ""
                    : net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacySection()
                            .serialize(tab[part]);
            return text.isEmpty() ? null : text;
        }
        return set.isEmpty() ? null : set;
    }

    @Override
    @SuppressWarnings("deprecation")
    public String getPlayerListFooter() {
        return tabText(1, tabFooter);
    }

    // ----- Sounds

    /** The host's sound source of a category. */
    static int source(org.bukkit.SoundCategory category) {
        return switch (category == null ? org.bukkit.SoundCategory.MASTER : category) {
            case MASTER -> HybridPlayers.sound_source.MASTER;
            case MUSIC -> HybridPlayers.sound_source.MUSIC;
            case RECORDS -> HybridPlayers.sound_source.RECORD;
            case WEATHER -> HybridPlayers.sound_source.WEATHER;
            case BLOCKS -> HybridPlayers.sound_source.BLOCK;
            case HOSTILE -> HybridPlayers.sound_source.HOSTILE;
            case NEUTRAL -> HybridPlayers.sound_source.NEUTRAL;
            case PLAYERS -> HybridPlayers.sound_source.PLAYER;
            case AMBIENT -> HybridPlayers.sound_source.AMBIENT;
            case VOICE -> HybridPlayers.sound_source.VOICE;
            case UI -> HybridPlayers.sound_source.UI;
        };
    }

    /** Plays a sound (key such as {@code minecraft:entity.experience_orb.pickup}) to this player. */
    void sound(String key, int source, double x, double y, double z, float volume, float pitch, long seed) {
        var s = Native.scratch();
        HybridPlayers.play_sound(Native.plugin, s.uuid(uuid), soundSpec(s, key, source, x, y, z, volume, pitch, seed));
    }

    /** A {@code SoundSpec} record. */
    static MemorySegment soundSpec(
            Native.Scratch s,
            String key,
            int source,
            double x,
            double y,
            double z,
            float volume,
            float pitch,
            long seed) {
        MemorySegment spec = s.alloc(HybridPlayers.SoundSpec.SIZE);
        spec.fill((byte) 0);
        spec.set(JAVA_INT, HybridPlayers.SoundSpec.size, (int) HybridPlayers.SoundSpec.SIZE);
        spec.asSlice(HybridPlayers.SoundSpec.sound, HybridCore.Str.SIZE).copyFrom(s.str(key));
        spec.set(JAVA_INT, HybridPlayers.SoundSpec.source, source);
        spec.set(JAVA_DOUBLE, HybridPlayers.SoundSpec.pos + HybridCore.Vec3.x, x);
        spec.set(JAVA_DOUBLE, HybridPlayers.SoundSpec.pos + HybridCore.Vec3.y, y);
        spec.set(JAVA_DOUBLE, HybridPlayers.SoundSpec.pos + HybridCore.Vec3.z, z);
        spec.set(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.SoundSpec.volume, volume);
        spec.set(java.lang.foreign.ValueLayout.JAVA_FLOAT, HybridPlayers.SoundSpec.pitch, pitch);
        spec.set(java.lang.foreign.ValueLayout.JAVA_LONG, HybridPlayers.SoundSpec.seed, seed);
        return spec;
    }

    @Override
    public void playSound(net.kyori.adventure.sound.Sound sound) {
        playSound(sound, this);
    }

    @Override
    public void playSound(net.kyori.adventure.sound.Sound sound, net.kyori.adventure.sound.Sound.Emitter emitter) {
        Location at = emitter instanceof org.bukkit.entity.Entity entity ? entity.getLocation() : getLocation();
        playSound(sound, at.getX(), at.getY(), at.getZ());
    }

    @Override
    public void playSound(net.kyori.adventure.sound.Sound sound, double x, double y, double z) {
        sound(
                sound.name().asString(),
                sound.source().ordinal(),
                x,
                y,
                z,
                sound.volume(),
                sound.pitch(),
                sound.seed()
                        .orElseGet(() ->
                                java.util.concurrent.ThreadLocalRandom.current().nextLong()));
    }

    @Override
    public void stopSound(net.kyori.adventure.sound.SoundStop stop) {
        var s = Native.scratch();
        HybridPlayers.stop_sound(
                Native.plugin,
                s.uuid(uuid),
                s.str(stop.sound() == null ? "" : stop.sound().asString()),
                stop.source() == null
                        ? HybridPlayers.sound_source.ANY
                        : stop.source().ordinal());
    }

    static String soundKey(org.bukkit.Sound sound) {
        return sound.key().asString();
    }

    @Override
    public void playSound(
            Location location,
            org.bukkit.Sound sound,
            org.bukkit.SoundCategory category,
            float volume,
            float pitch,
            long seed) {
        if (location != null && sound != null) {
            sound(
                    soundKey(sound),
                    source(category),
                    location.getX(),
                    location.getY(),
                    location.getZ(),
                    volume,
                    pitch,
                    seed);
        }
    }

    @Override
    public void playSound(
            Location location, org.bukkit.Sound sound, org.bukkit.SoundCategory category, float volume, float pitch) {
        playSound(
                location,
                sound,
                category,
                volume,
                pitch,
                java.util.concurrent.ThreadLocalRandom.current().nextLong());
    }

    @Override
    public void playSound(
            Location location, String sound, org.bukkit.SoundCategory category, float volume, float pitch, long seed) {
        if (location != null && sound != null) {
            sound(sound, source(category), location.getX(), location.getY(), location.getZ(), volume, pitch, seed);
        }
    }

    @Override
    public void playSound(
            Location location, String sound, org.bukkit.SoundCategory category, float volume, float pitch) {
        playSound(
                location,
                sound,
                category,
                volume,
                pitch,
                java.util.concurrent.ThreadLocalRandom.current().nextLong());
    }

    @Override
    public void playSound(
            org.bukkit.entity.Entity entity,
            org.bukkit.Sound sound,
            org.bukkit.SoundCategory category,
            float volume,
            float pitch,
            long seed) {
        playSound(entity.getLocation(), sound, category, volume, pitch, seed);
    }

    @Override
    public void playSound(
            org.bukkit.entity.Entity entity,
            org.bukkit.Sound sound,
            org.bukkit.SoundCategory category,
            float volume,
            float pitch) {
        playSound(entity.getLocation(), sound, category, volume, pitch);
    }

    @Override
    public void playSound(
            org.bukkit.entity.Entity entity,
            String sound,
            org.bukkit.SoundCategory category,
            float volume,
            float pitch,
            long seed) {
        playSound(entity.getLocation(), sound, category, volume, pitch, seed);
    }

    @Override
    public void playSound(
            org.bukkit.entity.Entity entity,
            String sound,
            org.bukkit.SoundCategory category,
            float volume,
            float pitch) {
        playSound(entity.getLocation(), sound, category, volume, pitch);
    }

    @Override
    public void stopSound(org.bukkit.SoundCategory category) {
        var s = Native.scratch();
        HybridPlayers.stop_sound(Native.plugin, s.uuid(uuid), s.str(""), source(category));
    }

    @Override
    public void stopSound(String sound, org.bukkit.SoundCategory category) {
        var s = Native.scratch();
        HybridPlayers.stop_sound(
                Native.plugin,
                s.uuid(uuid),
                s.str(sound == null ? "" : sound),
                category == null ? HybridPlayers.sound_source.ANY : source(category));
    }

    @Override
    public void stopAllSounds() {
        var s = Native.scratch();
        HybridPlayers.stop_sound(Native.plugin, s.uuid(uuid), s.str(""), HybridPlayers.sound_source.ANY);
    }
}
