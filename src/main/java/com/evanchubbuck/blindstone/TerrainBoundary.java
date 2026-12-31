package com.evanchubbuck.blindstone;

import java.util.WeakHashMap;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.tags.BlockTags;
import net.minecraft.world.level.block.Blocks;

/** Server-thread terrain horizons. Public air never recursively authorizes connected air.
 * Open valley axes and cliff faces retain their own geological surface.
 * Keys are weak: unload/reload never retains terrain or transfers classification to a new chunk.
 */
public final class TerrainBoundary {
    private static final WeakHashMap<LevelChunk, Entry> CACHE = new WeakHashMap<>();
    private static final class Entry {
        final int[] heights = new int[256];
        Columns boundary;
        final java.util.BitSet dirty = new java.util.BitSet(256);
        Entry() { dirty.set(0, 256); }
    }
    public static void clear() { CACHE.clear(); }
    private TerrainBoundary() { }

    public static void invalidate(LevelChunk chunk, int x, int z) {
        if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryInvalidations++;
        ChunkFilter.invalidate(chunk);
        var entry = CACHE.get(chunk);
        if (entry != null) { entry.dirty.set((z & 15) * 16 + (x & 15)); entry.boundary = null; }
        invalidateNeighbors(chunk);
    }

    /** Heights come only from each column's topmost anchor, so an edit below a known one moves none. */
    public static void invalidate(LevelChunk chunk, int x, int y, int z) {
        var entry = CACHE.get(chunk);
        int index = (z & 15) * 16 + (x & 15);
        if (entry != null && !entry.dirty.get(index) && y < entry.heights[index]) ChunkFilter.invalidate(chunk);
        else invalidate(chunk, x, z);
    }

    /** A published generation owns its array. Invalidation replaces the whole
     * value, so simultaneous light jobs can retain it without copying 256 ints. */
    public static final class Columns {
        private final int[] heights;
        private final int minimum, maximum;
        private Columns(int[] heights) {
            this.heights = heights;
            int low = heights[0], high = low;
            for (int y : heights) {
                low = Math.min(low, y);
                high = Math.max(high, y);
            }
            minimum = low;
            maximum = high;
        }
        public int at(int x, int z) { return heights[(z & 15) * 16 + (x & 15)]; }
        public int minimum() { return minimum; }
        public int maximum() { return maximum; }
    }

    public static int surface(LevelChunk chunk, int x, int z) {
        return columns(chunk).at(x, z);
    }

    public static Columns columns(LevelChunk chunk) {
        var entry = CACHE.computeIfAbsent(chunk, ignored -> new Entry());
        if (entry.boundary == null) {
            long start = com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled ? System.nanoTime() : 0;
            entry.boundary = new Columns(capture(chunk, entry));
            if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryNanos += System.nanoTime()-start;
        }
        else if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryCacheHits++;
        return entry.boundary;
    }

    /** Detached column table for a generation-checked job; never expose the cached mutable array. */
    public static int[] snapshot(LevelChunk chunk) {
        return columns(chunk).heights.clone();
    }

    public static int rawSurface(LevelChunk chunk,int x,int z) {
        var entry=CACHE.computeIfAbsent(chunk,ignored->new Entry());
        return rawHeights(chunk,entry)[(z&15)*16+(x&15)];
    }

    public static int maximum(LevelChunk chunk) {
        return columns(chunk).maximum();
    }

    public static int minimum(LevelChunk chunk) {
        return columns(chunk).minimum();
    }

    public static void invalidateNeighbors(LevelChunk chunk) {
        if (!(chunk.getLevel() instanceof net.minecraft.server.level.ServerLevel level)) return;
        invalidateNeighborhood(level,chunk.getPos());
    }

    public static void invalidateNeighborhood(net.minecraft.server.level.ServerLevel level,net.minecraft.world.level.ChunkPos pos) {
        for(int dz=-1;dz<=1;dz++) for(int dx=-1;dx<=1;dx++) {
            var neighbor=level.getChunkSource().getChunkNow(pos.x()+dx,pos.z()+dz);
            var cached=neighbor==null?null:CACHE.get(neighbor);
            if(cached!=null) cached.boundary=null;
            if(neighbor!=null) ChunkFilter.invalidate(neighbor);
        }
    }

    /** Swapping two anchors, or two states that are neither, cannot move any terrain height. */
    public static boolean isAnchor(net.minecraft.world.level.block.state.BlockState state) {
        return state.is(Blocks.GRASS_BLOCK) || state.is(Blocks.STONE) || state.is(Blocks.DEEPSLATE)
                || state.is(BlockTags.BASE_STONE_OVERWORLD) || state.is(BlockTags.DIRT)
                || state.is(BlockTags.SAND) || state.is(BlockTags.TERRACOTTA)
                || state.is(Blocks.GRAVEL) || state.is(Blocks.SNOW_BLOCK)
                || state.is(Blocks.PACKED_ICE) || state.is(Blocks.BEDROCK);
    }

