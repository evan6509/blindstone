package com.evanchubbuck.blindstone;

import java.util.List;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.ProtoChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;

/** Materialize solid flat layers only on pristine, exclusively owned terrain-generation chunks. */
public final class FlatTerrain {
    private FlatTerrain() {}

    public static boolean fill(ChunkAccess chunk, List<BlockState> layers, PalettedContainerFactory factory) {
        if (chunk.getClass() != ProtoChunk.class || chunk.getPersistedStatus() != ChunkStatus.BIOMES
                || chunk.isUpgrading() || chunk.isOldNoiseGeneration() || (chunk.getMinY() & 15) != 0
                || !chunk.getHeightmaps().isEmpty()) return false;
        int height = Math.min(layers.size(), chunk.getHeight());
        if (height < 16) return false;
        // Validate every layer and section before changing anything. Null layers
        // represent deferred features in FlatLevelGeneratorSettings.
        for (int i = 0; i < height; i++) {
            var state = layers.get(i);
            if (state == null || state.hasBlockEntity() || !state.getFluidState().isEmpty()
                    || !Heightmap.Types.OCEAN_FLOOR_WG.isOpaque().test(state)
                    || !Heightmap.Types.WORLD_SURFACE_WG.isOpaque().test(state)) return false;
        }
        var sections = chunk.getSections();
        for (var section : sections) if (!section.hasOnlyAir()) return false;
        for (int base = 0; base < height; base += 16) {
            int index = base >> 4;
            var section = sections[index];
            var first = layers.get(base);
            int end = Math.min(height, base + 16);
            int y = base + 1;
            while (y < end && first == layers.get(y)) y++;
            if (y == base + 16) {
                // Single-valued palettes need no per-block storage. Keep this
                // section's real biomes and let vanilla compute all counters.
                sections[index] = new LevelChunkSection(
                        new PalettedContainer<>(first, factory.blockStatesStrategy()), section.getBiomes());
            } else {
                for (y = base; y < end; y++) {
                    var state = layers.get(y);
                    for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++)
                        section.setBlockState(x, y - base, z, state);
                }
            }
        }
        // All columns start empty and end at the same solid top. Later generation
        // stages still prime the other heightmaps and run features and lighting.
        int top = chunk.getMinY() + height - 1;
        var surface = layers.get(height - 1);
        for (var type : ChunkStatus.BIOMES.heightmapsAfter()) {
            var map = chunk.getOrCreateHeightmapUnprimed(type);
            for (int x = 0; x < 16; x++) for (int z = 0; z < 16; z++) map.update(x, top, z, surface);
        }
        return true;
    }
}
