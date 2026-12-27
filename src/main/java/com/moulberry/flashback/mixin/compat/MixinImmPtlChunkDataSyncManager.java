package com.moulberry.flashback.mixin.compat;

import com.moulberry.flashback.compat.ImmersivePortalsCompat;
import com.moulberry.flashback.ext.ServerLevelExt;
import com.moulberry.flashback.playback.ReplayServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Pseudo
@Mixin(targets = "qouteall.imm_ptl.core.chunk_loading.ChunkDataSyncManager", remap = false)
public class MixinImmPtlChunkDataSyncManager {

    @Inject(method = "sendChunkDataPacketNow", at = @At("HEAD"), cancellable = true, remap = false)
    private void flashback$filterEmptyChunks(
            ServerPlayer player,
            @Coerce Object dimChunkPos,
            @Coerce Object storage,
            CallbackInfo ci) {
        if (player == null || !(player.getServer() instanceof ReplayServer replayServer)) {
            return;
        }
        if (!ImmersivePortalsCompat.shouldSendTrackedChunk(replayServer, dimChunkPos)) {
            ci.cancel();
        }
    }

    @Inject(method = "onChunkProvidedDeferred", at = @At("HEAD"), cancellable = true, remap = false)
    private void flashback$filterDeferredEmptyChunks(LevelChunk chunk, CallbackInfo ci) {
        if (chunk != null
                && chunk.getLevel() instanceof ServerLevel serverLevel
                && serverLevel.getServer() instanceof ReplayServer
                && !((ServerLevelExt) serverLevel).flashback$shouldSendChunk(chunk.getPos().toLong())) {
            ci.cancel();
        }
    }
}