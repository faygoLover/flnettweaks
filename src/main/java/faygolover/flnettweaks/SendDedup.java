package faygolover.flnettweaks;

import io.netty.buffer.Unpooled;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundCommandsPacket;
import net.minecraft.network.protocol.game.ClientboundRespawnPacket;
import net.minecraft.network.protocol.game.ClientboundTabListPacket;

import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Сервер: не слать игроку то, что у него уже есть. Дерево команд (вход, смена прав, LuckPerms, /reload) — если
 * байты те же, что в прошлый раз; шапка и подвал Tab — если тексты те же. Клиент хранит оба до следующего пакета.
 * Состояние — на соединение игрока, только основной поток сервера (ServerGamePacketListenerImpl.send).
 */
public final class SendDedup {
    public static final AtomicLong DROPPED = new AtomicLong(), SAVED = new AtomicLong();

    private byte[] commandsHash;
    private Component tabHeader, tabFooter;

    /** true — пакет не отправлять. */
    public boolean drop(Packet<?> p) {
        if (p instanceof ClientboundRespawnPacket) { tabHeader = tabFooter = null; return false; }
        if (!FlnConfig.skipRepeats()) { commandsHash = null; tabHeader = tabFooter = null; return false; }
        if (p instanceof ClientboundCommandsPacket c) return commands(c);
        if (p instanceof ClientboundTabListPacket t) {
            if (tabHeader != null && Objects.equals(tabHeader, t.getHeader()) && Objects.equals(tabFooter, t.getFooter())) {
                DROPPED.incrementAndGet();
                return true;
            }
            tabHeader = t.getHeader();
            tabFooter = t.getFooter();
        }
        return false;
    }

    private boolean commands(ClientboundCommandsPacket c) {
        FriendlyByteBuf buf = new FriendlyByteBuf(Unpooled.buffer());
        try {
            c.write(buf);
            MessageDigest d = MessageDigest.getInstance("SHA-256");
            d.update(buf.nioBuffer());
            byte[] h = d.digest();
            if (Arrays.equals(h, commandsHash)) {
                DROPPED.incrementAndGet();
                SAVED.addAndGet(buf.readableBytes());
                return true;
            }
            commandsHash = h;
            return false;
        } catch (Exception e) {
            commandsHash = null;   // не смогли сравнить — шлём как в ванилле
            return false;
        } finally {
            buf.release();
        }
    }
}
