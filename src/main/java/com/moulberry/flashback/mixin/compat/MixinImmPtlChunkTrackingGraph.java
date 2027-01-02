package com.moulberry.flashback.mixin.compat;

import com.moulberry.flashback.playback.ReplayPlayer;
import com.moulberry.flashback.playback.ReplayServer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Pseudo
@Mixin(targets = "qouteall.imm_ptl.core.chunk_loading.NewChunkTrackingGraph", remap = false)
public class MixinImmPtlChunkTrackingGraph {

    @Inject(
            method = "isPlayerWatchingChunkWithinRadius(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/resources/ResourceKey;III)Z",
            at = @At("HEAD"),
            cancellable = true,
            remap = false
    )
    private static void flashback$allowReplayViewerEntityTracking(
            ServerPlayer player,
            ResourceKey<Level> dimension,
            int x,
            int z,
            int radius,
            CallbackInfoReturnable<Boolean> cir) {
        if (player instanceof ReplayPlayer
                && player.getServer() instanceof ReplayServer
                && player.level().dimension().equals(dimension)) {
            int dx = Math.abs(player.chunkPosition().x - x);
            int dz = Math.abs(player.chunkPosition().z - z);
            if (radius >= 0 && dx <= radius && dz <= radius) {
                cir.setReturnValue(true);
            }
        }
    }
}