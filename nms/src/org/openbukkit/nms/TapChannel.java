// SPDX-License-Identifier: Apache-2.0
package org.openbukkit.nms;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.AbstractChannel;
import io.netty.channel.AbstractServerChannel;
import io.netty.channel.ChannelConfig;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandler;
import io.netty.channel.ChannelMetadata;
import io.netty.channel.ChannelOutboundBuffer;
import io.netty.channel.ChannelOutboundHandler;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPipeline;
import io.netty.channel.ChannelPromise;
import io.netty.channel.DefaultChannelConfig;
import io.netty.channel.EventLoop;
import io.netty.handler.flow.FlowControlHandler;
import io.netty.util.ReferenceCountUtil;
import io.papermc.paper.network.ChannelInitializeListenerHolder;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.network.Connection;
import net.minecraft.network.DisconnectionDetails;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.PacketBundleUnpacker;
import net.minecraft.network.PacketDecoder;
import net.minecraft.network.PacketEncoder;
import net.minecraft.network.PacketListener;
import net.minecraft.network.ProtocolInfo;
import net.minecraft.network.SkipPacketDecoderException;
import net.minecraft.network.UnconfiguredPipelineHandler;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.BundlerInfo;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.configuration.ConfigurationProtocols;
import net.minecraft.network.protocol.handshake.ClientIntent;
import net.minecraft.network.protocol.handshake.ClientIntentionPacket;
import net.minecraft.network.protocol.handshake.HandshakeProtocols;
import net.minecraft.network.protocol.login.ClientboundLoginDisconnectPacket;
import net.minecraft.network.protocol.login.LoginProtocols;
import net.minecraft.network.protocol.status.StatusProtocols;
import net.minecraft.server.network.ServerLoginPacketListenerImpl;

/**
 * The channel of one Hybrid connection while a plugin taps the network (PacketEvents and the
 * like): from the handshake on, with Mojang's pipeline (splitter, prepender, encoder, the
 * {@code Connection} as {@code packet_handler}) on its own {@link InlineLoop}. Hybrid's
 * packets pass the plugins' handlers synchronously ({@link #feed}): a serverbound body enters
 * after the splitter and ends in the collector named {@code decoder} (Hybrid has decoded and
 * handles it); a clientbound body enters below the encoder and ends in the collector after the
 * prepender, so it never reaches the head and is not sent twice. What plugins send while a
 * packet is fed (their handlers' answers to it) reaches the head and goes to Hybrid as the
 * player's packet, past the packet listeners. What they send at any other time (from the server
 * thread, a scheduler) Hybrid queues behind the packets queued so far and feeds through the
 * pipeline when it writes it ({@link Deferred}): as on a Netty loop, the handlers see the
 * connection's packets in the order the client gets them.
 *
 * <p>Handlers between {@code decoder} and {@code packet_handler} (serverbound) or between
 * {@code packet_handler} and {@code encoder} (clientbound) work on Mojang's packet objects on
 * Paper (ProtocolLib-style injectors, TAB, chat rewriters). While such a handler is in the
 * pipeline, a fed body is decoded with Mojang's codec and passes them as a packet: a serverbound
 * one from the decoder up to {@code packet_handler}, where what arrives is encoded again for
 * Hybrid; a clientbound one from the tail (as the connection writes it on Paper, past handlers
 * after {@code packet_handler} too) down through the encoder, so the bytes handlers below see what
 * became of it. Without such a handler the bodies pass as bytes only.
 */
final class TapChannel extends AbstractChannel {
    private static final ChannelMetadata METADATA = new ChannelMetadata(false);
    static final String DECODER = "decoder";
    static final String COLLECTOR = "openbukkit_tap";
    static final String DEFERRED = "openbukkit_deferred";
    static final String SENDER = "openbukkit_sender";
    static final String PACKET_HANDLER = "packet_handler";
    /** Right above the encoder: marks the encoding of the fed clientbound packet. */
    static final String ENCODING = "openbukkit_encoding";
    /** Mojang's and the tap's outbound handlers between the encoder and {@code packet_handler}. */
    private static final Set<String> MOJANG_OUTBOUND = Set.of("unbundler", "hackfix", ENCODING, DEFERRED);
    /** Only the warning is per packet id. A later body may be readable. */
    private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();
    /** Sentinel stored in {@link #captured} when the pipeline left {@link #fedBody} unchanged. */
    private static final byte[] UNCHANGED = new byte[0];

    final long id;
    final InlineLoop loop = new InlineLoop();
    final TapConnection connection;
    private final ChannelConfig config = new DefaultChannelConfig(this);
    private final SocketAddress remote;
    private final SocketAddress local;
    volatile UUID player;
    private ProtocolInfo<?> playServerbound;
    /** The connection's state ({@link Taps#HANDSHAKE} ... {@link Taps#PLAY}), as the last packet had it. */
    volatile int state = Taps.HANDSHAKE;
    /** The protocol version of the client's handshake; -1 before it (a connection tapped late). */
    volatile int clientProtocol = -1;
    /** The profile of the login, once the server accepted it. */
    volatile com.mojang.authlib.GameProfile profile;
    /** Mojang's login listener of the connection while the client logs in, as on Paper. */
    private ServerLoginPacketListenerImpl login;
    /** A plugin gave the login its profile and Hybrid has it. */
    private boolean loginGiven;
    /** Paper's connection object while plugins configure the connection ({@link Configuration}). */
    volatile ConfigurationConnection configuration;

