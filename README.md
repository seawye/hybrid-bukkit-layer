# Hybrid Bukkit Layer

Paper and Spigot plugin compatibility layer for the **Hybrid** Minecraft server (`seawye/hybrid`), running Java 25 inside the native Hybrid server process over `hybrid-abi`.

## Key Fixes Included
- **GrimAC / PacketEvents (`TapConnection`):** exposes an exact `io.netty.channel.Channel` field for reflection.
- **AuthMe 6.0.1 (`PlayerConnectionValidateLoginEvent`):** runs pre-join validation checks before inserting the player into `Bukkit.getOnlinePlayers()`.
- **Startup Netty race (`ProtocolInfo.flow()`):** null-guards `Nms.clientbound()` during early taps.
- **AxGraves / AxAPI (`Layer.scan`):** skips missing dynamic library jars instead of aborting plugin load.
