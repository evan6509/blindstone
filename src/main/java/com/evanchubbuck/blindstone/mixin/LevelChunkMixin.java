package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(LevelChunk.class)
public abstract class LevelChunkMixin {
    @Inject(method = "setBlockState", at = @At("RETURN"))
    private void blindstone$invalidateGeometry(BlockPos pos, BlockState state, int flags,
            CallbackInfoReturnable<BlockState> callback) {
        var chunk = (LevelChunk) (Object) this;
        if (!(chunk.getLevel() instanceof ServerLevel level)) return;
        var previous = callback.getReturnValue();
        // Null normally means nothing changed. It is also returned when the old block's removal
        // hook replaced this one, and that nested write did not see the original state.
        if (previous == null && chunk.getBlockState(pos) == state) return;
        if (previous != null && com.evanchubbuck.blindstone.TerrainBoundary.isAnchor(previous)
                == com.evanchubbuck.blindstone.TerrainBoundary.isAnchor(chunk.getBlockState(pos)))
            com.evanchubbuck.blindstone.ChunkFilter.invalidate(chunk);
        else com.evanchubbuck.blindstone.TerrainBoundary.invalidate(chunk, pos.getX(), pos.getY(), pos.getZ());
        var runtime = BlindstoneRuntime.get(level.getServer());
        if (runtime != null) runtime.geometryChanged(level, pos, previous);
    }
}