    volatile long lastPacket = System.nanoTime();
    /** Held while the state changes and while {@link Taps} asks whether the connection is open. */
    final Object stateLock = new Object();
    /**
     * From the end of the configuration ({@link Configuration#finish}) until a clientbound play
     * packet passes the handlers: a handler may hold the play packets until the player joined
     * (PacketEvents does on Paper) and write them later, outside a fed packet. They wait in
     * {@link #early} and go right before the next clientbound packet, in their place: sent at
     * once they would queue behind Hybrid's packets written since (the client would get the
     * world before its login).
     */
    volatile boolean gate;
    /** Frames written outside a fed packet while {@link #gate} is up (on the loop only). */
    private final ArrayList<byte[]> early = new ArrayList<>();
    /** Tapped from play on, not from its handshake ({@code Taps.late}). */
    volatile boolean late;
    /** Closed by Hybrid (the player left, the tap stopped): no kick back. */
    volatile boolean quiet;

    private volatile boolean open = true;
    private Object fed;
    private byte[] fedBody;
    private boolean fedServerbound;
    /** The fed serverbound body goes up to {@code packet_handler} as a packet object. */
    private boolean objects;
    /** The packet object of the fed body, once it is one. */
    private Packet<?> fedPacket;
    /** The fed clientbound packet reached the encoder: the next frame at the collector is what became of it. */
    private boolean encoding;
    /** Packets the handlers passed on before the fed serverbound packet itself (a translator's). */
    private boolean extraBefore;
    /**
     * Serverbound packets went to Hybrid's queue (a translator's own tick task, its answers
     * while a clientbound packet passed, a handler's replacement of a fed packet): Hybrid may
     * not have taken them yet, so the next fed packet goes behind them.
     */
    private boolean queued;

    private byte[] captured;
    /** While a clientbound packet is fed: where the frames plugins send meanwhile go. */
    private Taps.Around around;

    TapChannel(Server parent, long id, String address) {
        super(parent);
        this.id = id;
        this.remote = address(address);
        this.local = parent.localAddress0();
        this.connection = new TapConnection(this);
    }

    /** Forces the next packet to re-scan the Netty pipeline (e.g. after join or state change). */
    void invalidatePipelineCache() {
        cachedPipelineAt = 0;
    }

    /**
     * The connection is in {@code state} now: packets plugins send through Mojang's encoder are
     * encoded for it (configuration or play).
     */
    void enter(int state) {
        if (this.state == state) {
            return;
        }
        this.state = state;
        if (state == Taps.LOGIN) {
            loop.call(() -> {
                login();
                return null;
            });
        }
        loop.call(() -> {
            if (state == Taps.PLAY) {
                playServerbound = Nms.bindServerbound(this);
            }
            decoder();
            if (state == Taps.CONFIGURATION || state == Taps.PLAY) {
                encoder();
            }
            return null;
        });
    }

    /** The collector at {@code decoder} as Mojang's decoder of the connection's new state. */
    private void decoder() {
        ProtocolInfo<?> info = protocol(true);
        if (info != null && pipeline().get(DECODER) instanceof Inbound) {
            pipeline().replace(DECODER, DECODER, new Inbound(info));
            invalidatePipelineCache();
        }
    }

    /**
     * Mojang's login listener as the connection's listener while the client logs in, as on
     * Paper: a plugin may give the login its profile there ({@code startClientVerification},
     * Floodgate for Bedrock players), which Hybrid then takes ({@link #loginGiven}).
     */
    private void login() {
        ServerLoginPacketListenerImpl l = Fields.allocate(ServerLoginPacketListenerImpl.class);
        Fields.set(l, ServerLoginPacketListenerImpl.class, "server", Nms.server());
        Fields.set(l, ServerLoginPacketListenerImpl.class, "connection", connection);
        Fields.set(connection, Connection.class, "packetListener", l);
        login = l;
    }

    /**
     * Whether a plugin's handler gave the login its profile while it took the client's hello:
     * Hybrid's login then uses that profile (no Mojang authentication), and the hello goes
     * on to Hybrid.
     */
    private boolean loginGiven(byte[] body) {
        if (state != Taps.LOGIN || login == null || loginGiven || Taps.packetId(body) != 0) {
            return false;
        }
        if (!(givenProfile(login) instanceof com.mojang.authlib.GameProfile p)) {
            return false;
        }
        com.google.gson.JsonArray properties = new com.google.gson.JsonArray();
        for (com.mojang.authlib.properties.Property property : p.properties().values()) {
            com.google.gson.JsonObject o = new com.google.gson.JsonObject();
            o.addProperty("name", property.name());
            o.addProperty("value", property.value());
            if (property.signature() != null) {
                o.addProperty("signature", property.signature());
            }
            properties.add(o);
        }
        loginGiven = Nms.host().loginProfile(id, p.id(), p.name(), properties.isEmpty() ? "" : properties.toString());
        if (!loginGiven) {
            Nms.host()
                    .log(
                            NmsHost.WARN,
                            "A plugin gave the login of " + p.name()
                                    + " its profile, but the server does not take it (proxy forwarding, or a server"
                                    + " too old)");
        }
        return loginGiven;
    }

