package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import java.util.List;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkMap.class)
public abstract class ChunkMapMixin {
    @Shadow @Final private ServerLevel level;
    @Shadow @Final private Int2ObjectMap<?> entityMap;
    @Unique private long blindstone$trackingCursor;

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void blindstone$refreshBeforeTracking(CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get(level.getServer());
        if (runtime == null) return;
        runtime.refresh(level);
        // Vanilla normally refreshes pairing only when sections change. Visibility can change in place.
        if (level.players().isEmpty() || entityMap.isEmpty()) return;
        try (var pass = runtime.beginTracking(level)) {
            if (pass == null) return;
            var players = List.copyOf(level.players());
            var entities = List.copyOf(entityMap.values());
            long slots = (long) entities.size() * players.size();
            for (long visited = 0; visited < slots && pass.step(); visited++) {
                long slot = Math.floorMod(blindstone$trackingCursor++, slots);
                var tracked = (TrackedEntityAccess) entities.get((int) (slot / players.size()));
                // Player visibility is entirely vanilla. Skip the rest of this row.
                if (tracked.blindstone$entity() instanceof net.minecraft.world.entity.player.Player) {
                    long skip = Math.min(slots - visited - 1, players.size() - 1 - slot % players.size());
                    blindstone$trackingCursor += skip;
                    visited += skip;
                    continue;
                }
                tracked.blindstone$updatePlayer(players.get((int) (slot % players.size())));
            }
        }
    }
}
