package faygolover.flnettweaks;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.resources.ResourceLocation;
import org.slf4j.Logger;

import java.util.concurrent.atomic.AtomicLong;
import java.util.zip.Deflater;

/**
 * Перепаковка блоков в пакете чанка (замер 19.12 на чанках S5: сжатый чанк −21%; Zstd и словарь не помогали —
 * {@code Pack Audit/2026-12-19-bandwidthoptimizer-razbor.md}).
 * <p>
 * Ваниль пишет индексы палитры блоков секции плотно, по 4–8 бит в {@code long}; zlib в таком потоке повторов почти не видит.
 * Сервер раскладывает их по байту на блок и шлёт пакет как {@code flnettweaks:chunk}; клиент в PacketDecoder собирает
 * из него ровно те же байты, что прислал бы ванильный сервер, и отдаёт игре обычный ClientboundLevelChunkWithLightPacket.
 * Включается, только если клиент сообщил {@code flcp1} в первом пакете подключения (рядом с NetPrefs и кешем рецептов).
 * Сервер каждый пакет собирает обратно сам и сверяет с исходным: не сошлось — уходит ванильный пакет.
 * <p>
 * Формат тела (версия 1): {@code [1][x,z: 8 байт][карты высот NBT как есть][varint длина][секции][остаток как есть]}.
 * Секция: {@code short число блоков}; блоки: {@code byte бит}, при 1..8 — палитра и {@code byte 1 + 4096 байт индексов}
 * или {@code byte 0 + varint n + long[n]}; иначе как в ванилле; биомы — как в ванилле.
 */
public final class ChunkRepack {
    private ChunkRepack() {}

    private static final Logger LOG = LogUtils.getLogger();
    public static final ResourceLocation CHANNEL = new ResourceLocation(FlnTweaks.MODID, "chunk");
    static final String TAG = "flcp1";
    private static final AttributeKey<Boolean> ON = AttributeKey.valueOf("flnettweaks:chunk_repack");
    /** Ванильный предел ClientboundCustomPayloadPacket у клиента — 1 МиБ; с запасом на имя канала. */
    private static final int MAX_BODY = 1_000_000;

    // ---------- статистика (сервер): раз в 10 минут строка в лог ----------
    private static final AtomicLong CHUNKS = new AtomicLong(), FALLBACK = new AtomicLong(),
            SAMPLES = new AtomicLong(), Z_BEFORE = new AtomicLong(), Z_AFTER = new AtomicLong();
    private static volatile long lastReport = System.currentTimeMillis();
    private static volatile boolean mismatchLogged;

    // ---------- договор ----------

    public static boolean parse(String rawHost) {
        if (rawHost == null) return false;
        for (String part : rawHost.split("\0")) if (part.equals(TAG)) return true;
        return false;
    }

    public static void advertised(Channel ch, boolean yes) {
        if (ch != null && yes) ch.attr(ON).set(Boolean.TRUE);
    }

    /** Клиент, ClientIntentionPacket.write: поле для адреса или null. */
    public static String clientAdvert() {
        return FlnConfig.chunkRepack() ? TAG : null;
    }

    // ---------- сервер ----------