    /** The profile a plugin gave the login ({@code startClientVerification}), or null. */
    static Object givenProfile(ServerLoginPacketListenerImpl login) {
        return Fields.get(login, ServerLoginPacketListenerImpl.class, "resolvedUserProfile");
    }

    /** Ends a login a plugin disconnected (Floodgate's kick) with Mojang's login disconnect. */
    private void loginDisconnect(net.minecraft.network.chat.Component reason) {
        ByteBuf buf = Unpooled.buffer();
        try {
            LoginProtocols.CLIENTBOUND.codec().encode(buf, new ClientboundLoginDisconnectPacket(reason));
            byte[] body = new byte[buf.readableBytes()];
            buf.readBytes(body);
            Nms.host().sendConnection(id, body);
        } finally {
            buf.release();
        }
    }

    /**
     * Mojang's encoder (and bundle unpacker) for the connection's state. Mojang's encoder and
     * unpacker give way to {@code outbound_config} after a packet that ends a state
     * (finish_configuration) until the server names the next protocol; Hybrid keeps the
     * state, so they come back at once.
     */
    private void encoder() {
        if (state != Taps.CONFIGURATION && state != Taps.PLAY) {
            return;
        }
        ChannelPipeline p = pipeline();
        String name =
                p.get("encoder") != null ? "encoder" : p.get("outbound_config") != null ? "outbound_config" : null;
        if (name == null) {
            return;
        }
        ProtocolInfo<?> info = state == Taps.PLAY ? Nms.clientbound() : ConfigurationProtocols.CLIENTBOUND;
        p.replace(name, "encoder", new PacketEncoder<>(info));
        BundlerInfo bundler = info.bundlerInfo();
        if (p.get("unbundler") != null) {
            p.remove("unbundler");
        }
        if (bundler != null) {
            p.addAfter(p.get(ENCODING) != null ? ENCODING : "encoder", "unbundler", new PacketBundleUnpacker(bundler));
        }
        invalidatePipelineCache();
    }

    /** Ensures {@code unbundler} sits after {@link #ENCODING} (closer to tail) as in Paper's pipeline. */
    void ensureEncoderOrder(ProtocolInfo<?> outbound) {
        ChannelPipeline p = pipeline();
        if (p.get("unbundler") == null || p.get(ENCODING) == null) {
            return;
        }
        java.util.List<String> names = p.names();
        int encIdx = names.indexOf(ENCODING);
        int unbIdx = names.indexOf("unbundler");
        if (encIdx >= 0 && unbIdx > encIdx) {
            return;
        }
        BundlerInfo bundler = outbound == null ? null : outbound.bundlerInfo();
        p.remove("unbundler");
        if (bundler != null) {
            // PacketBundleUnpacker is not @Sharable, so Netty forbids re-adding the removed instance.
            p.addAfter(ENCODING, "unbundler", new PacketBundleUnpacker(bundler));
        }
        invalidatePipelineCache();
    }

    /** The pipeline as Mojang's server builds it, with the collectors in place of the decoding. */
    void configure() {
        ChannelPipeline pipeline = pipeline();
        Connection.configureSerialization(pipeline, PacketFlow.SERVERBOUND, false, null);
        // Hybrid feeds whole frames: no read demand to wait for.
        pipeline.remove(FlowControlHandler.class);
        pipeline.replace(DECODER, DECODER, new Inbound(protocol(true)));
        // Before prepender so plugin outbound handlers added after prepender or before encoder run before capture.
        pipeline.addBefore("prepender", COLLECTOR, new Outbound());
        // Until the protocol is set the encoder is Mojang's outbound_config, replaced in place later.
        pipeline.addAfter(pipeline.get("encoder") != null ? "encoder" : "outbound_config", ENCODING, new Encoding());
        connection.configurePacketHandler(pipeline);
        pipeline.addLast(DEFERRED, new Deferred());
        pipeline.addFirst(SENDER, new Sender());
        // As Paper's channel initializer ends: ViaVersion adds its handlers here.
        ChannelInitializeListenerHolder.callListeners(this);
        invalidatePipelineCache();
    }