    private static int[] rawHeights(LevelChunk chunk, Entry entry) {
        int[] heights = entry.heights;
        if (entry.dirty.isEmpty()) return heights;
        // Tag membership depends only on state during this server-thread scan. Keep this
        // cache local so world/tag reloads and later mutations cannot reuse old decisions.
        var classifications = new java.util.IdentityHashMap<net.minecraft.world.level.block.state.BlockState, Boolean>();
        // Recompute only mutated columns. Natural terrain anchors exclude foliage, glass, water
        // and above-ground wooden structures; those stay real above the geological boundary.
        boolean live = chunk.getLevel() instanceof net.minecraft.server.level.ServerLevel level
                    && level.getChunkSource().getChunkNow(chunk.getPos().x(),chunk.getPos().z()) == chunk;
        for (int index = entry.dirty.nextSetBit(0); index >= 0; index = entry.dirty.nextSetBit(index + 1)) {
            if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryScans++;
            int x = index & 15, z = index >> 4;
            heights[index] = chunk.getMinY() - 1;
            // The maintained WORLD_SURFACE height is only an upper bound: foliage, buildings
            // and fluids above rock still need classification. Detached test chunks can mutate
            // section palettes directly, so do not trust their optional heightmap.
            int top = live ? Math.min(chunk.getMaxY(), chunk.getHeight(
                    net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE,x,z)+1) : chunk.getMaxY();
            for (int y = top; y >= chunk.getMinY(); y--) {
                var section = chunk.getSection(chunk.getSectionIndex(y));
                // Empty sections cannot contain a geological anchor. Skip their full vertical
                // span before touching palettes/tags; cold columns otherwise walk world height.
                if (section.hasOnlyAir()) { y = (y & ~15); continue; }
                if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryCellReads++;
                var state = section.getBlockState(x, y & 15, z);
                if (state.isAir()) continue;
                Boolean anchor = classifications.get(state);
                if (anchor == null) {
                    if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled)
                        com.evanchubbuck.blindstone.diagnostics.WorkMetrics.boundaryClassifications++;
                    anchor = isAnchor(state);
                    classifications.put(state, anchor);
                }
                if (anchor) {
                    heights[index] = y;
                    break;
                }
            }
        }
        entry.dirty.clear();
        return heights;
    }

    private static int[] capture(LevelChunk chunk, Entry entry) {
        int[] heights=rawHeights(chunk,entry);
        int[][] neighbors=new int[9][];
        boolean live=false;
        neighbors[4]=heights;
        if(chunk.getLevel() instanceof net.minecraft.server.level.ServerLevel level
                && level.getChunkSource().getChunkNow(chunk.getPos().x(),chunk.getPos().z())==chunk) {
            live=true;
            for(int dz=-1;dz<=1;dz++) for(int dx=-1;dx<=1;dx++) {
                if(dx==0&&dz==0) continue;
                var neighbor=level.getChunkSource().getChunkNow(chunk.getPos().x()+dx,chunk.getPos().z()+dz);
                if(neighbor!=null) neighbors[(dz+1)*3+dx+1]=rawHeights(neighbor,CACHE.computeIfAbsent(neighbor,ignored->new Entry()));
            }
        }
        return closeHeights(neighbors, live ? chunk.getMaxY() : Integer.MIN_VALUE);
    }

    // Dilation and erosion each depend on two columns in either direction.
    // Evaluate the intermediate 20x20 field before cropping to this chunk.
    static int[] closeHeights(int[][] neighbors, int missing) {
        int[] heights = neighbors[4];
        int[] raw = new int[24 * 24];
        for (int z = -4; z < 20; z++) for (int x = -4; x < 20; x++) {
            int[] tile = neighbors[4 + (z >> 4) * 3 + (x >> 4)];
            raw[(z + 4) * 24 + x + 4] = tile == null ? missing : tile[(z & 15) * 16 + (x & 15)];
        }
        int[] scratch = new int[24 * 20];
        int[] closed = new int[256];
        window(raw, scratch, 24, 24, true, true);
        window(scratch, raw, 20, 24, false, true);
        window(raw, scratch, 20, 20, true, false);
        window(scratch, closed, 16, 20, false, false);

        // An open valley axis must remain exterior. Compute the lowest of
        // the four 16-block horizons, including across loaded chunk seams.
        int[] horizons = scratch;
        java.util.Arrays.fill(horizons, Integer.MAX_VALUE);
        int[] adjacent = new int[16];
        for (int line = 0; line < 16; line++) {
            horizon(heights, neighbors[3], missing, line * 16, 1, adjacent, horizons);
            horizon(heights, neighbors[5], missing, line * 16 + 15, -1, adjacent, horizons);
            horizon(heights, neighbors[1], missing, line, 16, adjacent, horizons);
            horizon(heights, neighbors[7], missing, line + 240, -16, adjacent, horizons);
        }
        for (int i = 0; i < 256; i++) closed[i] = Math.max(closed[i], horizons[i]);
        return closed;
    }

    /** Valid five-cell windows, shrinking the selected axis by four. */
    private static void window(int[] input, int[] output, int width, int height, boolean horizontal, boolean maximum) {
        int step = horizontal ? 1 : width;
        int outWidth = horizontal ? width - 4 : width;
        int outHeight = horizontal ? height : height - 4;
        for (int z = 0; z < outHeight; z++) for (int x = 0; x < outWidth; x++) {
            int start = z * width + x;
            int value = input[start];
            for (int i = 1; i < 5; i++) {
                int next = input[start + step * i];
                value = maximum ? Math.max(value, next) : Math.min(value, next);
            }
            output[z * outWidth + x] = value;
        }
    }

    // In traversal order, the ray covers the current prefix [0,i] and the
    // neighboring suffix [i,15]. Each prefix/suffix maximum is computed once.
    private static void horizon(int[] current, int[] neighbor, int missing, int start, int step,
                                int[] suffix, int[] horizons) {
        int far = Integer.MIN_VALUE;
        for (int i = 15; i >= 0; i--) {
            far = Math.max(far, neighbor == null ? missing : neighbor[start + i * step]);
            suffix[i] = far;
        }
        int near = Integer.MIN_VALUE;
        for (int i = 0, index = start; i < 16; i++, index += step) {
            near = Math.max(near, current[index]);
            horizons[index] = Math.min(horizons[index], Math.max(near, suffix[i]));
        }
    }
}
