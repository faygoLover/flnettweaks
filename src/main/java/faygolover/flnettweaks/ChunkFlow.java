package faygolover.flnettweaks;

import faygolover.flnettweaks.mixin.ChunkMapAccess;
import it.unimi.dsi.fastutil.longs.Long2LongMap;
import it.unimi.dsi.fastutil.longs.Long2LongOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.objects.ObjectIterator;
import net.minecraft.core.SectionPos;
import net.minecraft.network.PacketSendListener;
import net.minecraft.network.protocol.Packet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraftforge.event.ForgeEventFactory;
import org.apache.commons.lang3.mutable.MutableObject;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Сервер: поток чанков к игроку (миксин {@code ChunkFlowMixin} в ChunkMap). Только поток сервера.
 * <ul>
 * <li><b>Темп</b> ({@code chunkPacing}): ваниль 1.20.1 отправляет все готовые чанки сразу (при входе ~300 за секунду в одну
 * очередь). Здесь отправка целиком ({@code playerLoadedChunk}: чанк, сущности, ChunkWatchEvent) откладывается в очередь игрока
 * и идёт каждый тик от ближних к дальним, пока в пути меньше {@code chunkPacingInFlight} чанков. Пакет чанка строится в момент
 * отправки — изменения, пришедшие раньше, в нём уже есть. Игрок с чанком в очереди исключён из {@code getPlayers}
 * для этого чанка, чтобы ему не шли изменения чанка, которого у него ещё нет (как в 1.20.2+).</li>
 * <li><b>Удержание</b> ({@code chunkKeepSeconds}): вышедший из вида чанк не «забывается» сразу, если он в пределах
 * дальности +2 (клиент сам хранит чанки в пределах дальности +3, {@code ClientChunkCache.calculateStorageRange}). Игрок остаётся
 * в {@code getPlayers} этого чанка и получает изменения, поэтому при возврате чанк не отправляется заново. По истечении срока
 * или при уходе дальше — обычное забывание и ChunkUnWatchEvent.</li>
 * </ul>
 */
public final class ChunkFlow {
    private ChunkFlow() {}

    private static final int KEEP_MARGIN = 2;
    private static final Map<ServerPlayer, State> STATES = new IdentityHashMap<>();
    /** Флаг «отправляет сам ChunkFlow» — playerLoadedChunk не перехватывать. */
    private static boolean sending;
    /** Игрок, которого сейчас убирают из ChunkMap (updatePlayerStatus(false)): ничего не удерживать. */
    private static ServerPlayer leaving;
    private static long tick;

    private static final class State {
        final ServerLevel level;
        final LongOpenHashSet pending = new LongOpenHashSet();
        final Long2LongOpenHashMap kept = new Long2LongOpenHashMap();
        final AtomicInteger inFlight = new AtomicInteger();

        State(ServerLevel level) { this.level = level; }

        boolean empty() { return pending.isEmpty() && kept.isEmpty(); }
    }

    // ---------- из миксина ----------

    public static boolean isSending() { return sending; }

    /** Нет ли вообще состояний — быстрый выход для getPlayers. */
    public static boolean idle() { return STATES.isEmpty(); }

    private static State state(ServerPlayer p, ServerLevel level, boolean create) {
        State s = STATES.get(p);
        if (s != null && s.level != level) {
            // игрок в другом мире: старое состояние без событий уже сброшено в leave(); на всякий случай
            STATES.remove(p);
            s = null;
        }
        if (s == null && create) STATES.put(p, s = new State(level));
        return s;
    }

    /**
     * playerLoadedChunk вызван ванилью (не нами). true — отменить вызов.
     * В очереди — ждёт своей очереди; удерживается и в пределах вида — у игрока уже есть актуальная копия.
     */
    public static boolean onLoad(ChunkMap map, ServerPlayer p, LevelChunk chunk) {
        if (sending || !(p.level() instanceof ServerLevel level) || level.getChunkSource().chunkMap != map) return false;
        long pos = chunk.getPos().toLong();
        State s = state(p, level, false);
        if (s != null && s.kept.containsKey(pos)) {
            if (inView(map, p, chunk.getPos().x, chunk.getPos().z)) s.kept.remove(pos); // вернулся: подписка не прерывалась
            cleanup(p, s);
            return true;
        }
        if (!FlnConfig.chunkPacing()) return false;
        if (s == null) s = state(p, level, true);
        s.pending.add(pos);
        return true;
    }

