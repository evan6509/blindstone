package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import it.unimi.dsi.fastutil.longs.LongSet;
import java.util.List;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.PlayerChunkSender;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** Apply backpressure before vanilla removes pending chunks or opens another acknowledged batch. */
@Mixin(PlayerChunkSender.class)
public abstract class PlayerChunkSenderMixin {
    @Shadow @Final private LongSet pendingChunks;
    @Shadow private float batchQuota;
    @Shadow @Final private boolean memoryConnection;

    // Vanilla has granted a batch and sufficient quota. A player waiting for
    // their own chunk should not have to wait for lighting on the outer ring.
    @WrapOperation(method = "sendNextChunks", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/network/PlayerChunkSender;collectChunksToSend(Lnet/minecraft/server/level/ChunkMap;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/List;"))
    private List<LevelChunk> blindstone$landingBatch(PlayerChunkSender sender, ChunkMap chunks, ChunkPos center,
            Operation<List<LevelChunk>> original, @Local(argsOnly = true) ServerPlayer player) {
        var runtime = BlindstoneRuntime.get(player.level().getServer());
        if (runtime != null && runtime.awaitingArrival(player) && pendingChunks.contains(center.pack())) {
            var ready = chunks.getChunkToSend(center.pack());
            if (ready != null && pendingChunks.remove(center.pack())) return List.of(ready);
        }
        // Avoid opening another outer batch on the teleport tick. Bound the
        // wait in case the player moves or another mod changes tracking.
        if (runtime != null && runtime.holdForArrival(player)) return List.of();
        int limit = runtime == null ? Integer.MAX_VALUE : runtime.batchLimit(player);
        if (pendingChunks.size() <= limit) return original.call(sender, chunks, center);
        if (memoryConnection) {
            var selected = pendingChunks.longStream().mapToObj(chunks::getChunkToSend)
                    .filter(java.util.Objects::nonNull)
                    .sorted(java.util.Comparator.comparingInt(chunk -> chunk.getPos().distanceSquared(center)))
                    .limit(limit).toList();
            selected.forEach(chunk -> pendingChunks.remove(chunk.getPos().pack()));
            return selected;
        }
        float quota = batchQuota;
        batchQuota = Math.min(quota, limit);
        try { return original.call(sender, chunks, center); }
        finally { batchQuota = quota; }
    }

    @Inject(method = "sendNextChunks", at = @At("TAIL"))
    private void blindstone$prepareArrival(ServerPlayer player, CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get(player.level().getServer());
        if (runtime != null && runtime.awaitingArrival(player)) runtime.prepareArrival(player);
    }

    @Inject(method = "sendNextChunks", at = @At("HEAD"), cancellable = true)
    private void blindstone$waitForPreparedBatch(ServerPlayer player, CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get(player.level().getServer());
        if (runtime != null && (runtime.usedSenderTurn(player) || runtime.chunkBacklogged(player))) callback.cancel();
    }
}
