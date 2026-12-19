package faygolover.flnettweaks.mixin;

import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.apache.commons.lang3.mutable.MutableObject;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Доступ к закрытым частям ChunkMap для {@link faygolover.flnettweaks.ChunkFlow}. */
@Mixin(ChunkMap.class)
public interface ChunkMapAccess {
    @Invoker("playerLoadedChunk")
    void fln$playerLoadedChunk(ServerPlayer player, MutableObject<ClientboundLevelChunkWithLightPacket> cache, LevelChunk chunk);

    @Invoker("getVisibleChunkIfPresent")
    ChunkHolder fln$holder(long pos);

    @Accessor("viewDistance")
    int fln$viewDistance();
}
