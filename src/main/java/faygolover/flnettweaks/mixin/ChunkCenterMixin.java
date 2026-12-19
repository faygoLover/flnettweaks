package faygolover.flnettweaks.mixin;

import faygolover.flnettweaks.FlnConfig;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.entity.EntityAccess;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Сервер: центр видимых чанков игрока сдвигается, только когда он отошёл от прежнего центра больше чем на 1 чанк.
 * В ванилле 1.20.1 каждый шаг через границу чанка выгружает у игрока ряд чанков позади и шлёт ряд впереди;
 * шаг назад — те же ряды заново (замер 19.12: 16 % полных чанков повторно в течение 5 с после выгрузки).
 * Всё (отслеживание чанков, билеты, центр у клиента) считается от одного и того же сдвинутого центра, только в move().
 * Цена: в сторону хода видно до 1 чанка меньше, пока центр не догонит. Прямой путь шлёт столько же чанков, сколько ванилла.
 */
@Mixin(ChunkMap.class)
public abstract class ChunkCenterMixin {
    @Unique private static ServerPlayer fln$player;
    @Unique private static int fln$x, fln$z;

    @Inject(method = "move", at = @At("HEAD"))
    private void fln$pickCenter(ServerPlayer player, CallbackInfo ci) {
        fln$player = null;
        // Смотрит через камеру (SecurityCraft и т.п.): чанки камеры считаются от настоящей позиции — не вмешиваемся.
        if (!FlnConfig.chunkCenterHysteresis() || player.getCamera() != player) return;
        int rx = SectionPos.blockToSectionCoord(player.getBlockX());
        int rz = SectionPos.blockToSectionCoord(player.getBlockZ());
        SectionPos last = player.getLastSectionPos();
        boolean hold = Math.abs(rx - last.x()) <= 1 && Math.abs(rz - last.z()) <= 1;
        fln$x = hold ? last.x() : rx;
        fln$z = hold ? last.z() : rz;
        fln$player = player;
    }

    @Inject(method = "move", at = @At("RETURN"))
    private void fln$done(ServerPlayer player, CallbackInfo ci) {
        fln$player = null;
    }

    @Redirect(method = "move", at = @At(value = "INVOKE", ordinal = 0,
            target = "Lnet/minecraft/core/SectionPos;blockToSectionCoord(I)I"))
    private int fln$x(int blockX) {
        return fln$player != null ? fln$x : SectionPos.blockToSectionCoord(blockX);
    }

    @Redirect(method = "move", at = @At(value = "INVOKE", ordinal = 1,
            target = "Lnet/minecraft/core/SectionPos;blockToSectionCoord(I)I"))
    private int fln$z(int blockZ) {
        return fln$player != null ? fln$z : SectionPos.blockToSectionCoord(blockZ);
    }

    @Redirect(method = {"move", "updatePlayerPos"}, at = @At(value = "INVOKE",
            target = "Lnet/minecraft/core/SectionPos;of(Lnet/minecraft/world/level/entity/EntityAccess;)Lnet/minecraft/core/SectionPos;"))
    private SectionPos fln$section(EntityAccess entity) {
        SectionPos real = SectionPos.of(entity);
        if (fln$player == null || entity != fln$player) return real;
        return SectionPos.of(fln$x, real.y(), fln$z);
    }
}
