// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import static java.lang.foreign.ValueLayout.ADDRESS;
import static java.lang.foreign.ValueLayout.JAVA_INT;
import static java.lang.foreign.ValueLayout.JAVA_LONG;

import com.destroystokyo.paper.brigadier.BukkitBrigadierCommand;
import com.destroystokyo.paper.brigadier.BukkitBrigadierCommandSource;
import com.destroystokyo.paper.event.brigadier.AsyncPlayerSendSuggestionsEvent;
import com.destroystokyo.paper.event.brigadier.CommandRegisteredEvent;
import com.destroystokyo.paper.event.player.PlayerAttackEntityCooldownResetEvent;
import com.destroystokyo.paper.event.player.PlayerLaunchProjectileEvent;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mojang.brigadier.LiteralMessage;
import com.mojang.brigadier.Message;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.suggestion.Suggestion;
import com.mojang.brigadier.suggestion.Suggestions;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;
import io.papermc.paper.command.brigadier.OpenBukkitMessages;
import io.papermc.paper.event.entity.EntityLandEvent;
import io.papermc.paper.event.player.PlayerFlowerPotManipulateEvent;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.entity.Pose;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.entity.EntityPoseChangeEvent;
import org.bukkit.inventory.ItemStack;
import org.openbukkit.abi.HybridCore;
import org.openbukkit.abi.HybridEvents;

/**
 * Native events 1.11 → Paper events: attack cooldown resets, landings and pose changes (gameplay
 * actions), and Paper's {@code PlayerLaunchProjectileEvent} of a projectile thrown from an item.
 */
final class PaperEvents {
    private PaperEvents() {}

    /** The gameplay actions of 2.11 (the bindings of an older server lack them). */
    static final int ATTACK_COOLDOWN_RESET = 36;

    static final int ENTITY_LAND = 37;
    static final int POSE_CHANGE = 38;

    /** {@code menu_flag.CLIENT} of 2.11: the player closed the menu itself. */
    static final int MENU_CLIENT = 2;

    /** The items whose use throws a projectile ({@code PLAYER_LAUNCH_PROJECTILE}). */
    private static final Set<Material> THROWN = Set.of(
            Material.SNOWBALL,
            Material.EGG,
            Material.BLUE_EGG,
            Material.BROWN_EGG,
            Material.EXPERIENCE_BOTTLE,
            Material.ENDER_PEARL,
            Material.WIND_CHARGE,
            Material.ENDER_EYE,
            Material.SPLASH_POTION,
            Material.LINGERING_POTION,
            Material.TRIDENT);

    static void kinds(Map<Class<? extends Event>, Integer> m) {
        for (Class<? extends Event> c : List.<Class<? extends Event>>of(
                PlayerAttackEntityCooldownResetEvent.class, EntityLandEvent.class, EntityPoseChangeEvent.class)) {
            m.put(c, HybridEvents.event.GAMEPLAY_ACTION);
        }
        m.put(PlayerLaunchProjectileEvent.class, HybridEvents.event.PROJECTILE_LAUNCH);
        m.put(BlockDropItemEvent.class, HybridEvents.event.BLOCK_DROP);
        m.put(CommandRegisteredEvent.class, HybridEvents.event.PAPER_COMMAND_REGISTERED);
        m.put(AsyncPlayerSendSuggestionsEvent.class, HybridEvents.event.PAPER_ASYNC_PLAYER_SEND_SUGGESTIONS);
        m.put(PlayerFlowerPotManipulateEvent.class, HybridEvents.event.PAPER_PLAYER_FLOWER_POT_MANIPULATE);
    }

