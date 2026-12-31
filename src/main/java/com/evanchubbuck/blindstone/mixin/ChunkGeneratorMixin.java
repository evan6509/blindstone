package com.evanchubbuck.blindstone.mixin;

import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.FixedBiomeSource;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.ChunkGenerator;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkGenerator.class)
public abstract class ChunkGeneratorMixin {
    // A fresh section can already have the single requested biome. Vanilla
    // FlatLevelSource uses the fixed resolver without decorating its output.
    @Inject(method = "createBiomes", at = @At("HEAD"), cancellable = true)
    private void blindstone$reuseUniformBiomes(RandomState state, Blender blender, StructureManager structures,
            ChunkAccess chunk, CallbackInfoReturnable<CompletableFuture<ChunkAccess>> result) {
        if (((Object) this).getClass() != FlatLevelSource.class || chunk.getClass() != ProtoChunk.class
                || !blender.isEmpty() || chunk.isUpgrading() || chunk.isOldNoiseGeneration()) return;
        var source = ((FlatLevelSource) (Object) this).getBiomeSource();
        if (source.getClass() != FixedBiomeSource.class) return;
        var biome = ((FixedBiomeSource) source).getNoiseBiome(0, 0, 0);
        for (var section : chunk.getSections()) {
            var palette = section.getBiomes();
            if (palette.bitsPerEntry() != 0 || palette.get(0, 0, 0) != biome) return;
        }
        result.setReturnValue(CompletableFuture.completedFuture(chunk));
    }
}