    /**
     * One of Hybrid's packet bodies through the plugins' handlers, on the calling thread.
     *
     * @return null when they left it as it is, {@link Taps#CANCEL} when they dropped it, else
     *     the body they made of it
     */
    byte[] feed(boolean serverbound, byte[] body, Taps.Around around) {
        return loop.call(() -> {
            lastPacket = System.nanoTime();
            if (!isActive()) {
                return null;
            }
            if (!serverbound && !early.isEmpty()) {
                sendEarly(around);
            }
            boolean packets = objectHandlers(serverbound);
            Packet<?> packet = packets && !serverbound ? decode(false, body) : null;
            ChannelHandlerContext start = pipeline().context(serverbound ? "splitter" : "encoder");
            if (start == null && !serverbound) {
                start = pipeline().context("outbound_config");
            }
            if (start == null) {
                return null;
            }
            boolean behind = serverbound && queued;
            if (serverbound) {
                queued = false;
            }
            fedBody = body;
            fedServerbound = serverbound;
            objects = serverbound && packets;
            fedPacket = packet;
            encoding = false;
            extraBefore = false;
            captured = null;
            this.around = around;
            try {
                if (serverbound) {
                    ByteBuf buf = Unpooled.buffer(body.length).writeBytes(body);
                    fed = buf;
                    start.fireChannelRead(buf);
                } else if (packet != null) {
                    fed = packet;
                    // From the tail, as Connection.send writes on Paper: through the channel the
                    // connection holds, which a plugin may have wrapped (ProtocolLib's proxy calls
                    // its outbound packet listeners there, then writes to this channel).
                    Object held = Fields.get(connection, Connection.class, "channel");
                    if (held instanceof io.netty.channel.Channel proxy && held != this) {
                        proxy.write(packet, newPromise());
                    } else {
                        pipeline().write(packet, newPromise());
                    }
                    if (pipeline().get("outbound_config") != null) {
                        encoder();
                    }
                } else {
                    ByteBuf buf = Unpooled.buffer(body.length).writeBytes(body);
                    fed = buf;
                    start.write(buf, newPromise());
                }
                byte[] out = captured;
                // A handler that drops a packet may also pass it on emptied (PacketEvents does
                // for serverbound ones); Mojang's decoder skips empty frames, so it is dropped.
                if (out == null || (out != UNCHANGED && out.length == 0)) {
                    return serverbound && loginGiven(body) ? null : Taps.CANCEL;
                }
                if (!serverbound) {
                    gate = false;
                }
                if ((extraBefore || behind) && Nms.host().receiveConnection(id, out == UNCHANGED ? body : out)) {
                    // Behind the packets that came before it (ViaBackwards ends the client's
                    // previous tick before a movement, or from its tick task).
                    return Taps.CANCEL;
                }
                if (out == UNCHANGED) {
                    return null;
                }
                return Arrays.equals(out, body) ? null : out;
            } finally {
                fed = null;
                fedBody = null;
                objects = false;
                fedPacket = null;
                encoding = false;
                captured = null;
                this.around = null;
            }
        });
    }

    /**
     * Zero-allocation cached pipeline inspection during PLAY: Netty's {@code pipeline().iterator()}
     * allocates a fresh {@code LinkedHashMap} on every call. In pre-PLAY states (few packets) we
     * always re-scan so plugin injectors are detected immediately; in PLAY we cache for 250 ms
     * and invalidate explicitly on pipeline/state changes.
     */
    private static final long PIPELINE_CACHE_NANOS = 250_000_000L;
    private volatile long cachedPipelineAt;
    private int cachedPipelineState = Integer.MIN_VALUE;
    private boolean cachedServerboundObjectHandlers;
    private boolean cachedClientboundObjectHandlers;
    private boolean cachedHasPrepender;

    private void refreshPipelineCache() {
        int st = state;
        long now = lastPacket;
        if (st != Taps.PLAY
                || st != cachedPipelineState
                || cachedPipelineAt == 0
                || now - cachedPipelineAt >= PIPELINE_CACHE_NANOS) {
            boolean sb = false;
            boolean cb = false;
            boolean prep = false;
            boolean afterDecoder = false;
            boolean afterEncoder = false;
            boolean beforePacketHandler = true;
            for (Map.Entry<String, ChannelHandler> e : pipeline()) {
                String name = e.getKey();
                ChannelHandler handler = e.getValue();
                if (name.equals("prepender")) {
                    prep = true;
                }
                if (name.equals(PACKET_HANDLER)) {
                    beforePacketHandler = false;
                }
                if (name.equals(DECODER)) {
                    afterDecoder = true;
                } else if (afterDecoder && beforePacketHandler && handler instanceof ChannelInboundHandler) {
                    sb = true;
                }
                if (name.equals("encoder")) {
                    afterEncoder = true;
                } else if (afterEncoder
                        && handler instanceof ChannelOutboundHandler
                        && !MOJANG_OUTBOUND.contains(name)) {
                    cb = true;
                }
            }
            cachedServerboundObjectHandlers = sb;
            cachedClientboundObjectHandlers = (st == Taps.CONFIGURATION || st == Taps.PLAY) && cb;
            cachedHasPrepender = prep;
            cachedPipelineState = st;
            cachedPipelineAt = now == 0 ? 1L : now;
        }
    }

    /**
     * Whether a plugin's handler works on packet objects in this direction: an inbound handler
     * between {@code decoder} and {@code packet_handler}, or an outbound one (not Mojang's) above
     * {@code encoder}.
     */
    private boolean objectHandlers(boolean serverbound) {
        if (!serverbound && state != Taps.CONFIGURATION && state != Taps.PLAY) {
            // The encoder only writes configuration and play packets.
            return false;
        }
        refreshPipelineCache();
        return serverbound ? cachedServerboundObjectHandlers : cachedClientboundObjectHandlers;
    }

