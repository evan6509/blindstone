package com.evanchubbuck.blindstone;

import com.evanchubbuck.blindstone.config.BlindstoneConfig;
import com.evanchubbuck.blindstone.network.FilteredLight;
import com.evanchubbuck.blindstone.network.PacketFilter;
import io.netty.buffer.Unpooled;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.game.ClientboundBlockEntityDataPacket;
import net.minecraft.network.protocol.game.ClientboundBlockEventPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * Replay decoded packets with vanilla's chunk replacement routine on detached chunks.
 * This checks the data available to a client. It does not run a renderer or a client profiler.
 */
public final class ClientChunkGameTests {
    @GameTest
    public void concealedWorkshopMatchesEmptyRoomAndSolidRockAcrossSeams(GameTestHelper helper) {
        var level = helper.getLevel();
        var west = ChunkPos.containing(helper.absolutePos(BlockPos.ZERO));
        var east = new ChunkPos(west.x() + 1, west.z());
        // Both the X chunk boundary and the Y section boundary run through the room.
        var origin = new BlockPos(west.getMinBlockX() + 15, 31, west.getMinBlockZ() + 8);
        var policy = BlindstoneConfig.defaults().policyFor(level);
        var outside = new View(level, policy, Set.of());
        var saved = new LinkedHashMap<BlockPos, BlockState>();
        try {
            for (int x = -3; x <= 3; x++) for (int y = -1; y <= 3; y++) for (int z = -2; z <= 2; z++) {
                var pos = origin.offset(x, y, z);
                helper.assertTrue(level.getBlockEntity(pos) == null, "Refuse to replace existing block entities");
                saved.put(pos, level.getBlockState(pos));
                level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2);
            }
            var solid = Map.of(west, outside.encode(west), east, outside.encode(east));
            for (int x = -2; x <= 2; x++) for (int y = 0; y <= 2; y++) for (int z = -1; z <= 1; z++)
                level.setBlock(origin.offset(x, y, z), Blocks.AIR.defaultBlockState(), 2);
            for (var chunk : solid.keySet()) {
                helper.assertTrue(Arrays.equals(solid.get(chunk), outside.encode(chunk)),
                        "A sealed air pocket must match the full rock packet, including light");
            }

            var contents = Map.of(origin.west(), Blocks.CHEST, origin, Blocks.FURNACE,
                    origin.east(), Blocks.HOPPER, origin.east(2), Blocks.OAK_SIGN);
            contents.forEach((pos, block) -> level.setBlock(pos, block.defaultBlockState(), 2));
            var lamp = origin.above();
            level.setBlock(lamp, Blocks.GLOWSTONE.defaultBlockState(), 2);
            level.setBlock(origin.below(), Blocks.DIAMOND_ORE.defaultBlockState(), 2);
            level.setBlock(origin.south(), Blocks.WATER.defaultBlockState(), 2);
            var inside = new View(level, policy, saved.keySet());
            for (var chunk : List.of(west, east)) {
                var receiver = new LevelChunk(level, chunk);
                var hidden = outside.encode(chunk);
                helper.assertTrue(Arrays.equals(solid.get(chunk), hidden),
                        "Hidden workshop must match solid rock in the complete chunk and light payload");
                var dark = receive(receiver, hidden);
                helper.assertTrue(receiver.getBlockEntities().isEmpty(), "Hidden view must instantiate no storage or signs");

                var visible = receive(receiver, inside.encode(chunk));
                helper.assertTrue(receiver.getBlockEntities().size() == 2, "Two authorized block entities per chunk");
                for (var pos : contents.keySet()) {
                    if (!ChunkPos.containing(pos).equals(chunk)) continue;
                    var entity = receiver.getBlockEntities().get(pos);
                    helper.assertTrue(entity != null && entity.getType() == level.getBlockEntity(pos).getType(),
                            "The decoded tag must instantiate the same block entity type as the source");
                }
                var sample = chunk.equals(west) ? lamp : lamp.east();
                helper.assertTrue(blockLight(dark, level, sample) == 0
                        && blockLight(visible, level, sample) == (chunk.equals(west) ? 15 : 14),
                        "Only a revealed lamp may light the adjacent chunk across the seam");
                if (chunk.equals(west)) {
                    helper.assertTrue(receiver.getBlockState(origin.below()).is(Blocks.DIAMOND_ORE)
                            && receiver.getBlockState(origin.south()).is(Blocks.WATER), "Reveal must restore ore and water");
                }

                // A new concealed session must not inherit the other mask through the shared cache.
                var resend = outside.encode(chunk);
                helper.assertTrue(Arrays.equals(hidden, resend), "Revealing to another viewer must not change the hidden payload");
                receive(receiver, resend);
                helper.assertTrue(receiver.getBlockEntities().isEmpty() && receiver.getBlockState(sample).is(Blocks.STONE),
                        "Replacing a loaded view must clear stale block entities, room air and emitters");
            }
            var chest = origin.west();
            var data = ClientboundBlockEntityDataPacket.create(level.getBlockEntity(chest));
            var event = new ClientboundBlockEventPacket(chest, Blocks.CHEST, 1, 1);
            helper.assertTrue(PacketFilter.filter(data, outside) == null && PacketFilter.filter(event, outside) == null
                    && PacketFilter.filter(data, inside) == data && PacketFilter.filter(event, inside) == event,
                    "Only the viewer with the chest may receive its later tag and opening event");
        } finally {
            saved.reversed().forEach((pos, state) -> level.setBlock(pos, state, 2));
        }
        helper.succeed();
    }

    private static ClientboundLevelChunkWithLightPacket receive(LevelChunk receiver, byte[] encoded) {
        var buffer = new RegistryFriendlyByteBuf(Unpooled.wrappedBuffer(encoded), receiver.getLevel().registryAccess());
        try {
            var packet = ClientboundLevelChunkWithLightPacket.STREAM_CODEC.decode(buffer);
            if (buffer.isReadable() || !receiver.getPos().equals(new ChunkPos(packet.x(), packet.z())))
                throw new IllegalStateException("Invalid chunk packet framing or coordinates");
            receiver.replaceWithPacketData(packet.x(), packet.z(), packet.chunkData());
            return packet;
        } finally {
            buffer.release();
        }
    }

    private static int blockLight(ClientboundLevelChunkWithLightPacket packet, ServerLevel level, BlockPos pos) {
        int section = (pos.getY() >> 4) - level.getMinSectionY() + 1;
        var mask = packet.lightData().blockYMask();
        if (!mask.get(section)) return 0;
        var layer = new DataLayer(packet.lightData().blockUpdates().get(mask.get(0, section).cardinality()));
        return layer.get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    // The two masks isolate packet behavior from sight evaluation, tested separately.
    private record View(ServerLevel level, ConcealmentPolicy policy, Set<BlockPos> cells) implements PacketFilter.Context {
        public boolean isAuthorized(BlockPos pos) { return cells.contains(pos); }
        public boolean isEntityVisible(int id) { return false; }

        public Map<Integer, SectionVisibility> masks(ChunkPos chunk) {
            var sections = new HashMap<Integer, BitSet>();
            for (var pos : cells) if (chunk.equals(ChunkPos.containing(pos))) {
                sections.computeIfAbsent(pos.getY() >> 4, ignored -> new BitSet())
                        .set(SectionVisibility.index(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15));
            }
            var result = new HashMap<Integer, SectionVisibility>();
            sections.forEach((y, bits) -> result.put(y, SectionVisibility.from(bits)));
            return result;
        }

        byte[] encode(ChunkPos pos) {
            var source = level.getChunk(pos.x(), pos.z());
            var light = FilteredLight.begin(pos, this);
            for (int i = 0; !light.isDone() && i < 1000; i++) light.step(65536, 5_000_000);
            var packet = new ClientboundLevelChunkWithLightPacket(pos.x(), pos.z(),
                    ChunkFilter.snapshotCached(source, policy, masks(pos)), light.result());
            var buffer = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
            try {
                ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(buffer, packet);
                byte[] encoded = new byte[buffer.readableBytes()];
                buffer.readBytes(encoded);
                return encoded;
            } finally {
                buffer.release();
            }
        }
    }
}
