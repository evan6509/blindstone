package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.evanchubbuck.blindstone.runtime.RegionIoExecutor;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.function.Function;
import com.evanchubbuck.blindstone.runtime.UnloadBudget;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import net.minecraft.world.entity.Entity;
import java.util.function.BooleanSupplier;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Int2ObjectMap<?> entityMap;
    @Unique private final it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet blindstone$rotation =
            new it.unimi.dsi.fastutil.ints.IntLinkedOpenHashSet();
    @Unique private int blindstone$playerIndex;

    @Inject(method = "addEntity", at = @At("RETURN"))
    private void blindstone$index(Entity entity, CallbackInfo callback) {
        if (!(entity instanceof net.minecraft.world.entity.player.Player) && entityMap.containsKey(entity.getId()))
            blindstone$rotation.add(entity.getId());
    }

    @Inject(method = "removeEntity", at = @At("RETURN"))
    private void blindstone$unindex(Entity entity, CallbackInfo callback) {
        if (!blindstone$rotation.isEmpty() && blindstone$rotation.firstInt() == entity.getId()) blindstone$playerIndex = 0;
        blindstone$rotation.remove(entity.getId());
    }

    // A level change fans out to both priority queues. Reuse short runs of
    // queue management, leaving actual generation and lighting on their
    // original schedulers. As with region I/O each dispatcher owns its turn.
    @ModifyArg(method = "<init>", require = 2, at = @At(value = "INVOKE", target =
            "Lnet/minecraft/server/level/ChunkTaskDispatcher;<init>(Lnet/minecraft/util/thread/TaskScheduler;Ljava/util/concurrent/Executor;)V"),
            index = 1)
    private static Executor blindstone$dispatchChanges(Executor pool) {
        return new RegionIoExecutor(pool);
    }

    // The first two stages are both Optional.map. When storage has already
    // proved absence, run these no-ops inline. Keep upgrades, parsing and the
    // subsequent main-thread load on their original executors.
    @WrapOperation(method = {"readChunk", "scheduleChunkLoad"}, require = 2, at = @At(value = "INVOKE",
            target = "Ljava/util/concurrent/CompletableFuture;thenApplyAsync(Ljava/util/function/Function;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;",
            ordinal = 0))
    private <T, U> CompletableFuture<Optional<U>> blindstone$mapRead(CompletableFuture<Optional<T>> read,
            Function<Optional<T>, Optional<U>> map, Executor executor, Operation<CompletableFuture<Optional<U>>> original) {
        return read.thenCompose(data -> data.isEmpty() ? CompletableFuture.completedFuture(map.apply(data))
                : original.call(read, map, executor));
    }

    // Only the ordinary tick call. Explicit save/flush also calls processUnloads
    // and must be allowed to drain. Vanilla still forces work above its queue cap.
    @ModifyArg(method = "tick(Ljava/util/function/BooleanSupplier;)V", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;processUnloads(Ljava/util/function/BooleanSupplier;)V"), index = 0)
    private BooleanSupplier blindstone$paceUnloads(BooleanSupplier vanilla) {
        var runtime = BlindstoneRuntime.get(level.getServer());
        return runtime != null && runtime.limitUnloads(level) ? UnloadBudget.start(vanilla) : vanilla;
    }

    // Eager saves have their own vanilla count and time limits.
    @ModifyArg(method = "processUnloads", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;saveChunksEagerly(Ljava/util/function/BooleanSupplier;)V"), index = 0)
    private BooleanSupplier blindstone$preserveSaveBudget(BooleanSupplier budget) {
        return UnloadBudget.forSaving(budget);
    }

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void blindstone$refreshBeforeTracking(CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get(level.getServer());
        if (runtime == null) return;
        boolean first = runtime.trackFirst(level);
        if (first) blindstone$pair(runtime);
        runtime.refresh(level);
        if (!first) blindstone$pair(runtime);
    }

    @Unique
    private void blindstone$pair(BlindstoneRuntime runtime) {
        var players = level.players();
        if (players.isEmpty() || blindstone$rotation.isEmpty()) return;
        try (var pass = runtime.beginTracking(level)) {
            if (pass == null) return;
            long slots = (long) players.size() * blindstone$rotation.size();
            while (slots-- > 0 && !players.isEmpty() && !blindstone$rotation.isEmpty() && pass.step()) {
                int id = blindstone$rotation.firstInt();
                var tracked = (TrackedEntityAccess) entityMap.get(id);
                if (blindstone$playerIndex >= players.size()) blindstone$playerIndex = 0;
                var player = players.get(blindstone$playerIndex++);
                if (blindstone$playerIndex == players.size()) {
                    blindstone$playerIndex = 0;
                    blindstone$rotation.addAndMoveToLast(id);
                }
                if (tracked != null) tracked.blindstone$updatePlayer(player);
            }
            // A complete sweep can still exhaust a viewer's ray allowance on the first row.
            if (slots < 0 && blindstone$rotation.size() > 1 && blindstone$playerIndex == 0)
                blindstone$rotation.addAndMoveToLast(blindstone$rotation.firstInt());
        }
    }
}