    /** Mojang's codec of the connection's state in one direction; null where the tap has none. */
    private ProtocolInfo<?> protocol(boolean serverbound) {
        return switch (state) {
            case Taps.HANDSHAKE -> serverbound ? HandshakeProtocols.SERVERBOUND : null;
            case Taps.STATUS -> serverbound ? StatusProtocols.SERVERBOUND : null;
            case Taps.LOGIN -> serverbound ? LoginProtocols.SERVERBOUND : null;
            case Taps.CONFIGURATION ->
                serverbound ? ConfigurationProtocols.SERVERBOUND : ConfigurationProtocols.CLIENTBOUND;
            case Taps.PLAY -> serverbound ? playServerbound : Nms.clientbound();
            default -> null;
        };
    }

    /** A body as Mojang's packet; null when the codec cannot read it whole (it passes as bytes). */
    private Packet<?> decode(boolean serverbound, byte[] body) {
        ProtocolInfo<?> info = protocol(serverbound);
        if (info == null || body.length == 0) {
            return null;
        }
        ByteBuf buf = Unpooled.wrappedBuffer(body);
        String why = "bytes left over";
        try {
            Packet<?> packet =
                    state == Taps.HANDSHAKE ? handshake(buf) : info.codec().decode(buf);
            if (!buf.isReadable()) {
                return packet;
            }
            why = "bytes left over (" + buf.readableBytes() + " of " + body.length + " remaining)";
        } catch (SkipPacketDecoderException e) {
            return null;
        } catch (RuntimeException e) {
            why = describeCause(e);
        } finally {
            buf.release();
        }
        if (state == Taps.LOGIN && clientProtocol != -1 && clientProtocol != SharedConstants.getProtocolVersion()) {
            // A client of an older version that Hybrid translates logs in in its own form:
            // what this version's codec cannot read (the RSA key answer before 26.4) passes as
            // bytes without a warning.
            return null;
        }
        int id = Taps.packetId(body);
        String key =
                state + (serverbound ? "/serverbound/" : "/clientbound/") + (id >= 0 && id <= 255 ? id : "unknown");
        if (WARNED.add(key)) {
            Nms.host()
                    .log(
                            NmsHost.WARN,
                            "Plugin handlers that work on packet objects do not see packet " + key
                                    + " (state=" + stateName(state)
                                    + ", direction=" + (serverbound ? "serverbound" : "clientbound")
                                    + ", id=" + id
                                    + ", readableBytes=" + body.length
                                    + ", hex=" + hexPrefix(body, 32)
                                    + "), Mojang's codec cannot read it: " + why);
        }
        return null;
    }

    private static String stateName(int state) {
        return switch (state) {
            case Taps.HANDSHAKE -> "HANDSHAKE";
            case Taps.STATUS -> "STATUS";
            case Taps.LOGIN -> "LOGIN";
            case Taps.CONFIGURATION -> "CONFIGURATION";
            case Taps.PLAY -> "PLAY";
            default -> "UNKNOWN(" + state + ")";
        };
    }

