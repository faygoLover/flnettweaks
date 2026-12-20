package faygolover.flnettweaks;

import io.netty.channel.Channel;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.ArrayList;
import java.util.List;

/**
 * Сервер, раз в секунду: если у игрока очередь отправки выросла выше queueLimitMb (он перестал принимать, а сервер
 * держит всё в памяти), отключаем его с причиной в журнале. Без этого один зависший клиент мог занять гигабайты.
 */
public final class QueueGuard {
    private static int ticks;

    private QueueGuard() {}

    public static void tick(MinecraftServer server) {
        if (++ticks < 20) return;
        ticks = 0;
        long limit = FlnConfig.queueLimitBytes();
        if (limit <= 0) return;
        List<ServerPlayer> over = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            Channel ch = p.connection.connection.channel();
            if (ch != null && ConnLog.queued(ch) > limit) over.add(p);
        }
        for (ServerPlayer p : over) {
            long q = ConnLog.queued(p.connection.connection.channel());
            FlnTweaks.LOG.warn("flnettweaks: {} — в очереди отправки {} (предел connection.queueLimitMb {} МБ), отключаем",
                    p.getGameProfile().getName(), Net.size(q), limit >> 20);
            p.connection.disconnect(Component.literal("Связь не успевает: сервер накопил " + Net.size(q) + " неотправленных данных. Перезайдите."));
        }
    }
}
