package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.PlayerTicketUpdates;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import java.util.concurrent.Executor;
import net.minecraft.server.level.ChunkTracker;
import net.minecraft.world.level.ChunkPos;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.server.level.DistanceManager$PlayerTicketTracker")
public abstract class PlayerTicketTrackerMixin extends ChunkTracker {
    private PlayerTicketTrackerMixin(int levels, int expected, int queued) {
        super(levels, expected, queued);
    }

    // Only this tracker issues PLAYER_LOADING tickets. Distances beyond the
    // largest requested view have never been eligible. Unit edge costs mean
    // a shortest path to any eligible position stays inside this frontier.
    @Unique private int blindstone$radius;
    @Unique private final LongOpenHashSet blindstone$boundary = new LongOpenHashSet();

    @Override
    protected int computeLevelFromNeighbor(long from, long to, int distance) {
        if (from != ChunkPos.INVALID_CHUNK_POS && distance >= blindstone$radius) return levelCount - 1;
        return super.computeLevelFromNeighbor(from, to, distance);
    }

    @Inject(method = "onLevelChange(JII)V", at = @At("HEAD"))
    private void blindstone$rememberBoundary(long key, int before, int after, CallbackInfo ci) {
        if (before == blindstone$radius) blindstone$boundary.remove(key);
        if (after == blindstone$radius) blindstone$boundary.add(key);
    }

    @Inject(method = "updateViewDistance", at = @At("RETURN"))
    private void blindstone$expand(int requested, CallbackInfo ci) {
        if (requested <= blindstone$radius) return;
        int old = blindstone$radius;
        blindstone$radius = requested;
        // Edge checks only enqueue updates. The next normal distance pass
        // expands the existing graph with the same sources and priorities.
        var it = blindstone$boundary.iterator();
        while (it.hasNext()) checkNeighborsAfterUpdate(it.nextLong(), old, true);
        blindstone$boundary.clear();
    }

    @Unique private final PlayerTicketUpdates blindstone$updates = new PlayerTicketUpdates();

    @WrapOperation(method = {"lambda$onLevelChange$0", "lambda$onLevelChange$4"}, require = 2,
            at = @At(value = "INVOKE", target = "Ljava/util/concurrent/Executor;execute(Ljava/lang/Runnable;)V"))
    private void blindstone$groupUpdates(Executor server, Runnable change, Operation<Void> original) {
        blindstone$updates.submit(task -> original.call(server, task), change);
    }
}