    private static String describeCause(Throwable t) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (depth > 0) {
                sb.append(" <- ");
            }
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.isEmpty()) {
                sb.append(": ").append(msg);
            }
            Throwable next = cur.getCause();
            if (next == cur) {
                break;
            }
            cur = next;
            depth++;
        }
        return sb.toString();
    }

    private static String hexPrefix(byte[] bytes, int max) {
        int n = Math.min(bytes.length, max);
        StringBuilder sb = new StringBuilder(n * 2 + (bytes.length > max ? 3 : 0));
        for (int i = 0; i < n; i++) {
            int b = bytes[i] & 0xFF;
            sb.append(Character.forDigit(b >>> 4, 16));
            sb.append(Character.forDigit(b & 0x0F, 16));
        }
        if (bytes.length > max) {
            sb.append("...");
        }
        return sb.toString();
    }

    /**
     * The handshake read as Paper reads it: the host name may be longer than Mojang's 255
     * characters (a proxy's or Floodgate's data in it).
     */
    private static ClientIntentionPacket handshake(ByteBuf buf) {
        FriendlyByteBuf b = new FriendlyByteBuf(buf);
        if (b.readVarInt() != 0) {
            throw new IllegalArgumentException("not a handshake");
        }
        int protocol = b.readVarInt();
        String host = b.readUtf(Short.MAX_VALUE);
        int port = b.readUnsignedShort();
        int intent = b.readVarInt();
        return new ClientIntentionPacket(
                protocol,
                host,
                port,
                switch (intent) {
                    case 1 -> ClientIntent.STATUS;
                    case 2 -> ClientIntent.LOGIN;
                    case 3 -> ClientIntent.TRANSFER;
                    default -> throw new IllegalArgumentException("unknown intent " + intent);
                });
    }

    /** A serverbound packet as Hybrid's body; null when Mojang's codec cannot write it. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private byte[] encode(Packet<?> packet) {
        ProtocolInfo<?> info = protocol(true);
        if (info == null) {
            return null;
        }
        ByteBuf buf = Unpooled.buffer();
        try {
            ((StreamCodec) info.codec()).encode(buf, packet);
            byte[] out = new byte[buf.readableBytes()];
            buf.readBytes(out);
            return out;
        } catch (RuntimeException e) {
            Nms.host()
                    .log(
                            NmsHost.WARN,
                            "A plugin's serverbound packet " + packet.getClass().getSimpleName()
                                    + " cannot be encoded, it is dropped: " + e);
            return null;
        } finally {
            buf.release();
        }
    }

    /**
     * A serverbound packet object reached {@code packet_handler}: the fed one (or what a handler
     * made of it in place) is Hybrid's body now; any other goes to Hybrid after it.
     */
    void arrived(Packet<?> packet) {
        if (fed != null && fedServerbound && fedPacket == packet && captured == null) {
            byte[] out = encode(packet);
            captured = out != null ? out : new byte[0];
            return;
        }
        byte[] body = encode(packet);
        if (body != null && body.length > 0 && Nms.host().receiveConnection(id, body)) {
            if (packet instanceof ClientIntentionPacket intention && state == Taps.HANDSHAKE) {
                // A handshake a plugin held (Floodgate reads its data first): the client's next
                // packets are login (or status) packets already.
                enter(intention.intention() == ClientIntent.STATUS ? Taps.STATUS : Taps.LOGIN);
            }
            queued = true;
            if (fed != null && fedServerbound && captured == null) {
                extraBefore = true;
            }
        }
    }

    /** The frames held since the configuration ended, right before the clientbound packet being fed. */
    private void sendEarly(Taps.Around before) {
        UUID p = player;
        EntityIds.check();
        for (byte[] body : early) {
            if (before != null && before.insert(false, body)) {
                continue;
            }
            if (p != null) {
                Nms.host().sendPacket(p, body, true);
            }
        }
        early.clear();
    }

    /**
     * Takes the fed packet when it arrives at a collector; false for any other message. A handler
     * that translates packets (ViaVersion's decoder and encoder) releases the fed buffer and
     * passes a new one on: the first buffer that arrives after that is what became of it.
     */
    private boolean capture(Object msg, boolean serverbound) {
        if (!serverbound && encoding && msg instanceof ByteBuf frame && captured == null) {
            encoding = false;
            captured = captureOutboundBytes(frame);
            ReferenceCountUtil.release(frame);
            return true;
        }
        if (!(msg instanceof ByteBuf buf)
                || !(fed instanceof ByteBuf original)
                || captured != null
                || serverbound != fedServerbound
                || (msg != original && original.refCnt() != 0)) {
            return false;
        }
        if (serverbound) {
            captured = captureSlice(buf, buf.readerIndex(), buf.readableBytes());
        } else {
            captured = captureOutboundBytes(buf);
        }
        ReferenceCountUtil.release(buf);
        return true;
    }

    private byte[] captureSlice(ByteBuf frame, int index, int length) {
        byte[] orig = fedBody;
        if (orig != null && length == orig.length && frame.hasArray()) {
            int off = frame.arrayOffset() + index;
            if (Arrays.equals(frame.array(), off, off + length, orig, 0, length)) {
                return UNCHANGED;
            }
        }
        byte[] out = new byte[length];
        frame.getBytes(index, out);
        return out;
    }

    private byte[] captureOutboundBytes(ByteBuf frame) {
        refreshPipelineCache();
        if (cachedHasPrepender) {
            int idx = frame.readerIndex();
            int end = frame.writerIndex();
            int length = 0;
            int shift = 0;
            while (idx < end && shift < 21) {
                byte b = frame.getByte(idx++);
                length |= (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    if (length >= 0 && idx + length == end) {
                        return captureSlice(frame, idx, length);
                    }
                    break;
                }
                shift += 7;
            }
        }
        return captureSlice(frame, frame.readerIndex(), frame.readableBytes());
    }

    /**
     * Where serverbound packets end: Hybrid decodes and handles them. It is Mojang's decoder
     * of the connection's state as far as plugins look ({@link #decoder}): ProtocolLib finds the
     * inbound protocol in the {@code PacketDecoder} of the pipeline and passes the packets of a
     * protocol it does not know to the server unseen, so its listeners could not cancel them.
     */
    private final class Inbound extends PacketDecoder<PacketListener> implements ChannelOutboundHandler {
        @SuppressWarnings("unchecked")
        Inbound(ProtocolInfo<?> info) {
            super((ProtocolInfo<PacketListener>) info);
        }

        @Override
        protected void decode(ChannelHandlerContext ctx, ByteBuf in, java.util.List<Object> out) {
            // Never called: channelRead takes every message.
        }

        @Override
        public void channelReadComplete(ChannelHandlerContext ctx) {
            ctx.fireChannelReadComplete();
        }

        @Override
        public void channelInactive(ChannelHandlerContext ctx) {
            ctx.fireChannelInactive();
        }

        @Override
        public void bind(ChannelHandlerContext ctx, SocketAddress address, ChannelPromise promise) {
            ctx.bind(address, promise);
        }

        @Override
        public void connect(
                ChannelHandlerContext ctx, SocketAddress remote, SocketAddress local, ChannelPromise promise) {
            ctx.connect(remote, local, promise);
        }

        @Override
        public void disconnect(ChannelHandlerContext ctx, ChannelPromise promise) {
            ctx.disconnect(promise);
        }

        @Override
        public void close(ChannelHandlerContext ctx, ChannelPromise promise) {
            ctx.close(promise);
        }

        @Override
        public void deregister(ChannelHandlerContext ctx, ChannelPromise promise) {
            ctx.deregister(promise);
        }

        @Override
        public void read(ChannelHandlerContext ctx) {
            ctx.read();
        }

        @Override
        public void flush(ChannelHandlerContext ctx) {
            ctx.flush();
        }

        @Override
        public void channelRead(ChannelHandlerContext ctx, Object msg) {
            if (capture(msg, true)) {
                byte[] bytes = captured == UNCHANGED ? fedBody : captured;
                Packet<?> packet = objects ? TapChannel.this.decode(true, bytes) : null;
                if (packet != null) {
                    // The handlers above work on packet objects: what reaches packet_handler counts.
                    captured = null;
                    fedPacket = packet;
                    ctx.fireChannelRead(packet);
                }
            } else {
                if (msg instanceof ByteBuf buf) {
                    // More than the fed packet (a translator's extra packets, its answers in the
                    // client's place while a clientbound packet passes, a plugin's own): Hybrid
                    // handles them after it.
                    if (buf.isReadable()) {
                        byte[] body = new byte[buf.readableBytes()];
                        buf.getBytes(buf.readerIndex(), body);
                        Packet<?> packet = objectHandlers(true) ? TapChannel.this.decode(true, body) : null;
                        if (packet != null) {
                            // Up through the handlers that work on packet objects first.
                            ctx.fireChannelRead(packet);
                            if (loginGiven(body)) {
                                Nms.host().receiveConnection(id, body);
                            }
                        } else if (Nms.host().receiveConnection(id, body)) {
                            // Hybrid may not have taken it when the next fed packet comes
                            // back (PacketEvents' replacement of a dropped movement): that one
                            // goes behind it.
                            queued = true;
                            if (fed != null && fedServerbound && captured == null) {
                                extraBefore = true;
                            }
                        }
                    }
                    ReferenceCountUtil.release(msg);
                } else {
                    ctx.fireChannelRead(msg);
                }
            }
        }

        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof UnconfiguredPipelineHandler.InboundConfigurationTask) {
                // Hybrid keeps the protocol state; there is no Mojang decoder to swap.
                promise.setSuccess();
            } else {
                ctx.write(msg, promise);
            }
        }
    }

    /**
     * Where a packet a plugin writes to the channel starts. Outside a fed packet its body goes
     * to Hybrid with the packet listeners: the tap feeds it through the handlers when the
     * connection writes it, after the packets queued before it. Passing the handlers at once
     * would show it to them before those packets while the client gets it after them (an
     * anti-cheat's transaction would count as sent before a teleport it follows).
     */
    private final class Deferred extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            UUID p = player;
            if (fed == null && p != null && state == Taps.PLAY && msg instanceof ByteBuf buf) {
                byte[] body = new byte[buf.readableBytes()];
                buf.getBytes(buf.readerIndex(), body);
                ReferenceCountUtil.release(buf);
                if (body.length > 0) {
                    EntityIds.check();
                    Nms.host().sendPacket(p, body, false);
                }
                promise.trySuccess();
                return;
            }
            ctx.write(msg, promise);
        }
    }

    /**
     * Right above the encoder: when the fed clientbound packet (or the packet object a handler
     * changed in place) is encoded, the frame that arrives at the collector next is what became
     * of it. A packet a handler wrote in its place or next to it goes around it, in order.
     */
    private final class Encoding extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg == fedPacket && fedPacket != null && !fedServerbound) {
                encoding = true;
            }
            ctx.write(msg, promise);
        }
    }

    /**
     * Next to the head: a frame a plugin sends goes to Hybrid when it is written, not when the
     * channel is flushed (a handler that writes without a flush while a clientbound packet is fed
     * still gets its frame around that packet).
     */
    private final class Sender extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (msg instanceof ByteBuf frame) {
                try {
                    if (frame.isReadable()) {
                        send(frame);
                    }
                } finally {
                    ReferenceCountUtil.release(frame);
                }
                promise.trySuccess();
            } else {
                ctx.write(msg, promise);
            }
        }
    }

    /** Where Hybrid's clientbound packets end after the plugins' handlers. */
    private final class Outbound extends ChannelOutboundHandlerAdapter {
        @Override
        public void write(ChannelHandlerContext ctx, Object msg, ChannelPromise promise) {
            if (capture(msg, false)) {
                promise.trySuccess();
            } else {
                ctx.write(msg, promise);
            }
        }
    }

    /** The connection of a tapped channel; a player mirror takes it over at join. */
    static final class TapConnection extends Connection {
        /** Exact {@code io.netty.channel.Channel}-typed field for PacketEvents/GrimAC reflection. */
        @SuppressWarnings("unused")
        private final io.netty.channel.Channel nettyChannel;
        private final TapChannel channel;

        TapConnection(TapChannel channel) {
            super(PacketFlow.SERVERBOUND);
            this.nettyChannel = channel;
            this.channel = channel;
        }

        @Override
        protected void channelRead0(ChannelHandlerContext ctx, Packet<?> packet) {
            // Hybrid handles the packets: what plugins' handlers passed on goes back to it.
            channel.arrived(packet);
        }

        @Override
        public void disconnect(DisconnectionDetails details) {
            UUID p = channel.player;
            if (p != null && !channel.quiet) {
                channel.quiet = true;
                Nms.host().kick(p, Values.toJson(details.reason()));
            } else if (p == null && channel.state == Taps.LOGIN && !channel.quiet) {
                channel.quiet = true;
                channel.loginDisconnect(details.reason());
            }
        }
    }

    @Override
    protected void doWrite(ChannelOutboundBuffer in) {
        for (Object msg = in.current(); msg != null; msg = in.current()) {
            if (msg instanceof ByteBuf frame && frame.isReadable()) {
                send(frame);
            }
            in.remove();
        }
    }

    /** A frame a plugin sent ({@code VarInt} length, packet id, fields) to Hybrid without its length. */
    private void send(ByteBuf frame) {
        int i = frame.readerIndex();
        while (i < frame.writerIndex() && (frame.getByte(i) & 0x80) != 0) {
            i++;
        }
        i++;
        if (i >= frame.writerIndex()) {
            return;
        }
        byte[] body = new byte[frame.writerIndex() - i];
        frame.getBytes(i, body);
        UUID p = player;
        if (p == null || state != Taps.PLAY) {
            // Before the player is in play (a translator answering in the server's place, a
            // configuration task): to the connection, after the packet that passes.
            Nms.host().sendConnection(id, body);
            return;
        }
        if (gate && fed == null) {
            early.add(body);
            return;
        }
        EntityIds.check();
        // Sent while a clientbound packet passes (an anti-cheat's transaction around an entity
        // move): right before it if it has not reached the collector yet, else right after.
        Taps.Around a = around;
        if (a != null && a.insert(captured != null, body)) {
            return;
        }
        Nms.host().sendPacket(p, body, true);
    }

    private static SocketAddress address(String text) {
        if (text != null) {
            int colon = text.lastIndexOf(':');
            if (colon > 0) {
                String host = text.substring(0, colon);
                if (host.startsWith("[") && host.endsWith("]")) {
                    host = host.substring(1, host.length() - 1);
                }
                try {
                    return new InetSocketAddress(
                            InetAddress.ofLiteral(host), Integer.parseInt(text.substring(colon + 1)));
                } catch (IllegalArgumentException e) {
                    // a virtual connection's own text
                }
            }
        }
        return new InetSocketAddress(InetAddress.ofLiteral("0.0.0.0"), 0);
    }

    @Override
    protected AbstractUnsafe newUnsafe() {
        return new AbstractUnsafe() {
            @Override
            public void connect(SocketAddress remoteAddress, SocketAddress localAddress, ChannelPromise promise) {
                promise.setFailure(new UnsupportedOperationException("a server connection is connected already"));
            }
        };
    }

    @Override
    protected boolean isCompatible(EventLoop eventLoop) {
        return eventLoop == loop;
    }

    @Override
    protected SocketAddress localAddress0() {
        return local;
    }

    @Override
    protected SocketAddress remoteAddress0() {
        return remote;
    }

    @Override
    protected void doBind(SocketAddress localAddress) {}

    @Override
    protected void doDisconnect() {
        open = false;
    }

    @Override
    protected void doClose() {
        open = false;
    }

    @Override
    protected void doBeginRead() {}

    @Override
    public ChannelConfig config() {
        return config;
    }

    @Override
    public boolean isOpen() {
        return open;
    }

    @Override
    public boolean isActive() {
        return open && isRegistered();
    }

    @Override
    public ChannelMetadata metadata() {
        return METADATA;
    }

    /**
     * The shadow server's listening channel ({@code ServerConnectionListener.channels}): plugins
     * add their handlers to it, and every new Hybrid connection arrives on it as a child
     * channel ({@code channelRead}), as on a Netty server.
     */
    static final class Server extends AbstractServerChannel {
        final InlineLoop loop = new InlineLoop();
        private final ChannelConfig config = new DefaultChannelConfig(this);
        private final SocketAddress local;
        private volatile boolean open = true;

        Server() {
            this.local = new InetSocketAddress(InetAddress.ofLiteral("0.0.0.0"), 0);
        }

        @Override
        protected boolean isCompatible(EventLoop eventLoop) {
            return eventLoop == loop;
        }

        @Override
        protected SocketAddress localAddress0() {
            return local;
        }

        @Override
        protected void doBind(SocketAddress localAddress) {}

        @Override
        protected void doClose() {
            open = false;
        }

        @Override
        protected void doBeginRead() {}

        @Override
        public ChannelConfig config() {
            return config;
        }

        @Override
        public boolean isOpen() {
            return open;
        }

        @Override
        public boolean isActive() {
            return open && isRegistered();
        }
    }
}
