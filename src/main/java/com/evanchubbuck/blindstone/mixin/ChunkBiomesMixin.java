package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.ChunkFilter;
import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ChunkAccess.class)
public abstract class ChunkBiomesMixin {
    @Inject(method = "fillBiomesFromNoise", at = @At("RETURN"))
    private void blindstone$invalidateBiomes(CallbackInfo callback) {
        if ((Object)this instanceof LevelChunk chunk && chunk.getLevel() instanceof ServerLevel level
                && level.getServer().isSameThread()) {
            ChunkFilter.invalidate(chunk);
            var runtime = BlindstoneRuntime.get(level.getServer());
            if (runtime != null) runtime.biomesChanged(level, chunk.getPos());
        }
    }
}
