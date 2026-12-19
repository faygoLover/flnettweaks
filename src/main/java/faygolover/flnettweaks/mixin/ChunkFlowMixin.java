package faygolover.flnettweaks.mixin;

import faygolover.flnettweaks.ChunkFlow;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/** Сервер: темп отправки и удержание чанков — вся логика в {@link ChunkFlow}. */
@Mixin(ChunkMap.class)
public abstract class ChunkFlowMixin {

    @Inject(method = "playerLoadedChunk", at = @At("HEAD"), cancellable = true)
    private void fln$load(ServerPlayer player, MutableObject<ClientboundLevelChunkWithLightPacket> cache, LevelChunk chunk, CallbackInfo ci) {
        if (ChunkFlow.onLoad((ChunkMap) (Object) this, player, chunk)) ci.cancel();
    }

    @Redirect(method = "playerLoadedChunk", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;trackChunk(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/network/protocol/Packet;)V"))
    private void fln$track(ServerPlayer player, ChunkPos pos, Packet<?> packet) {
        if (ChunkFlow.isSending()) ChunkFlow.track(player, packet);
        else player.trackChunk(pos, packet);
    }

    @Inject(method = "updateChunkTracking", at = @At("HEAD"), cancellable = true)
    private void fln$tracking(ServerPlayer player, ChunkPos pos, MutableObject<ClientboundLevelChunkWithLightPacket> cache,
                              boolean wasLoaded, boolean load, CallbackInfo ci) {
        if (wasLoaded && !load && ChunkFlow.onUnload((ChunkMap) (Object) this, player, pos)) ci.cancel();
    }

    @Inject(method = "getPlayers", at = @At("RETURN"), cancellable = true)
    private void fln$players(ChunkPos pos, boolean boundaryOnly, CallbackInfoReturnable<List<ServerPlayer>> cir) {
        if (ChunkFlow.idle()) return;
        List<ServerPlayer> adjusted = ChunkFlow.adjustPlayers((ChunkMap) (Object) this, pos, cir.getReturnValue());
        if (adjusted != null) cir.setReturnValue(adjusted);
    }

    @Inject(method = "updatePlayerStatus", at = @At("HEAD"))
    private void fln$statusHead(ServerPlayer player, boolean track, CallbackInfo ci) {
        if (!track) ChunkFlow.leaveStart(player);
    }

    @Inject(method = "updatePlayerStatus", at = @At("RETURN"))
    private void fln$statusTail(ServerPlayer player, boolean track, CallbackInfo ci) {
        if (!track) ChunkFlow.leaveEnd((ChunkMap) (Object) this, player);
    }

    @Inject(method = "setViewDistance", at = @At("HEAD"))
    private void fln$viewDistance(int distance, CallbackInfo ci) {
        ChunkFlow.viewDistanceChanging((ChunkMap) (Object) this);
    }
}