    /** Ваниль собирается забыть чанк у игрока (updateChunkTracking, выгрузка). true — отменить. */
    public static boolean onUnload(ChunkMap map, ServerPlayer p, ChunkPos cp) {
        if (!(p.level() instanceof ServerLevel level) || level.getChunkSource().chunkMap != map) return false;
        long pos = cp.toLong();
        State s = state(p, level, false);
        if (s != null && s.pending.remove(pos)) {
            // не дошёл до игрока: ни забывания, ни UnWatch (Watch не было)
            cleanup(p, s);
            return true;
        }
        int keep = FlnConfig.chunkKeepSeconds();
        if (keep <= 0 || p == leaving || p.getCamera() != p || !p.isAlive()) return false;
        if (cheb(p.getLastSectionPos(), cp.x, cp.z) > ((ChunkMapAccess) map).fln$viewDistance() + KEEP_MARGIN) return false;
        if (s == null) s = state(p, level, true);
        s.kept.put(pos, tick + keep * 20L);
        return true;
    }

    /** getPlayers(pos): убрать тех, у кого чанк в очереди; добавить тех, у кого он удерживается. null — без изменений. */
    public static List<ServerPlayer> adjustPlayers(ChunkMap map, ChunkPos cp, List<ServerPlayer> vanilla) {
        if (STATES.isEmpty()) return null;
        MinecraftServer server = null;
        long pos = cp.toLong();
        List<ServerPlayer> out = null;
        for (Map.Entry<ServerPlayer, State> e : STATES.entrySet()) {
            State s = e.getValue();
            if (s.level.getChunkSource().chunkMap != map) continue;
            if (server == null) {
                server = s.level.getServer();
                if (!server.isSameThread()) return null; // чужой поток: ваниль как есть
            }
            if (s.pending.contains(pos)) {
                if (vanilla.contains(e.getKey())) {
                    if (out == null) out = new ArrayList<>(vanilla);
                    out.remove(e.getKey());
                }
            } else if (s.kept.containsKey(pos)) {
                if (out == null) out = new ArrayList<>(vanilla);
                if (!out.contains(e.getKey())) out.add(e.getKey());
            }
        }
        return out;
    }

    /** Отправка самим ChunkFlow: пакет чанка — со счётчиком «в пути». Остальное — как trackChunk. */
    public static void track(ServerPlayer p, Packet<?> packet) {
        State s = STATES.get(p);
        if (!sending || s == null) {
            p.connection.send(packet);
            return;
        }
        AtomicInteger inFlight = s.inFlight;
        inFlight.incrementAndGet();
        p.connection.send(packet, new PacketSendListener() {
            @Override public void onSuccess() { inFlight.decrementAndGet(); }
            @Override public Packet<?> onFailure() { inFlight.decrementAndGet(); return null; }
        });
    }

    /**
     * Игрок уходит из этого ChunkMap (выход, смена мира, смерть). Начало updatePlayerStatus(false): ваниль следом забудет
     * чанки в пределах вида — те, что в очереди, она не тронет (onUnload), новые не удерживаются.
     */
    public static void leaveStart(ServerPlayer p) {
        leaving = p;
    }

    /** Конец updatePlayerStatus(false): удерживаемые — забыть по-честному, состояние — убрать. */
    public static void leaveEnd(ChunkMap map, ServerPlayer p) {
        leaving = null;
        State s = STATES.get(p);
        if (s == null || s.level.getChunkSource().chunkMap != map) return;
        STATES.remove(p);
        forgetAll(p, s);
    }

    /** Дальность прорисовки меняется: удерживаемые могут выйти из хранилища клиента — забыть все; очереди сохранить. */
    public static void viewDistanceChanging(ChunkMap map) {
        for (Iterator<Map.Entry<ServerPlayer, State>> it = STATES.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<ServerPlayer, State> e = it.next();
            State s = e.getValue();
            if (s.level.getChunkSource().chunkMap != map) continue;
            forgetKept(e.getKey(), s, s.kept.keySet().toLongArray());
            if (s.empty()) it.remove();
        }
    }

    // ---------- тик ----------

