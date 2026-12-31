package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.RegionIoExecutor;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.io.IOException;
import java.util.BitSet;
import java.util.SequencedMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Supplier;
import java.util.stream.Stream;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(IOWorker.class)
public abstract class IOWorkerMixin {
    @Shadow @Final private RegionFileStorage storage;
    @Shadow @Final private SequencedMap<ChunkPos, ?> pendingWrites;
    @Shadow protected abstract <T> CompletableFuture<T> submitTask(Supplier<T> task);

    @ModifyArg(method = "<init>", at = @At(value = "INVOKE", target =
            "Lnet/minecraft/util/thread/PriorityConsecutiveExecutor;<init>(ILjava/util/concurrent/Executor;Ljava/lang/String;)V"),
            index = 1)
    private static Executor blindstone$reusePoolTurn(Executor pool) {
        return new RegionIoExecutor(pool);
    }

    // Snapshot the full set of possible records in one serial I/O task. Only
    // the bitset leaves the executor. Vanilla still scans the actual NBT for
    // every candidate, including stores that have not reached disk.
    @WrapOperation(method = "lambda$createOldDataForRegion$0(II)Ljava/util/BitSet;", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/ChunkPos;rangeClosed(Lnet/minecraft/world/level/ChunkPos;Lnet/minecraft/world/level/ChunkPos;)Ljava/util/stream/Stream;"))
    private Stream<ChunkPos> blindstone$existingRecords(ChunkPos min, ChunkPos max, Operation<Stream<ChunkPos>> original) {
        var positions = original.call(min, max);
        if (((Object) this).getClass() != IOWorker.class || min.getRegionX() != max.getRegionX()
                || min.getRegionZ() != max.getRegionZ()) return positions;
        BitSet records = submitTask(() -> {
            try {
                var bits = new BitSet(1024);
                var files = (RegionFileAccess) (Object) storage;
                var file = files.blindstone$getRegionFile(min, false);
                if (file != null) {
                    for (int z = min.z(); z <= max.z(); z++) for (int x = min.x(); x <= max.x(); x++) {
                        var pos = new ChunkPos(x, z);
                        if (file.hasChunk(pos)) bits.set(pos.getRegionLocalZ() * 32 + pos.getRegionLocalX());
                    }
                }
                for (var pos : pendingWrites.keySet()) {
                    if (pos.getRegionX() == min.getRegionX() && pos.getRegionZ() == min.getRegionZ())
                        bits.set(pos.getRegionLocalZ() * 32 + pos.getRegionLocalX());
                }
                return bits;
            } catch (IOException | RuntimeException unavailable) {
                return null;
            }
        }).join();
        if (records == null) return positions;
        if (records.isEmpty()) return Stream.empty();
        return positions.filter(pos -> records.get(pos.getRegionLocalZ() * 32 + pos.getRegionLocalX()));
    }
}