    /** PacketEncoder, сервер: пакет чанка игроку с flnettweaks. false — не наш случай, ваниль кодирует сама. */
    public static boolean serverEncode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out) {
        if (!(packet instanceof ClientboundLevelChunkWithLightPacket) || !FlnConfig.chunkRepack()) return false;
        Channel ch = ctx.channel();
        if (ch.attr(ON).get() != Boolean.TRUE || ch.attr(Connection.ATTRIBUTE_PROTOCOL).get() != ConnectionProtocol.PLAY) return false;
        FriendlyByteBuf body = new FriendlyByteBuf(Unpooled.buffer(96 << 10));
        ByteBuf packed = null, back = null;
        try {
            packet.write(body);
            FriendlyByteBuf o = new FriendlyByteBuf(out);
            try {
                packed = ChunkRepackCodec.encode(body);
                if (packed != null && packed.readableBytes() <= MAX_BODY) {
                    back = ChunkRepackCodec.decode(packed.duplicate());
                    if (!back.equals(body)) {
                        if (!mismatchLogged) {
                            mismatchLogged = true;
                            LOG.warn("Перепаковка чанка не сошлась при проверке — этот и такие чанки уходят как в ванилле");
                        }
                        packed.release();
                        packed = null;
                    }
                } else if (packed != null) {
                    packed.release();
                    packed = null;
                }
            } catch (RuntimeException e) {
                if (packed != null) packed.release();
                packed = null;
                LOG.debug("Перепаковка чанка: {}", e.toString());
            }
            ConnectionProtocol proto = ConnectionProtocol.PLAY;
            if (packed == null) {
                FALLBACK.incrementAndGet();
                o.writeVarInt(proto.getPacketId(PacketFlow.CLIENTBOUND, packet));
                o.writeBytes(body, body.readerIndex(), body.readableBytes());
            } else {
                CHUNKS.incrementAndGet();
                sample(body, packed);
                ClientboundCustomPayloadPacket ref = new ClientboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(packed));
                o.writeVarInt(proto.getPacketId(PacketFlow.CLIENTBOUND, ref));
                ref.write(o);
            }
            return true;
        } finally {
            body.release();
            if (packed != null && packed.refCnt() > 0) packed.release();
            if (back != null) back.release();
        }
    }

    /** Каждый 64-й чанк сжимается обоими способами — так в логе видно настоящую выгоду после сжатия. */
    private static void sample(ByteBuf vanilla, ByteBuf packed) {
        long n = CHUNKS.get();
        if ((n & 63) != 1) return;
        Z_BEFORE.addAndGet(deflated(vanilla));
        Z_AFTER.addAndGet(deflated(packed));
        SAMPLES.incrementAndGet();
    }

    private static int deflated(ByteBuf b) {
        byte[] in = new byte[b.readableBytes()];
        b.getBytes(b.readerIndex(), in);
        Deflater d = new Deflater();
        try {
            d.setInput(in);
            d.finish();
            byte[] tmp = new byte[64 << 10];
            int total = 0;
            while (!d.finished()) total += d.deflate(tmp);
            return total;
        } finally {
            d.end();
        }
    }

    /** Сервер, тик: раз в 10 минут — сколько чанков перепаковано и сколько сэкономлено по выборке. */
    public static void report() {
        long now = System.currentTimeMillis();
        if (now - lastReport < 600_000L) return;
        lastReport = now;
        long c = CHUNKS.getAndSet(0), f = FALLBACK.getAndSet(0), s = SAMPLES.getAndSet(0);
        long zb = Z_BEFORE.getAndSet(0), za = Z_AFTER.getAndSet(0);
        if (c == 0 && f == 0) return;
        LOG.info("Перепаковка чанков за 10 мин: {} перепаковано, {} как в ванилле; по выборке {} шт. сжатые {} → {} КБ ({}%)",
                c, f, s, zb >> 10, za >> 10, zb == 0 ? 0 : Math.round(100.0 * (za - zb) / zb));
    }

    // ---------- клиент ----------

    /** Клиент, PacketDecoder: {@code flnettweaks:chunk} → обычный пакет чанка. null — не наш пакет. */
    public static Packet<?> clientResolve(Packet<?> p) {
        if (!(p instanceof ClientboundCustomPayloadPacket c) || !CHANNEL.equals(c.getIdentifier())) return null;
        FriendlyByteBuf data = c.getData();
        ByteBuf vanilla = ChunkRepackCodec.decode(data.duplicate());
        try {
            return new ClientboundLevelChunkWithLightPacket(new FriendlyByteBuf(vanilla));
        } finally {
            vanilla.release();
            data.release();
        }
    }
}