    public static void tick(MinecraftServer server) {
        tick++;
        if (STATES.isEmpty()) return;
        int perTick = FlnConfig.chunkPacingPerTick(), maxFlight = FlnConfig.chunkPacingInFlight();
        boolean pacing = FlnConfig.chunkPacing();
        for (Iterator<Map.Entry<ServerPlayer, State>> it = STATES.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<ServerPlayer, State> e = it.next();
            ServerPlayer p = e.getKey();
            State s = e.getValue();
            if (p.isRemoved() && p.getRemovalReason() != null || p.level() != s.level) {
                // ушёл, а leave() не прошёл (не должно быть): без пакетов, только события
                for (long pos : s.kept.keySet().toLongArray())
                    ForgeEventFactory.fireChunkUnWatch(p, new ChunkPos(pos), s.level);
                it.remove();
                continue;
            }
            ChunkMap map = s.level.getChunkSource().chunkMap;
            int view = ((ChunkMapAccess) map).fln$viewDistance();
            SectionPos c = p.getLastSectionPos();
            if (!s.kept.isEmpty()) expire(p, s, c, view);
            if (!s.pending.isEmpty()) send(map, p, s, c, pacing ? perTick : Integer.MAX_VALUE, pacing ? maxFlight : Integer.MAX_VALUE);
            if (s.empty()) it.remove();
        }
    }

    private static void expire(ServerPlayer p, State s, SectionPos c, int view) {
        LongArrayList gone = null;
        boolean camera = p.getCamera() != p;
        for (ObjectIterator<Long2LongMap.Entry> it = s.kept.long2LongEntrySet().fastIterator(); it.hasNext(); ) {
            Long2LongMap.Entry e = it.next();
            long pos = e.getLongKey();
            if (camera || e.getLongValue() <= tick || cheb(c, ChunkPos.getX(pos), ChunkPos.getZ(pos)) > view + KEEP_MARGIN) {
                if (gone == null) gone = new LongArrayList();
                gone.add(pos);
            }
        }
        if (gone != null) forgetKept(p, s, gone.toLongArray());
    }

    private static void send(ChunkMap map, ServerPlayer p, State s, SectionPos c, int perTick, int maxFlight) {
        int room = Math.min(perTick, maxFlight - s.inFlight.get());
        if (room <= 0) return;
        long[] order = s.pending.toLongArray();
        if (order.length > room) {
            // ближние первыми (по квадрату расстояния до центра)
            Long[] boxed = new Long[order.length];
            for (int i = 0; i < order.length; i++) boxed[i] = order[i];
            java.util.Arrays.sort(boxed, java.util.Comparator.comparingLong(pos -> dist2(c, pos)));
            for (int i = 0; i < order.length; i++) order[i] = boxed[i];
        }
        ChunkMapAccess acc = (ChunkMapAccess) map;
        int sent = 0;
        for (long pos : order) {
            if (sent >= room) break;
            s.pending.remove(pos);
            ChunkHolder holder = acc.fln$holder(pos);
            LevelChunk chunk = holder == null ? null : holder.getTickingChunk();
            if (chunk == null) continue; // станет готов — ваниль вызовет playerLoadedChunk снова
            sending = true;
            try {
                acc.fln$playerLoadedChunk(p, new MutableObject<>(), chunk);
            } finally {
                sending = false;
            }
            sent++;
        }
    }

    // ---------- забывание ----------

    private static void forgetAll(ServerPlayer p, State s) {
        s.pending.clear();
        forgetKept(p, s, s.kept.keySet().toLongArray());
    }

    private static void forgetKept(ServerPlayer p, State s, long[] list) {
        for (long pos : list) {
            s.kept.remove(pos);
            ChunkPos cp = new ChunkPos(pos);
            p.untrackChunk(cp);
            ForgeEventFactory.fireChunkUnWatch(p, cp, s.level);
        }
    }

    private static void cleanup(ServerPlayer p, State s) {
        if (s.empty()) STATES.remove(p);
    }

    // ---------- геометрия ----------

    private static boolean inView(ChunkMap map, ServerPlayer p, int x, int z) {
        SectionPos c = p.getLastSectionPos();
        return ChunkMap.isChunkInRange(x, z, c.x(), c.z(), ((ChunkMapAccess) map).fln$viewDistance());
    }

    private static int cheb(SectionPos c, int x, int z) {
        return Math.max(Math.abs(x - c.x()), Math.abs(z - c.z()));
    }

    private static long dist2(SectionPos c, long pos) {
        long dx = ChunkPos.getX(pos) - c.x(), dz = ChunkPos.getZ(pos) - c.z();
        return dx * dx + dz * dz;
    }

    /** Для /flnet: сколько игроков с очередью и удержанием. */
    public static String describe() {
        int pend = 0, kept = 0;
        for (State s : STATES.values()) { pend += s.pending.size(); kept += s.kept.size(); }
        return "чанки: в очереди " + pend + ", удерживается " + kept + " (игроков " + STATES.size() + ")";
    }
}
