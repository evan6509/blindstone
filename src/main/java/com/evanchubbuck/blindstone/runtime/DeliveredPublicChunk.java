package com.evanchubbuck.blindstone.runtime;

import java.lang.ref.WeakReference;
import java.util.Arrays;
import java.util.List;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;

/** Evidence for redundant internal refreshes. Never keeps evicted packet data alive.
 * The caller excludes chunks with block entities or private discoveries. */
final class DeliveredPublicChunk {
    private final WeakReference<ClientboundLevelChunkPacketData> blocks;
    private final WeakReference<ClientboundLightUpdatePacketData> light;

    DeliveredPublicChunk(ClientboundLevelChunkWithLightPacket packet) {
        blocks = new WeakReference<>(packet.chunkData());
        light = new WeakReference<>(packet.lightData());
    }

    boolean matches(ClientboundLevelChunkWithLightPacket next) {
        var previous = blocks.get();
        var lighting = light.get();
        return previous != null && lighting != null && sameBlocks(previous, next.chunkData())
                && sameLight(lighting, next.lightData());
    }

    private static boolean sameBlocks(ClientboundLevelChunkPacketData a, ClientboundLevelChunkPacketData b) {
        if (a == b) return true;
        var heights = b.getHeightmaps();
        if (a.getHeightmaps().size() != heights.size()) return false;
        for (var entry : a.getHeightmaps().entrySet())
            if (!Arrays.equals(entry.getValue(), heights.get(entry.getKey()))) return false;
        var left = a.getReadBuffer();
        var right = b.getReadBuffer();
        try {
            return left.equals(right);
        } finally {
            left.release();
            right.release();
        }
    }

    private static boolean sameLight(ClientboundLightUpdatePacketData a, ClientboundLightUpdatePacketData b) {
        return a == b || (a.skyYMask().equals(b.skyYMask()) && a.blockYMask().equals(b.blockYMask())
                && a.emptySkyYMask().equals(b.emptySkyYMask()) && a.emptyBlockYMask().equals(b.emptyBlockYMask())
                && sameLayers(a.skyUpdates(), b.skyUpdates()) && sameLayers(a.blockUpdates(), b.blockUpdates()));
    }

    private static boolean sameLayers(List<byte[]> a, List<byte[]> b) {
        if (a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) if (!Arrays.equals(a.get(i), b.get(i))) return false;
        return true;
    }
}
