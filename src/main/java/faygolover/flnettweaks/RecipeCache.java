package faygolover.flnettweaks;

import com.mojang.logging.LogUtils;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandlerContext;
import io.netty.util.AttributeKey;
import net.minecraft.Util;
import net.minecraft.network.Connection;
import net.minecraft.network.ConnectionProtocol;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ClientboundUpdateRecipesPacket;
import net.minecraft.network.protocol.game.ServerboundCustomPayloadPacket;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraftforge.fml.loading.FMLPaths;
import org.slf4j.Logger;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Кеш рецептов при входе (~4 МБ ClientboundUpdateRecipesPacket на каждый вход в S5). Идея — BandwidthOptimizer
 * (RecipeSyncTransport), сделано проще: мы управляем обеими сторонами и рукопожатием.
 * <ol>
 * <li>Клиент хранит тело последнего пакета рецептов этого сервера ({@code flnettweaks/recipes/<адрес>.bin}) и в первом пакете
 * подключения (адрес ClientIntentionPacket, рядом с NetPrefs) сообщает его хэш: {@code flrc1:<16 hex>}.</li>
 * <li>Сервер, кодируя пакет рецептов (Netty, PacketEncoder), считает хэш тела; совпало — вместо 4 МБ шлёт
 * {@code flnettweaks:recipes} с хэшем и длиной.</li>
 * <li>Клиент в PacketDecoder подменяет эту ссылку пакетом рецептов из файла — дальше всё как в ванили, в том же порядке.
 * Файла нет или не сошёлся хэш — клиент просит полный пакет ({@code flnettweaks:recipes} от клиента), сервер шлёт его с потока сервера.</li>
 * </ol>
 * Хэш покрывает байты целиком (в них и числовые ID предметов этого сервера), поэтому подмена возможна только для точно того же содержимого.
 */
public final class RecipeCache {
    private RecipeCache() {}

    private static final Logger LOG = LogUtils.getLogger();
    public static final ResourceLocation CHANNEL = new ResourceLocation(FlnTweaks.MODID, "recipes");
    private static final String TAG = "flrc1:";
    private static final AttributeKey<String> ADVERTISED = AttributeKey.valueOf("flnettweaks:recipe_hash");
    private static final int MAGIC = 0x464C5243; // FLRC
    private static final int MAX_BYTES = 64 << 20;

    // ---------- общее ----------

    static String hash(ByteBuf buf) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            md.update(buf.nioBuffer(buf.readerIndex(), buf.readableBytes()));
            byte[] d = md.digest();
            return HexFormat.of().formatHex(d, 0, 8);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hash(byte[] bytes) {
        return hash(Unpooled.wrappedBuffer(bytes));
    }

    // ---------- сервер ----------

