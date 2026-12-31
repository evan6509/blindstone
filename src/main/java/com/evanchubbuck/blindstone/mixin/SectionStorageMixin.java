package com.evanchubbuck.blindstone.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import net.minecraft.world.level.chunk.storage.SectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SectionStorage.class)
public abstract class SectionStorageMixin {
    // Chunk loads also await the POI read. The vanilla mapping is Optional.map,
    // so a confirmed miss needs no parse task. Preserve the original error path.
    @WrapOperation(method = "tryRead", at = @At(value = "INVOKE", target =
            "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;"))
    private <T, U> CompletableFuture<Optional<U>> blindstone$mapSection(CompletableFuture<Optional<T>> read,
            Function<Optional<T>, Optional<U>> map, Executor executor, Operation<CompletableFuture<Optional<U>>> original) {
        return read.thenCompose(data -> data.isEmpty() ? CompletableFuture.completedFuture(map.apply(data))
                : original.call(read, map, executor));
    }
}
