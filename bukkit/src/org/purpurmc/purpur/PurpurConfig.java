// SPDX-License-Identifier: GPL-3.0-only
package org.purpurmc.purpur;

import java.io.File;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Purpur runtime configuration facade for plugins that probe {@code org.purpurmc.purpur.PurpurConfig}
 * or inspect {@code purpur.yml} settings on Hybrid.
 */
public final class PurpurConfig {
    private PurpurConfig() {}

    public static int version = 40;
    public static String serverModName = "Hybrid";
    public static double laggingThreshold = 19.0D;
    public static boolean useAlternateKeepAlive = false;
    public static boolean tpsCatchup = true;
    public static YamlConfiguration config = loadConfig();

    public static YamlConfiguration loadConfig() {
        File file = new File("purpur.yml");
        YamlConfiguration loaded = file.isFile() ? YamlConfiguration.loadConfiguration(file) : new YamlConfiguration();
        version = loaded.getInt("config-version", version);
        serverModName = loaded.getString("settings.server-mod-name", serverModName);
        laggingThreshold = loaded.getDouble("settings.lagging-threshold", laggingThreshold);
        useAlternateKeepAlive = loaded.getBoolean("settings.use-alternate-keepalive", useAlternateKeepAlive);
        tpsCatchup = loaded.getBoolean("settings.tps-catchup", tpsCatchup);
        config = loaded;
        return loaded;
    }
}
