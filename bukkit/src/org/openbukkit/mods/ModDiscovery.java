// SPDX-License-Identifier: GPL-3.0-only
package org.openbukkit.mods;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.openbukkit.abi.SoulCore;
import org.openbukkit.jvm.Native;

/**
 * Phase M1 hybrid mod discovery: scans {@code mods/} for Fabric ({@code fabric.mod.json}) and
 * NeoForge/Forge ({@code META-INF/neoforge.mods.toml}, {@code META-INF/mods.toml}) server jars.
 */
public final class ModDiscovery {
    private ModDiscovery() {}

    public enum Loader {
        FABRIC,
        NEOFORGE,
        FORGE
    }

    public record ModInfo(
            String id,
            String name,
            String version,
            Loader loader,
            String environment,
            Path jarFile,
            List<String> entrypoints) {}

    private static final Pattern TOML_MOD_ID = Pattern.compile("(?m)^\\s*modId\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern TOML_VERSION = Pattern.compile("(?m)^\\s*version\\s*=\\s*\"([^\"]+)\"");
    private static final Pattern TOML_DISPLAY = Pattern.compile("(?m)^\\s*displayName\\s*=\\s*\"([^\"]+)\"");

    private static volatile Path gameDir = Path.of(".").toAbsolutePath().normalize();
    private static final Map<String, ModInfo> MODS = Collections.synchronizedMap(new LinkedHashMap<>());

    public static Path gameDir() {
        return gameDir;
    }

    public static Collection<ModInfo> all() {
        synchronized (MODS) {
            return List.copyOf(MODS.values());
        }
    }

    public static Optional<ModInfo> find(String id) {
        if (id == null) return Optional.empty();
        return Optional.ofNullable(MODS.get(id.toLowerCase(Locale.ROOT)));
    }

    public static boolean isLoaded(String id) {
        return find(id).isPresent();
    }

    public static void scan(Path serverRoot) {
        if (serverRoot == null) return;
        gameDir = serverRoot.toAbsolutePath().normalize();
        Path modsDir = gameDir.resolve("mods");
        if (!Files.isDirectory(modsDir)) return;
        List<Path> jars;
        try (var stream = Files.list(modsDir)) {
            jars = stream.filter(p -> p.getFileName().toString().endsWith(".jar"))
                    .sorted()
                    .toList();
        } catch (Exception e) {
            Native.log(SoulCore.log_level.WARN, "ModDiscovery: could not list mods/: " + e.getMessage());
            return;
        }
        int discovered = 0;
        for (Path jarPath : jars) {
            try {
                ModInfo info = inspectJar(jarPath);
                if (info == null) continue;
                if ("client".equalsIgnoreCase(info.environment())) {
                    Native.log(
                            SoulCore.log_level.INFO,
                            "ModDiscovery: skipping client-only mod " + info.id() + " (" + jarPath.getFileName() + ")");
                    continue;
                }
                MODS.put(info.id().toLowerCase(Locale.ROOT), info);
                discovered++;
            } catch (Exception e) {
                Native.log(
                        SoulCore.log_level.WARN,
                        "ModDiscovery: failed to inspect " + jarPath.getFileName() + ": " + e.getMessage());
            }
        }
        if (discovered > 0) {
            Native.log(
                    SoulCore.log_level.INFO,
                    "ModDiscovery: registered " + discovered + " server mod descriptor(s) from mods/");
        }
    }

    private static ModInfo inspectJar(Path jarPath) throws Exception {
        try (JarFile jar = new JarFile(jarPath.toFile())) {
            JarEntry fabric = jar.getJarEntry("fabric.mod.json");
            if (fabric != null) {
                try (var reader = new InputStreamReader(jar.getInputStream(fabric), StandardCharsets.UTF_8)) {
                    JsonObject obj = JsonParser.parseReader(reader).getAsJsonObject();
                    String id = stringOr(obj, "id", jarPath.getFileName().toString());
                    String name = stringOr(obj, "name", id);
                    String version = stringOr(obj, "version", "0.0.0");
                    String env = stringOr(obj, "environment", "*");
                    List<String> eps = new ArrayList<>();
                    if (obj.has("entrypoints") && obj.get("entrypoints").isJsonObject()) {
                        JsonObject epObj = obj.getAsJsonObject("entrypoints");
                        collectEntrypoints(epObj, "main", eps);
                        collectEntrypoints(epObj, "server", eps);
                    }
                    return new ModInfo(id, name, version, Loader.FABRIC, env, jarPath, List.copyOf(eps));
                }
            }
            JarEntry neoforge = jar.getJarEntry("META-INF/neoforge.mods.toml");
            JarEntry forge = neoforge != null ? neoforge : jar.getJarEntry("META-INF/mods.toml");
            if (forge != null) {
                String text = new String(jar.getInputStream(forge).readAllBytes(), StandardCharsets.UTF_8);
                String id = matchOr(TOML_MOD_ID, text, jarPath.getFileName().toString());
                String name = matchOr(TOML_DISPLAY, text, id);
                String version = matchOr(TOML_VERSION, text, "0.0.0");
                Loader loader = neoforge != null ? Loader.NEOFORGE : Loader.FORGE;
                return new ModInfo(id, name, version, loader, "*", jarPath, List.of());
            }
        }
        return null;
    }

    private static void collectEntrypoints(JsonObject epObj, String key, List<String> out) {
        if (!epObj.has(key) || !epObj.get(key).isJsonArray()) return;
        for (JsonElement el : epObj.getAsJsonArray(key)) {
            if (el.isJsonPrimitive()) {
                out.add(el.getAsString());
            } else if (el.isJsonObject() && el.getAsJsonObject().has("value")) {
                out.add(el.getAsJsonObject().get("value").getAsString());
            }
        }
    }

    private static String stringOr(JsonObject obj, String key, String fallback) {
        return obj.has(key) && obj.get(key).isJsonPrimitive() ? obj.get(key).getAsString() : fallback;
    }

    private static String matchOr(Pattern pat, String text, String fallback) {
        Matcher m = pat.matcher(text);
        return m.find() ? m.group(1) : fallback;
    }
}