    /**
     * {@code BLOCK_DROP} of a block a player broke → {@code BlockDropItemEvent}. The drops are
     * not item entities yet: the event gets stand-ins whose stacks the listeners may change or
     * remove; what is left drops.
     */
    static Events.State blockDrop(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.BlockDropEvent.world);
        Player player = Layer.server.players.get(Events.uuid(e, HybridEvents.BlockDropEvent.player));
        int[] p = WorldEvents.pos(e, HybridEvents.BlockDropEvent.pos);
        if (w == null || player == null || !Events.listens(BlockDropItemEvent.class)) {
            return null;
        }
        Block block = WorldEvents.block(w, p);
        int id = e.get(JAVA_INT, HybridEvents.BlockDropEvent.state);
        String nbt = e.get(JAVA_INT, HybridCore.EventHeader.size) >= HybridEvents.BlockDropEvent.SIZE
                ? Events.str(e, HybridEvents.BlockDropEvent.block_entity)
                : "";
        BlockState state = nbt.isEmpty()
                ? VBlockState.create(w, p[0], p[1], p[2], id)
                : VTileKinds.of(w, p[0], p[1], p[2], id, Snbt.compound(nbt));
        Location at = new Location(w, p[0] + 0.5, p[1] + 0.5, p[2] + 0.5);
        List<ItemStack> stacks = WorldEvents.stacks(e, HybridEvents.BlockDropEvent.drops);
        List<Item> items = new ArrayList<>();
        for (ItemStack s : stacks) {
            items.add(droppedItem(w, at, s));
        }
        List<Item> before = List.copyOf(items);
        BlockDropItemEvent event = new BlockDropItemEvent(block, state, player, items);
        return new Events.State(e) {
            private boolean changed;

            @Override
            void stage(EventPriority priority) {
                Layer.server.pluginManager.call(event, priority);
                if (priority == EventPriority.MONITOR) return;
                // Cancelling the item list leaves the native event's experience intact.
                List<ItemStack> now = new ArrayList<>();
                if (!event.isCancelled()) {
                    for (Item item : event.getItems()) now.add(item.getItemStack());
                }
                boolean modified = event.isCancelled() || !event.getItems().equals(before) || !now.equals(stacks);
                if (changed || modified) {
                    WorldEvents.setStacks(e.get(ADDRESS, HybridEvents.BlockDropEvent.drops_out), now);
                }
                changed = modified;
            }
        };
    }

    /** A stand-in for an item entity that does not exist yet: its stack, type, world and place. */
    static Item droppedItem(VWorld w, Location at, ItemStack stack) {
        ItemStack[] held = {stack.clone()};
        UUID id = UUID.randomUUID();
        return (Item) Proxy.newProxyInstance(
                Item.class.getClassLoader(), new Class<?>[] {Item.class}, (proxy, m, args) -> switch (m.getName()) {
                    case "getItemStack" -> held[0];
                    case "setItemStack" -> {
                        held[0] = args[0] == null ? ItemStack.empty() : ((ItemStack) args[0]).clone();
                        yield null;
                    }
                    case "getType" -> EntityType.ITEM;
                    case "getWorld" -> w;
                    case "getLocation" -> {
                        if (args != null && args.length == 1 && args[0] instanceof Location l) {
                            l.setWorld(w);
                            l.set(at.getX(), at.getY(), at.getZ());
                            yield l;
                        }
                        yield at.clone();
                    }
                    case "getUniqueId" -> id;
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "CraftItem{" + held[0] + "}";
                    default -> zero(m.getReturnType());
                });
    }

    /** The default answer of a stand-in's other methods: null, false or zero. */
    private static Object zero(Class<?> type) {
        if (!type.isPrimitive() || type == void.class) {
            return null;
        }
        if (type == boolean.class) {
            return false;
        }
        return type == char.class
                ? (Object) (char) 0
                : switch (type.getName()) {
                    case "byte" -> (byte) 0;
                    case "short" -> (short) 0;
                    case "int" -> 0;
                    case "long" -> 0L;
                    case "float" -> 0f;
                    default -> 0d;
                };
    }

    static Events.State action(int action, ActionEvents.A a) {
        return switch (action) {
            case ATTACK_COOLDOWN_RESET -> {
                if (!Events.listens(PlayerAttackEntityCooldownResetEvent.class)
                        || !(a.entity() instanceof Player p)
                        || a.other() == null) {
                    yield null;
                }
                yield EventStates.Fire.of(
                        a.e(), new PlayerAttackEntityCooldownResetEvent(p, a.other(), (float) a.amount()));
            }
            case ENTITY_LAND -> {
                if (!Events.listens(EntityLandEvent.class)) {
                    yield null;
                }
                EntityLandEvent ev = new EntityLandEvent(a.entity(), a.block(), a.amount());
                yield EventStates.Fire.of(a.e(), ev, () -> a.amount(ev.getFallDistance()));
            }
            case POSE_CHANGE -> {
                Pose[] poses = Pose.values();
                int v = a.value();
                if (!Events.listens(EntityPoseChangeEvent.class) || v < 0 || v >= poses.length) {
                    yield null;
                }
                yield EventStates.Fire.of(a.e(), new EntityPoseChangeEvent(a.entity(), poses[v]));
            }
            default -> null;
        };
    }

    /**
     * {@code PLAYER_LAUNCH_PROJECTILE}: the player is about to throw from the stack in its hand;
     * the stack is kept for the {@code PlayerLaunchProjectileEvent} of the projectile's launch.
     */
    static Events.State aboutToLaunch(VPlayer p) {
        if (p == null || !Events.listens(PlayerLaunchProjectileEvent.class)) {
            return null;
        }
        ItemStack main = p.getInventory().getItemInMainHand();
        ItemStack stack =
                THROWN.contains(main.getType()) ? main : p.getInventory().getItemInOffHand();
        p.launchStack = stack.clone();
        return null;
    }

    /** The {@code PlayerLaunchProjectileEvent} before the launch of {@code projectile} thrown by {@code shooter}; null for none. */
    static Event launched(Entity projectile, Entity shooter) {
        if (!(shooter instanceof VPlayer p) || p.launchStack == null || !(projectile instanceof Projectile thrown)) {
            return null;
        }
        ItemStack stack = p.launchStack;
        p.launchStack = null;
        return Events.listens(PlayerLaunchProjectileEvent.class)
                ? new PlayerLaunchProjectileEvent(p, stack, thrown)
                : null;
    }

    /** {@code PAPER_COMMAND_REGISTERED} → {@code CommandRegisteredEvent}. */
    static Events.State commandRegistered(MemorySegment e) {
        if (!Events.listens(CommandRegisteredEvent.class)) {
            return null;
        }
        String commandName = Events.str(e, HybridEvents.CommandRegisteredEvent.command);
        String label = Events.str(e, HybridEvents.CommandRegisteredEvent.label);
        String literalName = Events.str(e, HybridEvents.CommandRegisteredEvent.literal);
        if (literalName.isEmpty()) {
            literalName = label.isEmpty() ? commandName : label;
        }
        List<String> aliases = new ArrayList<>();
        long aliasCount = e.get(JAVA_LONG, HybridEvents.CommandRegisteredEvent.aliases + HybridCore.Items.len);
        MemorySegment aliasPtr = e.get(ADDRESS, HybridEvents.CommandRegisteredEvent.aliases + HybridCore.Items.ptr);
        if (aliasCount > 0 && !aliasPtr.equals(MemorySegment.NULL)) {
            MemorySegment arr = aliasPtr.reinterpret(aliasCount * HybridCore.Str.SIZE);
            for (long i = 0; i < aliasCount; i++) {
                aliases.add(Events.str(arr.asSlice(i * HybridCore.Str.SIZE, HybridCore.Str.SIZE), 0));
            }
        }
        org.bukkit.command.Command bukkitCmd = Layer.server.commandMap.getCommand(label);
        if (bukkitCmd == null) {
            bukkitCmd = Layer.server.commandMap.getCommand(commandName);
        }
        if (bukkitCmd == null) {
            bukkitCmd = new org.bukkit.command.Command(commandName, "", "/" + label, aliases) {
                @Override
                public boolean execute(
                        org.bukkit.command.CommandSender sender, String currentLabel, String[] args) {
                    return Layer.server.dispatchCommand(
                            sender, args.length == 0 ? currentLabel : currentLabel + " " + String.join(" ", args));
                }
            };
        }
        BukkitBrigadierCommand<BukkitBrigadierCommandSource> brigCmd =
                new BukkitBrigadierCommand<>() {
                    @Override
                    public int run(
                            com.mojang.brigadier.context.CommandContext<BukkitBrigadierCommandSource> context) {
                        return 1;
                    }

                    @Override
                    public boolean test(BukkitBrigadierCommandSource source) {
                        return true;
                    }

                    @Override
                    public java.util.concurrent.CompletableFuture<Suggestions> getSuggestions(
                            com.mojang.brigadier.context.CommandContext<BukkitBrigadierCommandSource> context,
                            com.mojang.brigadier.suggestion.SuggestionsBuilder builder) {
                        return builder.buildFuture();
                    }
                };
        ArgumentCommandNode<BukkitBrigadierCommandSource, String> defaultArgs =
                RequiredArgumentBuilder.<BukkitBrigadierCommandSource, String>argument(
                                "args", StringArgumentType.greedyString())
                        .executes(brigCmd)
                        .suggests(brigCmd)
                        .build();
        String json = Events.str(e, HybridEvents.CommandRegisteredEvent.brigadier_json);
        LiteralCommandNode<BukkitBrigadierCommandSource> literalNode =
                parseCommandLiteral(literalName, json, brigCmd, defaultArgs);
        RootCommandNode<BukkitBrigadierCommandSource> root = new RootCommandNode<>();
        root.addChild(literalNode);
        String originalLiteral = literalNode.getLiteral();
        var event = new CommandRegisteredEvent<>(label, brigCmd, bukkitCmd, root, literalNode, defaultArgs);
        event.setRawCommand(e.get(JAVA_INT, HybridEvents.CommandRegisteredEvent.raw_args) != 0);
        return EventStates.Fire.of(e, event, () -> {
            e.set(JAVA_INT, HybridEvents.CommandRegisteredEvent.raw_args, event.isRawCommand() ? 1 : 0);
            if (event.getLiteral() != null && !event.getLiteral().getLiteral().equals(originalLiteral)) {
                Events.setText(
                        e.get(ADDRESS, HybridEvents.CommandRegisteredEvent.literal_out),
                        event.getLiteral().getLiteral(),
                        HybridCore.text_format.PLAIN);
            }
        });
    }

    private static LiteralCommandNode<BukkitBrigadierCommandSource> parseCommandLiteral(
            String literalName,
            String json,
            BukkitBrigadierCommand<BukkitBrigadierCommandSource> brigCmd,
            ArgumentCommandNode<BukkitBrigadierCommandSource, String> defaultArgs) {
        if (!json.isEmpty()) {
            try {
                JsonObject obj = JsonParser.parseString(json).getAsJsonObject();
                CommandNode<BukkitBrigadierCommandSource> parsed = buildBrigadierNode(obj, brigCmd, literalName);
                if (parsed instanceof LiteralCommandNode<BukkitBrigadierCommandSource> lit) {
                    return lit;
                }
            } catch (RuntimeException ignored) {
                // fall back to default literal + greedy args node
            }
        }
        return LiteralArgumentBuilder.<BukkitBrigadierCommandSource>literal(literalName)
                .requires(brigCmd)
                .executes(brigCmd)
                .then(defaultArgs)
                .build();
    }

    private static CommandNode<BukkitBrigadierCommandSource> buildBrigadierNode(
            JsonObject obj, BukkitBrigadierCommand<BukkitBrigadierCommandSource> brigCmd, String fallbackName) {
        String name = obj.has("name") && !obj.get("name").isJsonNull()
                ? obj.get("name").getAsString()
                : fallbackName;
        boolean executes = obj.has("executes")
                && !obj.get("executes").isJsonNull()
                && obj.get("executes").getAsBoolean();
        CommandNode<BukkitBrigadierCommandSource> node;
        if (obj.has("argument") && !obj.get("argument").isJsonNull()) {
            String argKind = obj.get("argument").getAsString();
            ArgumentType<?> type = brigadierArgumentType(argKind, obj);
            RequiredArgumentBuilder<BukkitBrigadierCommandSource, ?> b =
                    RequiredArgumentBuilder.argument(name, type);
            b.requires(brigCmd);
            if (executes) {
                b.executes(brigCmd);
            }
            if (obj.has("suggests") && !obj.get("suggests").isJsonNull()) {
                b.suggests(brigCmd);
            }
            node = b.build();
        } else {
            LiteralArgumentBuilder<BukkitBrigadierCommandSource> b = LiteralArgumentBuilder.literal(name);
            b.requires(brigCmd);
            if (executes) {
                b.executes(brigCmd);
            }
            node = b.build();
        }
        if (obj.has("children") && obj.get("children").isJsonArray()) {
            for (JsonElement childEl : obj.getAsJsonArray("children")) {
                if (childEl.isJsonObject()) {
                    node.addChild(buildBrigadierNode(childEl.getAsJsonObject(), brigCmd, "arg"));
                }
            }
        }
        return node;
    }

    private static boolean hasValue(JsonObject obj, String key) {
        return obj.has(key) && !obj.get(key).isJsonNull();
    }

    private static ArgumentType<?> brigadierArgumentType(String kind, JsonObject obj) {
        return switch (kind) {
            case "brigadier:bool" -> BoolArgumentType.bool();
            case "brigadier:integer" ->
                hasValue(obj, "min") && hasValue(obj, "max")
                        ? IntegerArgumentType.integer(
                                obj.get("min").getAsInt(), obj.get("max").getAsInt())
                        : hasValue(obj, "min")
                                ? IntegerArgumentType.integer(obj.get("min").getAsInt())
                                : IntegerArgumentType.integer();
            case "brigadier:long" ->
                hasValue(obj, "min") && hasValue(obj, "max")
                        ? LongArgumentType.longArg(
                                obj.get("min").getAsLong(), obj.get("max").getAsLong())
                        : hasValue(obj, "min")
                                ? LongArgumentType.longArg(obj.get("min").getAsLong())
                                : LongArgumentType.longArg();
            case "brigadier:float" ->
                hasValue(obj, "min") && hasValue(obj, "max")
                        ? FloatArgumentType.floatArg(
                                obj.get("min").getAsFloat(), obj.get("max").getAsFloat())
                        : hasValue(obj, "min")
                                ? FloatArgumentType.floatArg(obj.get("min").getAsFloat())
                                : FloatArgumentType.floatArg();
            case "brigadier:double" ->
                hasValue(obj, "min") && hasValue(obj, "max")
                        ? DoubleArgumentType.doubleArg(
                                obj.get("min").getAsDouble(), obj.get("max").getAsDouble())
                        : hasValue(obj, "min")
                                ? DoubleArgumentType.doubleArg(obj.get("min").getAsDouble())
                                : DoubleArgumentType.doubleArg();
            case "brigadier:word" -> StringArgumentType.word();
            case "brigadier:string" -> StringArgumentType.string();
            default -> StringArgumentType.greedyString();
        };
    }

    /** {@code PAPER_ASYNC_PLAYER_SEND_SUGGESTIONS} → {@code AsyncPlayerSendSuggestionsEvent}. */
    static Events.State asyncPlayerSendSuggestions(MemorySegment e) {
        Player player = Layer.server.players.get(
                Events.uuid(e, HybridEvents.AsyncPlayerSendSuggestionsEvent.player));
        if (player == null || !Events.listens(AsyncPlayerSendSuggestionsEvent.class)) {
            return null;
        }
        String buffer = Events.str(e, HybridEvents.AsyncPlayerSendSuggestionsEvent.buffer);
        int start = e.get(JAVA_INT, HybridEvents.AsyncPlayerSendSuggestionsEvent.start);
        int length = e.get(JAVA_INT, HybridEvents.AsyncPlayerSendSuggestionsEvent.length);
        StringRange range = StringRange.between(start, start + Math.max(0, length));
        List<Suggestion> list = new ArrayList<>();
        long count = e.get(JAVA_LONG, HybridEvents.AsyncPlayerSendSuggestionsEvent.entries + HybridCore.Items.len);
        MemorySegment ptr =
                e.get(ADDRESS, HybridEvents.AsyncPlayerSendSuggestionsEvent.entries + HybridCore.Items.ptr);
        if (count > 0 && !ptr.equals(MemorySegment.NULL)) {
            MemorySegment arr = ptr.reinterpret(count * HybridEvents.SuggestionEntry.SIZE);
            for (long i = 0; i < count; i++) {
                MemorySegment entry =
                        arr.asSlice(i * HybridEvents.SuggestionEntry.SIZE, HybridEvents.SuggestionEntry.SIZE);
                String text = Events.str(entry, HybridEvents.SuggestionEntry.text);
                String tip = Events.str(entry, HybridEvents.SuggestionEntry.tooltip + HybridCore.Text.text);
                int fmt = entry.get(JAVA_INT, HybridEvents.SuggestionEntry.tooltip + HybridCore.Text.format);
                Message tooltip = tip.isEmpty()
                        ? null
                        : fmt == HybridCore.text_format.JSON
                                ? new OpenBukkitMessages.ComponentMessage(Events.fromJson(tip))
                                : new LiteralMessage(tip);
                list.add(new Suggestion(range, text, tooltip));
            }
        }
        Suggestions before = new Suggestions(range, List.copyOf(list));
        var event = new AsyncPlayerSendSuggestionsEvent(player, new Suggestions(range, list), buffer);
        var msgSerializer = new OpenBukkitMessages();
        return EventStates.Fire.of(e, event, () -> {
            Suggestions now = event.getSuggestions();
            if (now == null || now.equals(before)) {
                return;
            }
            StringRange nr = now.getRange();
            e.set(JAVA_INT, HybridEvents.AsyncPlayerSendSuggestionsEvent.start, nr.getStart());
            e.set(JAVA_INT, HybridEvents.AsyncPlayerSendSuggestionsEvent.length, nr.getLength());
            JsonArray out = new JsonArray();
            for (Suggestion s : now.getList()) {
                if (s.getTooltip() == null) {
                    out.add(s.getText());
                } else {
                    JsonObject o = new JsonObject();
                    o.addProperty("text", s.getText());
                    o.add("tooltip", GsonComponentSerializer.gson().serializeToTree(msgSerializer.deserialize(s.getTooltip())));
                    out.add(o);
                }
            }
            Events.setText(
                    e.get(ADDRESS, HybridEvents.AsyncPlayerSendSuggestionsEvent.suggestions_out),
                    out.toString(),
                    HybridCore.text_format.PLAIN);
        });
    }

    /** {@code PAPER_PLAYER_FLOWER_POT_MANIPULATE} → {@code PlayerFlowerPotManipulateEvent}. */
    static Events.State flowerPotManipulate(MemorySegment e) {
        VWorld w = Events.world(e, HybridEvents.PlayerFlowerPotManipulateEvent.world);
        Player player = Layer.server.players.get(
                Events.uuid(e, HybridEvents.PlayerFlowerPotManipulateEvent.player));
        if (w == null || player == null || !Events.listens(PlayerFlowerPotManipulateEvent.class)) {
            return null;
        }
        Block block = WorldEvents.block(w, WorldEvents.pos(e, HybridEvents.PlayerFlowerPotManipulateEvent.pos));
        String snbt = Events.str(e, HybridEvents.PlayerFlowerPotManipulateEvent.item_snbt);
        ItemStack item = snbt.isEmpty() ? VItemStack.empty() : VItemStack.fromSnbt(snbt);
        boolean placing = e.get(JAVA_INT, HybridEvents.PlayerFlowerPotManipulateEvent.placing) != 0;
        return EventStates.Fire.of(e, new PlayerFlowerPotManipulateEvent(player, block, item, placing));
    }
}
