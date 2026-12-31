package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.FlatTerrain;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import net.minecraft.core.Holder;
import net.minecraft.server.level.WorldGenRegion;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeManager;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.levelgen.FlatLevelSource;
import net.minecraft.world.level.levelgen.RandomState;
import net.minecraft.world.level.levelgen.blending.Blender;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(FlatLevelSource.class)
public abstract class FlatLevelSourceMixin {
    @Inject(method = "buildTerrain", at = @At("HEAD"), cancellable = true)
    private void blindstone$fillLayers(ChunkAccess chunk, Blender blender, RandomState random,
            StructureManager structures, BiomeManager biomes, WorldGenRegion region, Set<Holder<Biome>> possible,
            CallbackInfoReturnable<CompletableFuture<ChunkAccess>> result) {
        var generator = (FlatLevelSource) (Object) this;
        if (generator.getClass() == FlatLevelSource.class && region != null && blender.isEmpty()
                && FlatTerrain.fill(chunk, generator.settings().getLayers(), region.getLevel().palettedContainerFactory()))
            result.setReturnValue(CompletableFuture.completedFuture(chunk));
    }
}
