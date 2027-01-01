// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit;

import java.io.File;
import java.io.InputStream;
import java.util.UUID;
import java.util.jar.JarFile;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.plugin.PluginDescriptionFile;

/** Checks the layer without a server: every implementation class is generated and usable. */
public final class SelfTest {
    private SelfTest() {}

    private static void check(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
        System.out.println("ok: " + what);
    }

    /** Whether a call reaches the server's newer interface versions (here without a server: their check refuses). */
    static boolean wired(Runnable call) {
        try {
            call.run();
            return false;
        } catch (UnsupportedOperationException e) {
            return e.getMessage() != null && e.getMessage().contains("needs a newer server");
        }
    }

    static boolean refuses(Runnable call, Class<? extends RuntimeException> type) {
        try {
            call.run();
            return false;
        } catch (RuntimeException e) {
            return type.isInstance(e);
        }
    }

    /**
     * Paper's Brigadier commands (#529): the native tree keeps argument types, bounds, the nodes
     * that run, requirements and server suggestions; arguments without a native type and
     * redirects become a greedy rest; the new argument types and command senders.
     */
    static void paperCommands() throws Exception {
        Impl.of(io.papermc.paper.command.brigadier.argument.OpenBukkitArguments.class);
        var target = io.papermc.paper.command.brigadier.Commands.literal("x")
                .executes(c -> 1)
                .build();
        com.mojang.brigadier.arguments.ArgumentType<String> converted =
                new io.papermc.paper.command.brigadier.argument.CustomArgumentType.Converted<String, Integer>() {
                    @Override
                    public String convert(Integer value) {
                        return "#" + value;
                    }

                    @Override
                    public com.mojang.brigadier.arguments.ArgumentType<Integer> getNativeType() {
                        return com.mojang.brigadier.arguments.IntegerArgumentType.integer();
                    }
                };
        var root = io.papermc.paper.command.brigadier.Commands.literal("give2")
                .then(io.papermc.paper.command.brigadier.Commands.argument(
                                "target", io.papermc.paper.command.brigadier.argument.ArgumentTypes.player())
                        .then(io.papermc.paper.command.brigadier.Commands.argument(
                                        "count", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, 64))
                                .executes(c -> 1)
                                .then(io.papermc.paper.command.brigadier.Commands.argument(
                                                "pos",
                                                io.papermc.paper.command.brigadier.argument.ArgumentTypes
                                                        .columnBlockPosition())
                                        .executes(c -> 1)
                                        .then(io.papermc.paper.command.brigadier.Commands.literal("never")))))
                .then(io.papermc.paper.command.brigadier.Commands.literal("admin")
                        .requires(s -> s.getSender().isOp())
                        .then(io.papermc.paper.command.brigadier.Commands.argument(
                                        "key",
                                        io.papermc.paper.command.brigadier.argument.ArgumentTypes.resourceKey(
                                                io.papermc.paper.registry.RegistryKey.ENCHANTMENT))
                                .executes(c -> 1)))
                .then(io.papermc.paper.command.brigadier.Commands.literal("alias")
                        .redirect(target))
                .then(io.papermc.paper.command.brigadier.Commands.argument("conv", converted))
                .build();
        var nodes = CommandTrees.of("give2", root, "p");
        check(nodes != null && nodes.size() == 9, "Brigadier tree has 9 native nodes: " + nodes);
        check(
                nodes.get(0).kind() == org.openbukkit.abi.SoulCommands.node.LITERAL
                        && !nodes.get(0).executes()
                        && nodes.get(0).permission().equals("p"),
                "root literal with the command's permission");
        check(
                nodes.get(1).argType() == org.openbukkit.abi.SoulCommands.arg.PLAYER
                        && nodes.get(1).suggests() == 0
                        && nodes.get(1).parent() == 0,
                "player argument is native, client suggests");
        check(
                nodes.get(2).argType() == org.openbukkit.abi.SoulCommands.arg.INTEGER
                        && nodes.get(2).min() == 1
                        && nodes.get(2).max() == 64
                        && nodes.get(2).executes()
                        && nodes.get(2).parent() == 1,
                "integer bounds, runs");
        check(
                nodes.get(3).argType() == org.openbukkit.abi.SoulCommands.arg.GREEDY_STRING
                        && nodes.get(3).executes()
                        && nodes.get(3).suggests() > Commands.PROVIDERS,
                "column position falls back to a greedy rest");
        check(
                nodes.get(4).name().equals("admin")
                        && nodes.get(4).permission().startsWith(CommandTrees.REQUIREMENT)
                        && nodes.get(1).permission().isEmpty(),
                "requirement as a permission node");
        check(
                nodes.get(5).argType() == org.openbukkit.abi.SoulCommands.arg.IDENTIFIER
                        && nodes.get(5).suggests() > 0,
                "registry key: identifier with server suggestions");
        check(
                nodes.get(7).parent() == 6
                        && nodes.get(7).argType() == org.openbukkit.abi.SoulCommands.arg.GREEDY_STRING,
                "redirect: greedy rest");
        check(
                nodes.get(8).argType() == org.openbukkit.abi.SoulCommands.arg.INTEGER
                        && nodes.get(8).suggests() > 0
                        && !nodes.get(8).executes(),
                "custom argument: its native type, server suggestions");
        var message = io.papermc.paper.command.brigadier.argument.ArgumentTypes.signedMessage()
                .parse(new com.mojang.brigadier.StringReader("hello there"));
        check(
                message.content().equals("hello there")
                        && message.resolveSignedMessage("m", null)
                                .join()
                                .message()
                                .equals("hello there"),
                "signed message argument");
        check(
                io.papermc.paper.command.brigadier.argument.ArgumentTypes.objectiveCriteria()
                                .parse(new com.mojang.brigadier.StringReader("dummy rest"))
                        == org.bukkit.scoreboard.Criteria.DUMMY,
                "criteria argument");
        try {
            Layer.server.selectEntities(Layer.server.getConsoleSender(), "@q");
            check(false, "invalid selector is rejected");
        } catch (IllegalArgumentException e) {
            check(true, "invalid selector is rejected");
        }
        java.util.List<net.kyori.adventure.text.Component> got = new java.util.ArrayList<>();
        var sender = Layer.server.createCommandSender(got::add);
        sender.sendMessage("hi");
        check(got.size() == 1 && sender.hasPermission("any.node") && sender.isOp(), "feedback-forwarding sender");
        var blockSender = VSenders.block(null);
        check(blockSender.getName().equals("@") && blockSender.hasPermission("any.node"), "command block sender");
        var plain = new org.bukkit.command.Command("nullcompleter") {
            @Override
            public boolean execute(org.bukkit.command.CommandSender s, String label, String[] args) {
                return true;
            }
        };
        check(
                Layer.server.suggestPlayerNamesWhenNullTabCompletions()
                        && plain.tabComplete(Layer.server.getConsoleSender(), "nullcompleter", new String[] {"zz"})
                                .isEmpty(),
                "null tab completion suggests online player names (none match)");
        check(
                sender.getServer() == Layer.server
                        && blockSender.getServer() == Layer.server
                        && Layer.server
                                .getConsoleSender()
                                .name()
                                .equals(net.kyori.adventure.text.Component.text("CONSOLE")),
                "senders know their server, console's name");
    }

    /**
     * Bootstrap events (#529): registry event types exist (plugins' bootstrappers no longer fail
     * on RegistryEvents), composed enchantments become data pack JSON, tag events have their own
     * type per registry, pack metadata is read from a pack folder.
     */
    static void bootstrapEvents() throws Exception {
        var compose = io.papermc.paper.registry.event.RegistryEvents.ENCHANTMENT.compose();
        var entryAdd = io.papermc.paper.registry.event.RegistryEvents.ENCHANTMENT.entryAdd();
        check(
                compose.name().equals("registry_compose:minecraft:enchantment")
                        && entryAdd.newHandler(e -> {}).filter(k -> true).priority(1) != null,
                "registry event types");
        check(
                io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents.TAGS
                        .preFlatten(io.papermc.paper.registry.RegistryKey.BLOCK)
                        .name()
                        .equals("tags_pre_flatten:minecraft:block"),
                "tag event type per registry");
        var plugin = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                SelfTest.class.getClassLoader(),
                new Class<?>[] {org.bukkit.plugin.Plugin.class},
                (proxy, m, a) -> m.getName().equals("getName") ? "Test" : null);
        BootstrapEvents.fire(plugin, compose.name(), event -> {
            @SuppressWarnings("unchecked")
            var e = (io.papermc.paper.registry.event.RegistryComposeEvent<
                            org.bukkit.enchantments.Enchantment,
                            io.papermc.paper.registry.data.EnchantmentRegistryEntry.Builder>)
                    event;
            e.registry()
                    .register(
                            io.papermc.paper.registry.TypedKey.create(
                                    io.papermc.paper.registry.RegistryKey.ENCHANTMENT, "test:zap"),
                            b -> b.description(net.kyori.adventure.text.Component.text("Zap"))
                                    .supportedItems(e.getOrCreateTag(io.papermc.paper.registry.tag.TagKey.create(
                                            io.papermc.paper.registry.RegistryKey.ITEM, "minecraft:enchantable/sword")))
                                    .weight(5)
                                    .maxLevel(3)
                                    .anvilCost(2)
                                    .minimumCost(
                                            io.papermc.paper.registry.data.EnchantmentRegistryEntry.EnchantmentCost.of(
                                                    1, 10))
                                    .maximumCost(
                                            io.papermc.paper.registry.data.EnchantmentRegistryEntry.EnchantmentCost.of(
                                                    21, 10))
                                    .activeSlots(org.bukkit.inventory.EquipmentSlotGroup.MAINHAND));
        });
        var json = PluginPacks.generated("Test", "data/test/enchantment/zap.json");
        check(
                json != null
                        && json.getAsJsonObject()
                                .get("supported_items")
                                .getAsString()
                                .equals("#minecraft:enchantable/sword")
                        && json.getAsJsonObject().get("max_level").getAsInt() == 3
                        && json.getAsJsonObject()
                                        .get("min_cost")
                                        .getAsJsonObject()
                                        .get("per_level_above_first")
                                        .getAsInt()
                                == 10
                        && json.getAsJsonObject()
                                .get("slots")
                                .getAsJsonArray()
                                .get(0)
                                .getAsString()
                                .equals("mainhand")
                        && json.getAsJsonObject().has("effects"),
                "composed enchantment as data pack JSON: " + json);
        check(
                PluginPacks.folderName("My Plugin", "Extra Pack").equals("plugin_my_plugin_extra_pack"),
                "plugin pack folder name");
        java.nio.file.Path pack = java.nio.file.Files.createTempDirectory("pack");
        java.nio.file.Files.writeString(
                pack.resolve("pack.mcmeta"), "{\"pack\":{\"description\":\"d\",\"pack_format\":48}}");
        check(
                VDatapacks.meta(pack).getAsJsonObject("pack").get("pack_format").getAsInt() == 48,
                "pack.mcmeta of a folder");
        java.nio.file.Files.delete(pack.resolve("pack.mcmeta"));
        java.nio.file.Files.delete(pack);
    }

    /** A player's client-side API (#529): experience as Vanilla counts it, the packets' methods reach players. */
    static void playerClient() throws NoSuchMethodException {
        boolean levels = true;
        for (int level = 0; level < 60; level++) {
            levels &= VPlayerClient.pointsBelow(level + 1) - VPlayerClient.pointsBelow(level)
                    == VPlayerClient.pointsForLevel(level);
        }
        check(levels && VPlayerClient.pointsBelow(30) == 1395, "experience levels");
        for (String name : new String[] {"showDemoScreen", "showWinScreen", "resetTitle", "hideTitle", "clearTitle"}) {
            check(
                    VPlayerClient.class.getDeclaredMethod(name).isDefault()
                            && VPlayerClient.class.isAssignableFrom(VPlayer.class),
                    "Player." + name + " is the client packet");
        }
        byte[] b = new ClientPackets.Buf().f64(1.5).out.toByteArray();
        check(b.length == 8 && b[0] == 0x3F && b[1] == (byte) 0xF8, "double field");
    }

    /** #708: a layer without plugins still knows who is online, so the plugin manager answers players. */
    static void bareLayer() {
        var bare = Layer.baseKinds(true);
        check(
                bare.contains(org.openbukkit.abi.SoulEvents.event.PLAYER_JOIN)
                        && bare.contains(org.openbukkit.abi.SoulEvents.event.PLAYER_LEAVE)
                        && !bare.contains(org.openbukkit.abi.SoulEvents.event.PLAYER_COMMAND),
                "a layer without plugins tracks joins and quits only");
        check(
                Layer.baseKinds(false).containsAll(bare)
                        && Layer.baseKinds(false).contains(org.openbukkit.abi.SoulEvents.event.PLAYER_COMMAND),
                "a layer with plugins gets every player event");
    }

    /**
     * Every generated record (org.openbukkit.abi): its SIZE and field offsets are those of its
     * LAYOUT, the layout the host's records are checked against (#809).
     */
    static void abiLayouts() throws Exception {
        java.nio.file.Path where = java.nio.file.Path.of(org.openbukkit.abi.SoulCore.class
                .getProtectionDomain()
                .getCodeSource()
                .getLocation()
                .toURI());
        java.nio.file.FileSystem jar =
                java.nio.file.Files.isDirectory(where) ? null : java.nio.file.FileSystems.newFileSystem(where);
        java.nio.file.Path dir = (jar == null ? where : jar.getPath("/")).resolve("org/openbukkit/abi");
        java.util.List<String> names;
        try (var files = java.nio.file.Files.list(dir)) {
            names = files.map(f -> f.getFileName().toString())
                    .filter(n -> n.endsWith(".class"))
                    .map(n -> "org.openbukkit.abi." + n.substring(0, n.length() - ".class".length()))
                    .toList();
        }
        if (jar != null) {
            jar.close();
        }
        int records = 0;
        for (String name : names) {
            Class<?> c = Class.forName(name, false, SelfTest.class.getClassLoader());
            java.lang.reflect.Field layoutField;
            try {
                layoutField = c.getField("LAYOUT");
            } catch (NoSuchFieldException e) {
                continue;
            }
            if (!(layoutField.get(null) instanceof java.lang.foreign.StructLayout layout)) {
                continue;
            }
            records++;
            check0(c.getField("SIZE").getLong(null) == layout.byteSize(), name + ".SIZE is its LAYOUT's size");
            for (java.lang.reflect.Field f : c.getFields()) {
                if (f.getType() != long.class
                        || !Character.isLowerCase(f.getName().charAt(0))) {
                    continue;
                }
                String field = f.getName();
                if (layout.memberLayouts().stream()
                        .noneMatch(m -> m.name().equals(java.util.Optional.of(f.getName())))) {
                    field = field.substring(0, field.length() - 1); // a Java keyword: interface_
                }
                check0(
                        f.getLong(null)
                                == layout.byteOffset(java.lang.foreign.MemoryLayout.PathElement.groupElement(field)),
                        name + "." + f.getName() + " is its offset in LAYOUT");
            }
        }
        check(records > 100, "generated record layouts consistent (" + records + " records)");
    }

    static void check0(boolean ok, String what) {
        if (!ok) {
            throw new AssertionError(what);
        }
    }

    public static void main(String[] args) throws Throwable {
        try (var stack = org.bukkit.inventory.ItemStack.class.getResourceAsStream("ItemStack.class");
                var helper = PurpurItems.class.getResourceAsStream("PurpurItems.class")) {
            var methods = helper.readAllBytes();
            var once = org.openbukkit.boot.LayerLoader.withItemAccess(stack.readAllBytes(), methods);
            var twice = org.openbukkit.boot.LayerLoader.withItemAccess(once, methods);
            var parsed = java.lang.classfile.ClassFile.of().parse(twice);
            var signatures = new java.util.HashSet<String>();
            for (var m : parsed.methods()) {
                if (!signatures.add(m.methodName().stringValue() + m.methodType().stringValue())) {
                    throw new AssertionError("duplicate method on transformed ItemStack");
                }
            }
            check(signatures.contains("setDamage(I)V")
                            && signatures.contains("hasDisplayName()Z")
                            && signatures.contains("addEnchant(Lorg/bukkit/enchantments/Enchantment;IZ)Z")
                            && signatures.contains("damage(IZ)Z")
                            && signatures.contains("repair(I)V")
                            && signatures.contains("getLocalizedName()Ljava/lang/String;")
                            && signatures.contains("getDamage()I"),
                    "Purpur item bridge preserves primitive, reference and void signatures");
        }
        abiLayouts();
        bareLayer();
        versionAndGenerated(args);
        Layer.server = Impl.create(org.bukkit.craftbukkit.CraftServerBase.class);
        org.bukkit.Bukkit.setServer(Layer.server);
        Layer.server.init(new File("."));
        // #832: stacks, metas and players are serialized under CraftBukkit's aliases (BukkitObjectInputStream reads
        // them back)
        check(
                org.bukkit.configuration.serialization.ConfigurationSerialization.getAlias(VItemStack.class)
                                .equals("org.bukkit.inventory.ItemStack")
                        && org.bukkit.configuration.serialization.ConfigurationSerialization.getAlias(
                                        Impl.of(VItemMeta.class))
                                .equals("ItemMeta")
                        && org.bukkit.configuration.serialization.ConfigurationSerialization.getAlias(
                                        Impl.of(VPlayer.class))
                                .equals("Player")
                        && org.bukkit.configuration.serialization.ConfigurationSerialization.getClassByAlias(
                                        "org.openbukkit.VItemStack")
                                == org.bukkit.inventory.ItemStack.class,
                "configuration serialization aliases as on Paper");
        Class<?> serverClass = Layer.server.getClass();
        check(
                serverClass.getName().equals("org.bukkit.craftbukkit.CraftServer")
                        && serverClass.getDeclaredField("commandMap").get(Layer.server) == Layer.server.getCommandMap()
                        && serverClass.getDeclaredMethod("getCommandMap") != null
                        && serverClass.getDeclaredMethod("getMinecraftVersion") != null,
                "server class as on Paper (name, commandMap field, declared getCommandMap/getMinecraftVersion)");
        check(
                Layer.server.getPluginManager() instanceof org.bukkit.plugin.SimplePluginManager,
                "plugin manager is a SimplePluginManager");
        Api.publishWorlds(new long[] {0L});
        World world = (VWorld) VWorld.NEW.invokeExact(0L, "minecraft:overworld", "world");
        check(world.getName().equals("world") && world.getEnvironment() == World.Environment.NORMAL, "world name");
        Block block = world.getBlockAt(1, 2, 3);
        check(block.getRelative(org.bukkit.block.BlockFace.UP).getY() == 3, "block relative");
        Player player = VPlayer.create((VWorld) world, UUID.randomUUID(), "Alex");
        check(player.getName().equals("Alex"), "player name");
        SelfTestMovement.run((VWorld) world);
        // OldCombatMechanics reads the food rates and writes them back unchanged.
        player.setSaturatedRegenRate(player.getSaturatedRegenRate());
        check(
                player.getSaturatedRegenRate() == 10
                        && player.getUnsaturatedRegenRate() == 80
                        && player.getStarvationRate() == 80,
                "Vanilla food regeneration rates");
        check(
                refuses(player::saveData, IllegalStateException.class)
                        && refuses(player::loadData, IllegalStateException.class)
                        && !player.isOnline()
                        && player.getName().equals("Alex"),
                "saveData and loadData reject an inactive session and leave the player unchanged");
        withoutMojangClasses();
        SelfTestKinds.nmsDetection();
        SelfTestKinds.apiGaps(world);
        // WorldEdit's and FAWE's click debouncer reads the tick in every PlayerInteractEvent: unimplemented,
        // it threw before the wand cancelled the left click, and the block broke.
        check(
                !java.lang.reflect.Modifier.isAbstract(
                        VServer.class.getDeclaredMethod("getCurrentTick").getModifiers()),
                "Server.getCurrentTick is implemented");
        check(Layer.server.getPluginCommand("none") == null, "no commands");
        SelfTestApi.scoreboards();
        SelfTestApi.blockFacts();
        SelfTestApi.menus();
        SelfTestApi.mapCanvases();
        SelfTestApi.menuViews();
        SelfTestApi.structures();
        SelfTestApi.serverCalls();
        SelfTestApi.apiPartD();
        SelfTestApi.apiGaps730();
        SelfTestApi.messagePaths();
        SelfTestApi.configFiles();
        SelfTestApi.menuTypes(player);
        SelfTestApi.registryBuilders();
        SelfTestApi.playerFeatures();
        SelfTestApi.blockStates();
        SelfTestApi.trialBlocks();
        SelfTestApi.regressions((VWorld) world, player);
        SelfTestEvents.eventKinds();
        SelfTestEvents.scratchGrowth();
        SelfTestEvents.abi2Areas();
        SelfTestEvents.dialogs();
        SelfTestEvents.itemMetas();
        SelfTestEvents.itemMetasMore();
        SelfTestEvents.dataComponents();
        SelfTestEvents.useComponents();
        SelfTestEvents.worldEffects();
        playerClient();
        SelfTestKinds.entityKinds((VWorld) world);
        wardenAnger((VWorld) world);
        gcTelemetry();
        chunkLoadsEngine();
        offThreadLocation((VWorld) world);
        SelfTestEvents.entityMore((VWorld) world);
        SelfTestEvents.unsupported683((VWorld) world);
        SelfTestEvents.unsupported692((VWorld) world);
        SelfTestApi.apiGaps736((VWorld) world);
        SelfTest739.run((VWorld) world);
        SelfTest746.run((VWorld) world);
        SelfTest748.run((VWorld) world);
        SelfTest750.run();
        SelfTest750.commandSuggestions((VWorld) world, (VPlayer) player);
        SelfTest752.run();
        SelfTest790.run((VWorld) world);
        SelfTest824.run();
        SelfTestTracking.run((VWorld) world);
        SelfTest844.run();
        SelfTestWorldNames.run();
        SelfTest1030.run();
        SelfTest1134.run((VWorld) world);
        SelfTestEnableOnce.run();
        SelfTestPersistenceCompat.run();
        SelfTestInventoryCompat.run();
        sprint5Compat((VWorld) world, player);
        sprint6PluginSpeedup(player);
        SelfTestKinds.worldParts();
        SelfTestKinds.worldServerAccess(world);
        legacyMaterials(args.length > 1 ? args[1] : null);
        oldApiNames();
        paperCommands();
        bootstrapEvents();
        SelfTestEvents.pluginRun595();
        org.bukkit.permissions.Permission node =
                new org.bukkit.permissions.Permission("test.node", org.bukkit.permissions.PermissionDefault.TRUE);
        Layer.server.getPluginManager().addPermission(node);
        check(
                Layer.server.getPluginManager().getPermission("TEST.node") == node
                        && Layer.server
                                .getPluginManager()
                                .getDefaultPermissions(false)
                                .contains(node),
                "permission registry");
        if (args.length > 0) {
            for (String name : new String[] {"HelloBukkit.jar", "VBench.jar"}) {
                try (JarFile jar = new JarFile(new File(args[0], name));
                        InputStream in = jar.getInputStream(jar.getJarEntry("plugin.yml"))) {
                    PluginDescriptionFile d = new PluginDescriptionFile(in);
                    check(!d.getCommands().isEmpty(), "plugin.yml of " + d.getFullName());
                }
            }
        }
        System.out.println("self test passed");
    }

    /** The version string names the packaged layer version; every implementation class is generated. */
    private static void versionAndGenerated(String[] args) throws Throwable {
        String packaged =
                java.nio.file.Files.readAllLines(new File(args[0], "openbukkit/plugin.toml").toPath()).stream()
                        .filter(l -> l.startsWith("version = "))
                        .findFirst()
                        .orElseThrow()
                        .replace("version = ", "")
                        .replace("\"", "");
        check(
                new VBuildInfo()
                        .asString(io.papermc.paper.ServerBuildInfo.StringRepresentation.VERSION_FULL)
                        .equals(ServerGame.get().minecraft() + " (Open Bukkit Layer " + packaged + ")"),
                "version string names the layer version " + packaged);
        for (Class<?> c : new Class<?>[] {
            VServer.class,
            VWorld.class,
            VBlock.class,
            VEntity.class,
            VPlayer.class,
            VConsole.class,
            VPluginManager.class,
            VScheduler.class,
            VBridge.class,
            VOfflinePlayer.class,
            VProfile.class,
            VChunk.class,
            VWorldBorder.class,
            VUnsafe.class,
            VScoreboard.class,
            VScoreboard.VTeam.class,
            VPlayerInventory.class,
            org.openbukkit.registry.VBlockType.class,
            org.openbukkit.registry.VItemType.class,
            org.bukkit.craftbukkit.CraftServerBase.class
        }) {
            Class<?> impl = Impl.of(c);
            check(
                    c.isAssignableFrom(impl) && !java.lang.reflect.Modifier.isAbstract(impl.getModifiers()),
                    "generated " + impl.getName());
        }
    }

    /** Item and entity classes link and reflect without Mojang's classes; NMS-only members stay out. */
    private static void withoutMojangClasses() throws Throwable {
        // Item stacks without Mojang's classes (#383): linking the item classes (verifying their code, as
        // new ItemStack(type) does through VItemType) and loading CraftItemStack by name resolve no
        // Mojang type. Making a stack needs the server's registries, which this test has not.
        for (String name : new String[] {
            "org.openbukkit.VItemStack",
            "org.openbukkit.VItemMeta",
            "org.openbukkit.registry.VItemType",
            "org.bukkit.craftbukkit.inventory.CraftItemStack"
        }) {
            check(Class.forName(name).getSimpleName() != null, "item class links without Mojang's classes: " + name);
        }
        // LuckPerms reflects over CraftEntity's own members without NMS mode and replaces the
        // shared permissions of entities that are not players.
        java.lang.reflect.Method permBase =
                org.bukkit.craftbukkit.entity.CraftEntity.class.getDeclaredMethod("getPermissibleBase");
        permBase.setAccessible(true);
        java.lang.reflect.Field permField = org.bukkit.craftbukkit.entity.CraftEntity.class.getDeclaredField("perm");
        permField.setAccessible(true);
        check(
                permBase.invoke(null) == permField.get(null),
                "CraftEntity.getPermissibleBase and perm without Mojang's classes");
        // Multiverse-Inventories and others reflect over the entity classes' own members (#521).
        for (Class<?> c : new Class<?>[] {
            org.bukkit.craftbukkit.entity.CraftEntity.class,
            org.bukkit.craftbukkit.entity.CraftLivingEntity.class,
            org.bukkit.craftbukkit.entity.CraftHumanEntity.class,
            org.bukkit.craftbukkit.entity.CraftPlayer.class
        }) {
            check(
                    c.getDeclaredMethods() != null && c.getDeclaredFields() != null,
                    c.getSimpleName() + " members reflect without Mojang's classes");
        }
        // In NMS mode the CraftBukkit entity classes declare getHandle (ViaVersion's getDeclaredMethod).
        for (String name :
                new String[] {"org.bukkit.craftbukkit.entity.CraftEntity", "org.bukkit.craftbukkit.entity.CraftPlayer"
                }) {
            byte[] plain;
            try (InputStream in =
                    SelfTest.class.getClassLoader().getResourceAsStream(name.replace('.', '/') + ".class")) {
                plain = in.readAllBytes();
            }
            check(
                    java.lang.classfile.ClassFile.of()
                                    .parse(org.openbukkit.boot.LayerLoader.declareHandle(name, plain))
                                    .methods()
                                    .stream()
                                    .anyMatch(m -> m.methodName().equalsString("getHandle"))
                            && java.lang.classfile.ClassFile.of().parse(plain).methods().stream()
                                    .noneMatch(m -> m.methodName().equalsString("getHandle")),
                    name + " declares getHandle in NMS mode only");
        }
        // Without NMS mode the entity classes' superclasses keep no member naming Mojang's types:
        // WorldGuard's getMethod("getHandle") on CraftPlayer must fail with NoSuchMethodException.
        for (String name : new String[] {
            "org.bukkit.craftbukkit.entity.CraftEntityHandle",
            "org.bukkit.craftbukkit.entity.CraftPlayerHandle",
            "org.bukkit.craftbukkit.CraftWorld",
            "org.bukkit.craftbukkit.block.CraftBlock",
            "org.bukkit.craftbukkit.block.CraftBlockState",
            "org.bukkit.craftbukkit.block.CraftBlockEntityState"
        }) {
            byte[] plain;
            try (InputStream in =
                    SelfTest.class.getClassLoader().getResourceAsStream(name.replace('.', '/') + ".class")) {
                plain = in.readAllBytes();
            }
            var model = java.lang.classfile.ClassFile.of()
                    .parse(org.openbukkit.boot.LayerLoader.withoutMojangMembers(name, plain));
            check(
                    model.methods().stream()
                                    .noneMatch(m -> org.openbukkit.boot.LayerLoader.mojangTypes(
                                            m.methodType().stringValue()))
                            && model.methods().stream()
                                    .anyMatch(m -> m.methodName().equalsString("<init>")),
                    name + " has no Mojang-typed member without NMS mode");
        }
    }

    /**
     * Plugins without api-version (#544): legacy materials and data values convert with the table
     * of Minecraft's data fixers (from the jars on {@code minecraft}, a class path), and such a
     * plugin's classes see legacy materials.
     */
    @SuppressWarnings("deprecation")
    static void legacyMaterials(String minecraft) throws Exception {
        if (minecraft == null) {
            System.out.println("skipped: legacy materials (no Minecraft jars given)");
            return;
        }
        java.util.List<java.net.URL> urls = new java.util.ArrayList<>();
        for (String p : minecraft.split(File.pathSeparator)) {
            urls.add(new File(p).toURI().toURL());
        }
        long start = System.nanoTime();
        LegacyMaterials.useJars(urls.toArray(java.net.URL[]::new));
        check(
                true,
                "legacy material table from Minecraft's data fixers in " + (System.nanoTime() - start) / 1_000_000
                        + " ms");
        check(
                LegacyMaterials.modern(Material.LEGACY_WOOL, 14, true) == Material.RED_WOOL
                        && LegacyMaterials.modern(Material.LEGACY_LOG, 2, false) == Material.BIRCH_LOG
                        && LegacyMaterials.modern(Material.LEGACY_LOG, 6, false) == Material.BIRCH_LOG
                        && LegacyMaterials.modern(Material.LEGACY_STEP, 0, false) == Material.SMOOTH_STONE_SLAB
                        && LegacyMaterials.modern(Material.LEGACY_LONG_GRASS, 1, false) == Material.SHORT_GRASS
                        && LegacyMaterials.modern(Material.LEGACY_INK_SACK, 15, true) == Material.BONE_MEAL
                        && LegacyMaterials.modern(Material.LEGACY_MONSTER_EGG, 50, true) == Material.CREEPER_SPAWN_EGG
                        && LegacyMaterials.modern(Material.LEGACY_SIGN, 0, true) == Material.OAK_SIGN
                        && LegacyMaterials.modern(Material.LEGACY_SKULL_ITEM, 3, true) == Material.PLAYER_HEAD
                        && LegacyMaterials.modern(Material.LEGACY_DIAMOND_SWORD, 5, true) == Material.DIAMOND_SWORD,
                "legacy materials with data values to today's");
        check(
                LegacyMaterials.legacy(Material.RED_WOOL, false) == Material.LEGACY_WOOL
                        && LegacyMaterials.legacy(Material.OAK_SIGN, true) == Material.LEGACY_SIGN
                        && LegacyMaterials.legacy(Material.OAK_SIGN, false) == Material.LEGACY_SIGN_POST
                        && LegacyMaterials.legacy(Material.STONE, false) == Material.LEGACY_STONE
                        && LegacyMaterials.legacy(Material.NETHERITE_INGOT, true) == Material.LEGACY_AIR,
                "today's materials to legacy ones");
        var unsafe = org.bukkit.Bukkit.getUnsafe();
        check(
                unsafe.fromLegacy(new org.bukkit.material.MaterialData(Material.LEGACY_WOOL, (byte) 14), true)
                                == Material.RED_WOOL
                        && unsafe.toLegacy(Material.RED_WOOL) == Material.LEGACY_WOOL
                        && unsafe.fromLegacy(Material.LEGACY_STONE) == Material.STONE
                        && org.bukkit.UnsafeValues.isLegacyPlugin(plugin(null))
                        && !org.bukkit.UnsafeValues.isLegacyPlugin(plugin("1.16")),
                "UnsafeValues legacy conversion and legacy plugins");
        org.bukkit.material.MaterialData stairs = LegacyMaterials.data(blockData(
                Material.OAK_STAIRS, "minecraft:oak_stairs[facing=east,half=top,shape=straight,waterlogged=false]"));
        org.bukkit.material.MaterialData wool =
                LegacyMaterials.data(blockData(Material.RED_WOOL, "minecraft:red_wool"));
        check(
                stairs.getItemType() == Material.LEGACY_WOOD_STAIRS
                        && stairs.getData() == 4
                        && wool.getItemType() == Material.LEGACY_WOOL
                        && wool.getData() == 14,
                "block states to legacy data values: " + stairs + ", " + wool);
        // A plugin class rewritten as for a plugin without api-version.
        Material[] set = new Material[1];
        Block block = (Block) java.lang.reflect.Proxy.newProxyInstance(
                SelfTest.class.getClassLoader(),
                new Class<?>[] {Block.class},
                (proxy, method, a) -> switch (method.getName()) {
                    case "getType" -> Material.RED_WOOL;
                    case "setType" -> {
                        set[0] = (Material) a[0];
                        yield null;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        ClassLoader rewriting = new ClassLoader(SelfTest.class.getClassLoader()) {
            @Override
            protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
                if (!name.startsWith(LegacySample.class.getName())) {
                    return super.loadClass(name, resolve);
                }
                synchronized (getClassLoadingLock(name)) {
                    Class<?> c = findLoadedClass(name);
                    if (c == null) {
                        try (InputStream in = getParent().getResourceAsStream(name.replace('.', '/') + ".class")) {
                            byte[] b = LegacyMaterialCalls.rewrite(in.readAllBytes(), null);
                            c = defineClass(name, b, 0, b.length);
                        } catch (java.io.IOException e) {
                            throw new ClassNotFoundException(name, e);
                        }
                    }
                    return c;
                }
            }
        };
        String seen = (String) rewriting
                .loadClass(LegacySample.class.getName())
                .getMethod("run", Block.class)
                .invoke(null, block);
        int legacyCount = Material.values().length - LegacyMaterials.FIRST;
        check(
                seen.equals("LEGACY_WOOL 3 LEGACY_STONE " + legacyCount + " LEGACY_WOOL LEGACY_WOOL "
                                + (Material.LEGACY_DIRT.ordinal() - LegacyMaterials.FIRST))
                        && set[0] == Material.STONE,
                "plugin without api-version sees legacy materials: " + seen + ", set " + set[0]);
    }

    /** API names older plugins use (#544): renamed constants and InventoryView, a class before 1.21. */
    static void oldApiNames() {
        check(
                "LEAPING".equals(LegacyNames.newName("org/bukkit/potion/PotionType", "JUMP"))
                        && "HIDE_ADDITIONAL_TOOLTIP"
                                .equals(LegacyNames.newName("org/bukkit/inventory/ItemFlag", "HIDE_POTION_EFFECTS"))
                        && "SWEEPING_EDGE"
                                .equals(LegacyNames.newName("org/bukkit/enchantments/Enchantment", "SWEEPING")),
                "old PotionType, ItemFlag and Enchantment names");
        java.lang.constant.ClassDesc view = java.lang.constant.ClassDesc.of("org.bukkit.inventory.InventoryView");
        byte[] old = java.lang.classfile.ClassFile.of()
                .build(
                        java.lang.constant.ClassDesc.of("old.Menu"),
                        cb -> cb.withMethodBody(
                                "title",
                                java.lang.constant.MethodTypeDesc.of(java.lang.constant.ConstantDescs.CD_String, view),
                                java.lang.classfile.ClassFile.ACC_PUBLIC | java.lang.classfile.ClassFile.ACC_STATIC,
                                b -> b.aload(0)
                                        .invokevirtual(
                                                view,
                                                "getTitle",
                                                java.lang.constant.MethodTypeDesc.of(
                                                        java.lang.constant.ConstantDescs.CD_String))
                                        .areturn()));
        boolean iface = java.lang.classfile.ClassFile.of()
                .parse(LegacyNames.rewrite(old, SelfTest.class.getClassLoader(), null))
                .methods()
                .stream()
                .flatMap(m -> m.code().orElseThrow().elementList().stream())
                .anyMatch(e -> e instanceof java.lang.classfile.instruction.InvokeInstruction ii
                        && ii.opcode() == java.lang.classfile.Opcode.INVOKEINTERFACE
                        && ii.name().equalsString("getTitle"));
        check(iface, "InventoryView class calls of older plugins become interface calls");
    }

    static org.bukkit.block.data.BlockData blockData(Material type, String text) {
        return (org.bukkit.block.data.BlockData) java.lang.reflect.Proxy.newProxyInstance(
                SelfTest.class.getClassLoader(),
                new Class<?>[] {org.bukkit.block.data.BlockData.class},
                (proxy, method, a) -> switch (method.getName()) {
                    case "getMaterial" -> type;
                    case "getAsString" -> text;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A plugin of an api-version (none: null), for {@code UnsafeValues.isLegacyPlugin}. */
    static org.bukkit.plugin.Plugin plugin(String apiVersion) throws Exception {
        PluginDescriptionFile d =
                new PluginDescriptionFile(new java.io.StringReader("name: Old\nversion: '1.0'\nmain: old.Main\n"
                        + (apiVersion != null ? "api-version: '" + apiVersion + "'\n" : "")));
        return (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                SelfTest.class.getClassLoader(),
                new Class<?>[] {org.bukkit.plugin.Plugin.class},
                (proxy, method, a) -> {
                    if (method.getName().equals("getDescription")) {
                        return d;
                    }
                    throw new UnsupportedOperationException(method.getName());
                });
    }

    /** A thread outside callbacks cannot use a cached location from an expired player session. */
    static void offThreadLocation(VWorld world) throws InterruptedException {
        VPlayer player = VPlayer.create(world, UUID.randomUUID(), "Steve");
        player.cacheLocation(new org.bukkit.Location(world, 0.5, 64, 0.5));
        var at = new org.bukkit.Location(world, 300.5, 150, 0.5, 90, 10);
        var draft = world.createEntity(at, org.bukkit.entity.Zombie.class);
        boolean[] rejected = new boolean[1];
        org.bukkit.Location[] seen = new org.bukkit.Location[1];
        Thread reader = new Thread(
                () -> {
                    try {
                        player.getLocation();
                    } catch (IllegalStateException expected) {
                        rejected[0] = true;
                    }
                    seen[0] = draft.getLocation();
                },
                "voice reader");
        reader.start();
        reader.join();
        check(rejected[0] && at.equals(seen[0]), "off-thread position requires a live session or detached data");
    }

    /** A warden's anger as AngerManagement keeps it (#587): per suspect, at most 150, the level by the highest. */
    static void wardenAnger(VWorld world) {
        UUID id = UUID.randomUUID();
        UUID other = UUID.randomUUID();
        VEntityKinds.DETACHED.put(id, new java.util.LinkedHashMap<>());
        VEntityKinds.DETACHED.put(other, new java.util.LinkedHashMap<>());
        var warden = (org.bukkit.entity.Warden) VEntity.create(world, id, org.bukkit.entity.EntityType.WARDEN);
        var suspect = VEntity.create(world, other, org.bukkit.entity.EntityType.PIG);
        warden.setAnger(suspect, 90);
        check(
                warden.getAnger(suspect) == 90
                        && warden.getHighestAnger() == 90
                        && warden.getAngerLevel() == org.bukkit.entity.Warden.AngerLevel.ANGRY,
                "Warden.setAnger");
        warden.increaseAnger(suspect, 100);
        check(warden.getAnger(suspect) == 150, "Warden.increaseAnger stops at 150");
        warden.clearAnger(suspect);
        check(
                warden.getAnger(suspect) == 0 && warden.getAngerLevel() == org.bukkit.entity.Warden.AngerLevel.CALM,
                "Warden.clearAnger");
        VEntityKinds.DETACHED.remove(id);
        VEntityKinds.DETACHED.remove(other);
    }

    /** GC pause telemetry ring buffer, threshold filtering, percentiles, and disabled mode. */
    static void gcTelemetry() {
        check(GcTelemetry.parseThreshold(null) == 100L, "GcTelemetry default threshold");
        check(GcTelemetry.parseThreshold("0") == 0L, "GcTelemetry disabled threshold");
        check(GcTelemetry.parseThreshold("250") == 250L, "GcTelemetry custom threshold");
        var rec = new GcTelemetry.Recorder(8);
        // Feed 12 samples (> capacity 8) to verify bounded ring buffer wrapping.
        long[] sample = {10, 20, 30, 40, 50, 60, 70, 80, 90, 120, 150, 200};
        long ts = 1_000_000L;
        int slow = 0;
        for (long d : sample) {
            if (rec.record(d, "G1 Young", "G1 Evacuation Pause", 400_000_000L, 120_000_000L, ts, 100L)) {
                slow++;
            }
            ts += 5_000L;
        }
        var snap = rec.snapshot(100L);
        check(slow == 3 && snap.slowPauses() == 3, "GcTelemetry slow pause count");
        check(snap.totalPauses() == 12 && snap.maxPauseMs() == 200L, "GcTelemetry total & max");
        // Ring holds last 8 values: [50, 60, 70, 80, 90, 120, 150, 200] -> p50=80, p95=200, p99=200.
        check(snap.p50Ms() == 80L && snap.p95Ms() == 200L && snap.p99Ms() == 200L, "GcTelemetry percentiles");
        check(snap.pausesPerMinute() > 0.0 && "G1 Young".equals(snap.lastGcName()), "GcTelemetry metadata");
        // Threshold 0 never flags slow pauses.
        check(!rec.record(500L, "G1 Old", "System.gc()", 500_000_000L, 100_000_000L, ts, 0L), "GcTelemetry off");
    }

    /** Async ChunkLoads.Engine: bounds, coalescing, cancel, partial failure, plugin tickets, shutdown, saturation. */
    static void chunkLoadsEngine() {
        var loaded = new java.util.HashSet<Long>();
        var tickets = new java.util.HashSet<Long>();
        var pluginHeld = new java.util.HashSet<Long>();
        var refuse = new java.util.HashSet<Long>();
        var tasks = new java.util.ArrayDeque<Runnable>();
        var mainThread = Thread.currentThread();
        var port = new ChunkLoads.Port<String>() {
            private long k(int x, int z) {
                return ((long) x << 32) | (z & 0xFFFFFFFFL);
            }

            @Override
            public boolean isLoaded(int x, int z) {
                return loaded.contains(k(x, z));
            }

            @Override
            public boolean isGenerated(int x, int z) {
                return false;
            }

            @Override
            public boolean setTicket(int x, int z, boolean add) {
                long key = k(x, z);
                if (add && refuse.contains(key)) {
                    return false;
                }
                if (add) tickets.add(key);
                else tickets.remove(key);
                return true;
            }

            @Override
            public boolean loadSync(int x, int z) {
                return false;
            }

            @Override
            public String chunk(int x, int z) {
                return x + "," + z;
            }

            @Override
            public boolean hasPluginTicket(int x, int z) {
                return pluginHeld.contains(k(x, z));
            }

            @Override
            public void scheduleMain(Runnable task) {
                tasks.addLast(task);
            }

            @Override
            public void logError(String message, Throwable error) {}
        };
        var eng = new ChunkLoads.Engine<>(port, 2, 6);
        var f1 = eng.request(0, 0, true);
        var f1dup = eng.request(0, 0, true);
        var f2 = eng.request(1, 0, true);
        var f3 = eng.request(2, 0, true);
        var f4 = eng.request(3, 0, true);
        var fCancelQueued = eng.request(4, 0, true);
        // 7th waiter exceeds maxWaiting=6 -> rejected cleanly.
        var fOverflow = eng.request(5, 0, true);
        check(fOverflow.isCompletedExceptionally(), "ChunkLoads queue saturation rejected");
        fCancelQueued.cancel(true);
        // Pump 1: admits only maxInFlight=2 chunks (0,0 and 1,0); 2,0 and 3,0 stay queued.
        tasks.removeFirst().run();
        check(
                tickets.size() == 2
                        && eng.stats().inFlight() == 2
                        && eng.stats().queued() == 2,
                "ChunkLoads bounded in-flight");
        // Cancel both waiters on (0,0) -> ticket released and (2,0) admitted on next pump.
        f1.cancel(true);
        f1dup.cancel(true);
        tasks.removeFirst().run();
        check(eng.stats().inFlight() == 2 && !tickets.contains(0L), "ChunkLoads cancel releases ticket");
        // Finish (1,0) and verify callback thread is mainThread; keep plugin ticket on (2,0); refuse (3,0).
        var callbackOk = new boolean[1];
        f2.thenAccept(c -> callbackOk[0] = (Thread.currentThread() == mainThread && "1,0".equals(c)));
        pluginHeld.add(2L << 32);
        loaded.add(1L << 32);
        loaded.add(2L << 32);
        refuse.add(3L << 32);
        tasks.removeFirst().run();
        check(callbackOk[0] && f2.isDone(), "ChunkLoads callback runs on main thread");
        check(!tickets.contains(1L << 32), "ChunkLoads releases finished load ticket");
        check(
                f3.isDone() && !f3.isCompletedExceptionally() && f4.isCompletedExceptionally(),
                "ChunkLoads partial failure isolated");
        // Shutdown cancels pending requests cleanly.
        var eng2 = new ChunkLoads.Engine<>(port, 2, 4);
        var fp = eng2.request(9, 9, true);
        eng2.shutdown(true);
        check(fp.isCancelled() || fp.isCompletedExceptionally(), "ChunkLoads shutdown cancels pending");
        // Duplicate request coalescing shares a single ticket.
        tasks.clear();
        var eng3 = new ChunkLoads.Engine<>(port, 2, 4);
        tickets.clear();
        loaded.clear();
        refuse.clear();
        var da = eng3.request(7, 7, true);
        var db = eng3.request(7, 7, true);
        tasks.removeFirst().run();
        check(tickets.size() == 1 && eng3.stats().inFlight() == 1, "ChunkLoads duplicate coalesced to 1 ticket");
        loaded.add((7L << 32) | 7L);
        tasks.removeFirst().run();
        check(
                "7,7".equals(da.join()) && "7,7".equals(db.join()) && tickets.isEmpty(),
                "ChunkLoads duplicate completes all");
    }

    /** Sprint-5 Paper/Purpur API compat: Server.Spigot configs, createProfile fallback, pre-spawn entity properties. */
    static void sprint5Compat(VWorld world, Player player) throws Exception {
        // 1. Server.Spigot YAML config getters: non-null, cached, reflectively accessible.
        var spigot = Layer.server.spigot();
        check(spigot instanceof VServer.ServerSpigot, "Server.spigot() exposes public ServerSpigot adapter");
        for (String method : new String[] {"getConfig", "getSpigotConfig", "getBukkitConfig", "getPaperConfig"}) {
            var m = spigot.getClass().getMethod(method);
            Object first = m.invoke(spigot);
            Object second = m.invoke(spigot);
            check(
                    first instanceof org.bukkit.configuration.file.YamlConfiguration && first == second,
                    "Server.Spigot." + method + "() returns cached non-null YamlConfiguration");
        }

        // 2. createProfile(UUID, String): safe fallback without native runtime for online, offline, and null profiles.
        VPlayer vp = (VPlayer) player;
        Layer.server.players.put(vp.getUniqueId(), vp);
        try {
            var onlineProf = Layer.server.createProfile(vp.getUniqueId(), null);
            check(
                    vp.getUniqueId().equals(onlineProf.getId()) && vp.getName().equals(onlineProf.getName()),
                    "createProfile resolves online player safely without native runtime");
        } finally {
            Layer.server.players.remove(vp.getUniqueId());
        }
        UUID offlineId = UUID.randomUUID();
        var offlineProf = Layer.server.createProfile(offlineId, "OfflineOne");
        var emptyProf = Layer.server.createProfile((UUID) null, null);
        check(
                offlineId.equals(offlineProf.getId())
                        && "OfflineOne".equals(offlineProf.getName())
                        && emptyProf.getId() == null
                        && emptyProf.getName() == null
                        && refuses(() -> Layer.server.createProfile(offlineId, "0123456789abcdefX"),
                                IllegalArgumentException.class),
                "createProfile handles offline, null, and overlong names");

        // 3. Unspawned.State pre-spawn HEALTH and base properties read/write + NBT preservation.
        var draft = world.createEntity(new org.bukkit.Location(world, 4, 64, 8), org.bukkit.entity.Zombie.class);
        check(draft.getHealth() == 20.0 && draft.getMaxHealth() == 20.0, "pre-spawn default health and maxHealth");
        draft.setMaxHealth(30.0);
        draft.setHealth(12.5);
        draft.setAbsorptionAmount(4.0);
        ((VEntity) draft).setPersistenceRequired(true);
        draft.setCanPickupItems(true);
        check(
                draft.getMaxHealth() == 30.0
                        && draft.getHealth() == 12.5
                        && draft.getAbsorptionAmount() == 4.0
                        && ((VEntity) draft).isPersistenceRequired()
                        && draft.getCanPickupItems()
                        && draft.isCollidable()
                        && draft.isAware(),
                "pre-spawn entity properties read back without UnsupportedOperationException");
        var snapshot = VWorldGaps.Unspawned.release(draft);
        check(
                snapshot != null
                        && snapshot.get("Health") instanceof Number h
                        && h.doubleValue() == 12.5
                        && snapshot.get("AbsorptionAmount") instanceof Number a
                        && a.doubleValue() == 4.0
                        && snapshot.get("PersistenceRequired") instanceof Number p
                        && p.intValue() == 1
                        && (Boolean.TRUE.equals(snapshot.get("CanPickUpLoot"))
                                || (snapshot.get("CanPickUpLoot") instanceof Number c && c.intValue() == 1)),
                "pre-spawn entity properties preserved in NBT snapshot: " + snapshot);
    }

    /** Sprint-6 plugin speedup: lock-free FTask, VScheduler Consumer task, priority-sliced event dispatch, O(1) getPlayerExact. */
    static void sprint6PluginSpeedup(Player player) {
        var plugin = (org.bukkit.plugin.Plugin) java.lang.reflect.Proxy.newProxyInstance(
                SelfTest.class.getClassLoader(),
                new Class<?>[] {org.bukkit.plugin.Plugin.class},
                (p, m, a) -> switch (m.getName()) {
                    case "isEnabled" -> true;
                    case "getName" -> "Sprint6Test";
                    case "equals" -> p == a[0];
                    case "hashCode" -> System.identityHashCode(p);
                    case "toString" -> "Sprint6Test";
                    default -> null;
                });

        // 1. Lock-free VFolia.FTask state transitions (one-shot and repeating with cancel-while-running).
        var oneShot = new VFolia.FTask(plugin, false);
        int[] runs = {0};
        check(
                oneShot.runOnce(t -> runs[0]++)
                        && runs[0] == 1
                        && oneShot.getExecutionState()
                                == io.papermc.paper.threadedregions.scheduler.ScheduledTask.ExecutionState.FINISHED
                        && !oneShot.runOnce(t -> runs[0]++)
                        && oneShot.cancel()
                                == io.papermc.paper.threadedregions.scheduler.ScheduledTask.CancelledState
                                        .ALREADY_EXECUTED,
                "VFolia.FTask one-shot CAS transitions");
        var repeating = new VFolia.FTask(plugin, true);
        io.papermc.paper.threadedregions.scheduler.ScheduledTask.CancelledState[] cancelDuringRun = {null};
        check(
                repeating.runOnce(t -> cancelDuringRun[0] = t.cancel())
                        && cancelDuringRun[0]
                                == io.papermc.paper.threadedregions.scheduler.ScheduledTask.CancelledState
                                        .NEXT_RUNS_CANCELLED
                        && repeating.getExecutionState()
                                == io.papermc.paper.threadedregions.scheduler.ScheduledTask.ExecutionState.CANCELLED
                        && !repeating.runOnce(t -> runs[0]++),
                "VFolia.FTask repeating cancel-while-running CAS transitions");

        check(
                VScheduler.timerPeriod(0) == 1
                        && VScheduler.timerPeriod(7) == 7
                        && VScheduler.timerPeriod(-1) == 0
                        && VScheduler.timerPeriod(Long.MIN_VALUE) == 0,
                "Bukkit timers repeat every tick for period zero and run once for negative periods");
        var unit = java.util.concurrent.TimeUnit.DAYS;
        check(
                refuses(() -> VFolia.ASYNC.runDelayed(plugin, t -> {}, -1, unit), IllegalArgumentException.class)
                        && refuses(
                                () -> VFolia.ASYNC.runAtFixedRate(plugin, t -> {}, -1, 1, unit),
                                IllegalArgumentException.class),
                "Folia async rejects negative delays before publishing a task");
        var timer = AsyncTimers.create("timer cancellation test");
        try {
            var retained = timer.schedule(() -> {}, 1, unit);
            for (int i = 0; i < 1024; i++) {
                timer.schedule(() -> {}, 2, unit).cancel(false);
            }
            check(timer.getQueue().size() == 1 && timer.getQueue().peek() == retained,
                    "async cancellation removes delayed entries behind a live timer immediately");
        } finally {
            timer.shutdownNow();
        }
        var delayed = VFolia.ASYNC.runDelayed(plugin, t -> {}, 1, unit);
        var periodic = VFolia.ASYNC.runAtFixedRate(plugin, t -> {}, 1, 1, unit);
        VFolia.ASYNC.cancelTasks(plugin);
        check(delayed.isCancelled() && periodic.isCancelled(), "plugin cleanup cancels pending Folia timers");

        // 2. VScheduler.Task direct Consumer invocation without CountDownLatch / wrapper array.
        org.bukkit.scheduler.BukkitTask[] seenTask = {null};
        var consumerTask = new VScheduler.Task(plugin, t -> seenTask[0] = t, false, false);
        consumerTask.invoke();
        check(
                seenTask[0] == consumerTask && consumerTask.getOwner() == plugin && !consumerTask.isSync(),
                "VScheduler.Task invokes Consumer directly with self");

        // 3. VPluginManager.call priority-sliced dispatch & O(1) VServer.getPlayerExact.
        var handlers = new org.bukkit.event.HandlerList();
        var dummyEvent = new org.bukkit.event.Event() {
            @Override
            public org.bukkit.event.HandlerList getHandlers() {
                return handlers;
            }
        };
        var order = new java.util.ArrayList<org.bukkit.event.EventPriority>();
        org.bukkit.event.Listener emptyListener = new org.bukkit.event.Listener() {};
        for (var prio : new org.bukkit.event.EventPriority[] {
            org.bukkit.event.EventPriority.MONITOR,
            org.bukkit.event.EventPriority.LOWEST,
            org.bukkit.event.EventPriority.NORMAL
        }) {
            handlers.register(new org.bukkit.plugin.RegisteredListener(
                    emptyListener, (l, e) -> order.add(prio), prio, plugin, false));
        }
        Layer.server.pluginManager.call(dummyEvent, org.bukkit.event.EventPriority.NORMAL);
        check(
                order.equals(java.util.List.of(org.bukkit.event.EventPriority.NORMAL)),
                "VPluginManager.call(event, NORMAL) invokes only NORMAL priority");
        order.clear();
        Layer.server.pluginManager.call(dummyEvent, null);
        check(
                order.equals(java.util.List.of(
                        org.bukkit.event.EventPriority.LOWEST,
                        org.bukkit.event.EventPriority.NORMAL,
                        org.bukkit.event.EventPriority.MONITOR)),
                "VPluginManager.call(event, null) invokes all priorities in order");
        handlers.unregister(plugin);

        VPlayer vp = (VPlayer) player;
        String lowerName = vp.getName().toLowerCase(java.util.Locale.ROOT);
        Layer.server.players.put(vp.getUniqueId(), vp);
        Layer.server.playersByName.put(lowerName, vp);
        try {
            check(
                    Layer.server.getPlayerExact(vp.getName().toUpperCase(java.util.Locale.ROOT)) == vp
                            && Layer.server.getPlayerExact(null) == null,
                    "VServer.getPlayerExact resolves via O(1) playersByName map");
            Layer.server.playersByName.remove(lowerName, vp);
            check(
                    Layer.server.getPlayerExact(vp.getName()) == vp,
                    "VServer.getPlayerExact falls back cleanly when players map is mutated directly");
        } finally {
            Layer.server.playersByName.remove(lowerName, vp);
            Layer.server.players.remove(vp.getUniqueId(), vp);
        }

        // 4. VPlayerInventory off-owner snapshot cache: no status 7 on network/non-owner threads.
        var inv = (VPlayerInventory) VPlayerInventory.create(vp);
        inv.cacheSlot(0, "container.0", "{id:\"minecraft:stone\",count:3}");
        Thread prevOwner = org.openbukkit.jvm.Native.owner;
        org.openbukkit.jvm.Native.owner = null;
        try {
            check(inv.getHeldItemSlot() == 0, "VPlayerInventory.getHeldItemSlot returns cached slot off-owner");
            var handItem = inv.cachedItem("weapon.mainhand", VPlayerInventory.MAIN_HAND);
            check(
                    handItem != null && handItem.getType() == org.bukkit.Material.STONE && handItem.getAmount() == 3,
                    "VPlayerInventory cache syncs MAIN_HAND");
            check(
                    inv.getItem(1) == null,
                    "VPlayerInventory.getItem returns null for uncached slot off-owner without status 7");
            inv.onHeldSlot(2);
            check(
                    inv.getHeldItemSlot() == 2
                            && inv.cachedItem("weapon.mainhand", VPlayerInventory.MAIN_HAND) == null,
                    "VPlayerInventory.onHeldSlot clears stale MAIN_HAND when target hotbar slot is empty");
        } finally {
            org.openbukkit.jvm.Native.owner = prevOwner;
        }
    }
}