    /** Из сырой строки адреса ClientIntentionPacket; нашего поля нет — null. */
    public static String parse(String rawHost) {
        if (rawHost == null) return null;
        for (String part : rawHost.split("\0")) {
            if (part.startsWith(TAG) && part.length() == TAG.length() + 16) {
                String h = part.substring(TAG.length()).toLowerCase(Locale.ROOT);
                if (h.chars().allMatch(c -> (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) return h;
            }
        }
        return null;
    }

    public static void advertised(Channel ch, String hash) {
        if (ch != null && hash != null) ch.attr(ADVERTISED).set(hash);
    }

    /**
     * PacketEncoder, сервер: пакет рецептов игроку, у которого есть кеш. Пишет в {@code out} либо ссылку, либо полный пакет
     * (тело уже сериализовано для хэша — второй раз не сериализуем). false — не наш случай, ваниль кодирует сама.
     */
    public static boolean serverEncode(ChannelHandlerContext ctx, Packet<?> packet, ByteBuf out) {
        if (!(packet instanceof ClientboundUpdateRecipesPacket) || !FlnConfig.recipeCache()) return false;
        Channel ch = ctx.channel();
        String adv = ch.attr(ADVERTISED).get();
        ConnectionProtocol proto = ch.attr(Connection.ATTRIBUTE_PROTOCOL).get();
        if (adv == null || proto != ConnectionProtocol.PLAY) return false;
        FriendlyByteBuf body = new FriendlyByteBuf(Unpooled.buffer(4 << 20));
        try {
            packet.write(body);
            String h = hash(body);
            FriendlyByteBuf o = new FriendlyByteBuf(out);
            if (h.equals(adv)) {
                FriendlyByteBuf data = new FriendlyByteBuf(Unpooled.buffer(32));
                data.writeUtf(h);
                data.writeVarInt(body.readableBytes());
                ClientboundCustomPayloadPacket ref = new ClientboundCustomPayloadPacket(CHANNEL, data);
                o.writeVarInt(proto.getPacketId(PacketFlow.CLIENTBOUND, ref));
                ref.write(o);
                LOG.debug("Рецепты: у игрока есть кеш {}, отправлена ссылка вместо {} байт", h, body.readableBytes());
            } else {
                o.writeVarInt(proto.getPacketId(PacketFlow.CLIENTBOUND, packet));
                o.writeBytes(body, body.readerIndex(), body.readableBytes());
            }
            return true;
        } finally {
            body.release();
        }
    }

    /** PacketDecoder, сервер: клиент не нашёл рецепты у себя — полный пакет, уже без подмены. */
    public static void serverMiss(Channel ch) {
        ch.attr(ADVERTISED).set(null);
        if (ch.pipeline().get("packet_handler") instanceof Connection c
                && c.getPacketListener() instanceof ServerGamePacketListenerImpl l) {
            MinecraftServer server = l.player.getServer();
            if (server == null) return;
            LOG.info("Рецепты: у {} не нашлось кеша, отправляю полностью", l.player.getGameProfile().getName());
            server.execute(() -> l.send(new ClientboundUpdateRecipesPacket(server.getRecipeManager().getRecipes())));
        }
    }

    public static boolean isRequest(Packet<?> p) {
        return p instanceof ServerboundCustomPayloadPacket s && CHANNEL.equals(s.getIdentifier());
    }

    // ---------- клиент ----------

    private static volatile Path target;
    private record Verified(long mtime, long size, String hash) {}
    private static final Map<Path, Verified> VERIFIED = new ConcurrentHashMap<>();

    private static Path dir() {
        return FMLPaths.GAMEDIR.get().resolve(FlnTweaks.MODID).resolve("recipes");
    }

    private static Path file(String host, int port) {
        String h = host == null ? "local" : host.split("\0", 2)[0].toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9.-]", "_");
        if (h.isEmpty()) h = "local";
        return dir().resolve(h + "_" + port + ".bin");
    }

    /** Клиент, ClientIntentionPacket.write: запомнить сервер и вернуть поле для адреса (или null — кеша нет/выключен). */
    public static String clientAdvert(String host, int port) {
        Path f = file(host, port);
        target = f;
        if (!FlnConfig.recipeCache()) return null;
        try {
            if (!Files.isRegularFile(f)) return null;
            long mtime = Files.getLastModifiedTime(f).toMillis(), size = Files.size(f);
            Verified v = VERIFIED.get(f);
            if (v == null || v.mtime != mtime || v.size != size) {
                byte[] body = read(f);
                if (body == null) return null;
                v = new Verified(mtime, size, hash(body));
                VERIFIED.put(f, v);
            }
            return TAG + v.hash;
        } catch (IOException | RuntimeException e) {
            LOG.debug("Рецепты: кеш {} не прочитан: {}", f, e.toString());
            return null;
        }
    }

    /** Клиент, PacketDecoder: пришёл полный пакет рецептов — сохранить его тело (фоном). */
    public static void clientStore(ByteBuf buf, int start, int end) {
        Path f = target;
        if (f == null || !FlnConfig.recipeCache() || end - start <= 0 || end - start > MAX_BYTES) return;
        byte[] body = new byte[end - start];
        buf.getBytes(start, body);
        Util.ioPool().execute(() -> {
            try {
                write(f, body);
                VERIFIED.remove(f);
            } catch (IOException | RuntimeException e) {
                LOG.warn("Рецепты: не удалось сохранить кеш {}: {}", f, e.toString());
            }
        });
    }

    /**
     * Клиент, PacketDecoder: ссылка {@code flnettweaks:recipes} → пакет рецептов из кеша. null — не ссылка.
     * Кеша нет — просит полный пакет и возвращает исходный пакет (Forge его просто не узнает).
     */
    public static Packet<?> clientResolve(ChannelHandlerContext ctx, Packet<?> p) {
        if (!(p instanceof ClientboundCustomPayloadPacket c) || !CHANNEL.equals(c.getIdentifier())) return null;
        FriendlyByteBuf data = c.getData();
        String want;
        int len;
        try {
            want = data.readUtf(64);
            len = data.readVarInt();
        } catch (RuntimeException e) {
            return requestFull(ctx, p, "битая ссылка");
        }
        Path f = target;
        byte[] body = null;
        try {
            body = f == null ? null : read(f);
        } catch (IOException e) {
            LOG.warn("Рецепты: кеш {} не прочитан: {}", f, e.toString());
        }
        if (body == null || body.length != len || !hash(body).equals(want)) return requestFull(ctx, p, "кеш не совпал");
        return new ClientboundUpdateRecipesPacket(new FriendlyByteBuf(Unpooled.wrappedBuffer(body)));
    }

    private static Packet<?> requestFull(ChannelHandlerContext ctx, Packet<?> original, String why) {
        LOG.warn("Рецепты: {}, прошу полный пакет", why);
        if (target != null) VERIFIED.remove(target);
        ctx.channel().writeAndFlush(new ServerboundCustomPayloadPacket(CHANNEL, new FriendlyByteBuf(Unpooled.buffer(0))));
        return original;
    }

    // ---------- файл: FLRC, версия, длина, тело ----------

    private static byte[] read(Path f) throws IOException {
        try (InputStream raw = Files.newInputStream(f); DataInputStream in = new DataInputStream(raw)) {
            if (in.readInt() != MAGIC || in.readInt() != 1) return null;
            int len = in.readInt();
            if (len <= 0 || len > MAX_BYTES) return null;
            byte[] body = new byte[len];
            in.readFully(body);
            return body;
        }
    }

    private static void write(Path f, byte[] body) throws IOException {
        Files.createDirectories(f.getParent());
        Path tmp = f.resolveSibling(f.getFileName() + ".tmp");
        try (OutputStream raw = Files.newOutputStream(tmp); DataOutputStream out = new DataOutputStream(raw)) {
            out.writeInt(MAGIC);
            out.writeInt(1);
            out.writeInt(body.length);
            out.write(body);
        }
        Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    }
}
