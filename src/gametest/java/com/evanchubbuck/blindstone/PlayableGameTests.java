package com.evanchubbuck.blindstone;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import io.netty.buffer.Unpooled;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.server.level.ChunkHolder;
import net.minecraft.server.level.DistanceManager;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.BrandPayload;
import net.minecraft.network.protocol.game.ClientboundBlockChangedAckPacket;
import net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket;
import net.minecraft.network.protocol.game.ServerboundPlayerActionPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket;
import net.minecraft.network.protocol.game.ClientboundChunkBatchStartPacket;
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.levelgen.Heightmap;
import org.slf4j.LoggerFactory;

/** Actual transformed send/defer/reconstruct/publish pipeline with decoded vanilla output. */
public final class PlayableGameTests {
    @GameTest
    public void angledMiningRequiresAnOpenSightPathAtDelivery(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 20);
            for (int y = -1; y <= 3; y++) for (int z = -5; z <= 5; z++) for (int x = -5; x <= 5; x++) {
                boolean inside = y >= 0 && y <= 2 && Math.abs(x) <= 3 && Math.abs(z) <= 3;
                terrain.put(origin.offset(x,y,z), (inside ? Blocks.AIR : Blocks.STONE).defaultBlockState());
            }
            var wall = origin.offset(4,1,2);
            var ore = wall.east();
            terrain.put(wall, Blocks.GRANITE.defaultBlockState());
            terrain.put(ore, Blocks.DIAMOND_ORE.defaultBlockState());
            try (var miner = new Viewer(helper, origin); var observer = new Viewer(helper, origin.atY(200))) {
                var viewers = List.of(miner, observer);
                viewers.forEach(v -> v.connection.send(v.source()));
                drive(helper, settings.runtime, viewers, () -> !miner.chunks().isEmpty() && !observer.chunks().isEmpty()
                        && block(helper.getLevel(), miner.chunks().getLast(), wall).is(Blocks.GRANITE), "angled-wall");
                helper.assertTrue(block(helper.getLevel(), miner.chunks().getLast(), ore).is(Blocks.STONE), "Ore starts concealed");
                terrain.put(wall, Blocks.AIR.defaultBlockState());
                terrain.put(wall, Blocks.GRANITE.defaultBlockState());
                benchmarkTick(helper, settings.runtime, viewers);
                helper.assertTrue(!receivedOre(miner, ore), "Closing before refresh cancels the discovery");
                miner.history.clear();
                settings.runtime.beginTick();
                helper.assertTrue(miner.player.gameMode.destroyBlock(wall), "Expected a successful break");
                miner.pump();
                helper.assertTrue(miner.history.stream().anyMatch(p -> p instanceof ClientboundBlockUpdatePacket update
                        && update.getPos().equals(wall) && update.getBlockState().isAir()),
                        "Known wall changes must arrive before another player's packet can block the queue");
                helper.assertTrue(receivedOre(miner, ore), "A visible face must arrive as a direct block update");
                settings.runtime.refresh(helper.getLevel());
                observer.pump();
                helper.assertTrue(!receivedOre(observer, ore), "The distant viewer receives no discovery");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void ticketDistancesFollowPlayersAndViewGrowth(GameTestHelper helper) throws Exception {
        class Distances extends DistanceManager {
            Distances() { super(new net.minecraft.world.level.TicketStorage(), ignored -> {}, ignored -> {}); }
            protected boolean isChunkToRemove(long key) { return false; }
            protected ChunkHolder getChunk(long key) { return null; }
            protected ChunkHolder updateChunkScheduling(long key, int level, ChunkHolder old, int prior) {
                throw new AssertionError("No live world scheduling in this fixture");
            }
            void radius(int size) { updatePlayerTickets(size); }
        }
        var manager = new Distances();
        var field = DistanceManager.class.getDeclaredField("playerTicketManager");
        field.setAccessible(true);
        var tracker = field.get(manager);
        var run = tracker.getClass().getDeclaredMethod("runAllUpdates");
        run.setAccessible(true);
        var mapField = tracker.getClass().getSuperclass().getDeclaredField("chunks");
        mapField.setAccessible(true);
        var distances = (it.unimi.dsi.fastutil.longs.Long2ByteMap) mapField.get(tracker);
        var a = SectionPos.of(-3, 0, 2);
        var b = SectionPos.of(4, 0, -1);
        var c = SectionPos.of(11, 0, 1);
        try (var one = new Viewer(helper, center(helper, 200)); var two = new Viewer(helper, center(helper, 200))) {
            manager.radius(4);
            manager.addPlayer(a, one.player);
            manager.addPlayer(b, two.player);
            run.invoke(tracker);
            checkDistances(helper, distances, 4, a, b);
            manager.radius(8);
            run.invoke(tracker);
            checkDistances(helper, distances, 8, a, b);
            manager.radius(3);
            manager.removePlayer(b, two.player);
            manager.addPlayer(c, two.player);
            run.invoke(tracker);
            checkDistances(helper, distances, 8, a, c);
            manager.removePlayer(a, one.player);
            manager.radius(12);
            run.invoke(tracker);
            checkDistances(helper, distances, 12, c);
            manager.removePlayer(c, two.player);
            run.invoke(tracker);
            helper.assertTrue(distances.isEmpty(), "Leaving the world must retire every tracked distance");
        }
        helper.succeed();
    }

    private static void checkDistances(GameTestHelper helper, it.unimi.dsi.fastutil.longs.Long2ByteMap actual,
            int radius, SectionPos... players) {
        var expected = new it.unimi.dsi.fastutil.longs.Long2ByteOpenHashMap();
        for (var player : players) for (int x = -radius; x <= radius; x++) for (int z = -radius; z <= radius; z++) {
            long key = ChunkPos.pack(player.x() + x, player.z() + z);
            int distance = Math.max(Math.abs(x), Math.abs(z));
            expected.put(key, (byte) Math.min(distance, expected.getOrDefault(key, (byte) 127)));
        }
        helper.assertTrue(actual.equals(expected), "Exact nearest-player distances through radius " + radius);
    }

    @GameTest
    public void landingBatchKeepsOtherChunksQueuedAndConcealsOre(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var landing = center(helper, 200);
            var ore = landing.atY(20);
            terrain.put(ore, Blocks.DIAMOND_ORE.defaultBlockState());
            var level = helper.getLevel();
            var chunk = level.getChunkAt(landing);
            var neighbor = level.getChunkAt(landing.east(16));
            var origin = landing.west(128);
            try (var viewer = new Viewer(helper, origin)) {
                viewer.connection.send(viewer.source());
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "before-landing");
                viewer.history.clear();
                viewer.player.connection.teleport(landing.getX()+0.5, 200, landing.getZ()+0.5, 0, 0);
                // This embedded player has no ChunkMap tracking pass. Simulate
                // vanilla dropping the origin before the distant landing batch.
                viewer.connection.send(new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(
                        ChunkPos.containing(origin)));
                var sender = viewer.player.connection.chunkSender;
                sender.markChunkPendingToSend(neighbor);
                sender.sendNextChunks(viewer.player);
                helper.assertTrue(sender.isPending(neighbor.getPos().pack()) && !settings.runtime.chunkBacklogged(viewer.player),
                        "A neighbor must not start a batch while the landing is still unavailable");
                sender.markChunkPendingToSend(chunk);
                viewer.player.setChunkTrackingView(net.minecraft.server.level.ChunkTrackingView.of(chunk.getPos(), 2));
                settings.runtime.beginTick();
                settings.runtime.sendReadyArrivals();
                helper.assertTrue(settings.runtime.usedSenderTurn(viewer.player), "A ready landing uses the normal sender turn");
                settings.runtime.refresh(level);
                sender.sendNextChunks(viewer.player);
                viewer.pump();
                helper.assertTrue(!sender.isPending(chunk.getPos().pack()) && sender.isPending(neighbor.getPos().pack()),
                        "Only the sendable destination can leave the pending set");
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "landing");
                var packets = viewer.chunks();
                var coords = packets.stream().map(c -> new ChunkPos(c.x(), c.z())).toList();
                var target = chunk.getPos();
                var frames = viewer.history.stream().map(packet -> packet instanceof ClientboundLevelChunkWithLightPacket c
                        ? new ChunkPos(c.x(), c.z()).toString() : packet.getClass().getSimpleName()).toList();
                helper.assertTrue(coords.contains(target), "Missing destination " + target + " in " + frames);
                for (var packet : packets) if (packet.x() == target.x() && packet.z() == target.z())
                    helper.assertTrue(block(level, packet, ore).is(Blocks.STONE), "Ore leaked at " + ore + " in " + frames);
                helper.assertTrue(!settings.runtime.awaitingArrival(viewer.player), "Landing still pending after " + frames);
                helper.assertTrue(packets.size() == 1, "Expected a single destination " + target + " in " + frames);
                helper.assertTrue(viewer.history.stream().filter(ClientboundChunkBatchStartPacket.class::isInstance).count() == 1
                        && viewer.history.stream().filter(packet -> packet instanceof ClientboundChunkBatchFinishedPacket end
                        && end.batchSize() == 1).count() == 1, "Expected a single one-chunk batch in " + frames);
                sender.onChunkBatchReceivedByClient(4);
                settings.runtime.beginTick();
                sender.sendNextChunks(viewer.player);
                drive(helper, settings.runtime, List.of(viewer), () -> last(viewer, neighbor.getPos()) != null, "after-landing");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void coldArrivalCoalescesAndBoundsTemporaryNeighborhoods(GameTestHelper helper) throws Exception {
        var level = helper.getLevel();
        var chunks = level.getChunkSource();
        var tickets = level.getDataStorage().computeIfAbsent(net.minecraft.world.level.TicketStorage.TYPE);
        var type = net.minecraft.server.level.TicketType.PLAYER_SPAWN;
        var origin = center(helper, 80);
        var cold = ChunkPos.containing(origin.offset(16384, 0, -16384));
        var second = new ChunkPos(cold.x() + 32, cold.z());
        var third = new ChunkPos(cold.x() + 64, cold.z());
        helper.assertTrue(tickets.getTickets(cold.pack()).isEmpty() && tickets.getTickets(second.pack()).isEmpty()
                && tickets.getTickets(third.pack()).isEmpty(),
                "The cold fixture must start without tickets");
        try (var settings = new Settings(helper); var viewer = new Viewer(helper, origin)) {
            settings.runtime.beginTick();
            var listener = viewer.player.connection;
            listener.teleport(origin.getX(), 80, origin.getZ(), 0, 0);
            listener.teleport(cold.x() * 16 + 0.5, 80, cold.z() * 16 + 0.5, 0, 0);
            viewer.pump();
            var added = tickets.getTickets(cold.pack());
            helper.assertTrue(added.size() == 1 && added.getFirst().getType() == type
                    && added.getFirst().getTicketLevel() == net.minecraft.server.level.ChunkLevel.byStatus(
                            net.minecraft.server.level.FullChunkStatus.FULL) - 1,
                    "A warm correction must leave room for the first cold destination and its neighbors");
            helper.assertTrue(type.doesLoad() && !type.doesSimulate() && !type.persist() && type.timeout() == 20,
                    "Arrival work must expire without forcing simulation or persistence");
            helper.assertTrue(chunks.getChunkNow(cold.x(), cold.z()) == null && viewer.chunks().isEmpty(),
                    "Position dispatch must neither wait for generation nor send an unfiltered chunk");
            listener.teleport(cold.x() * 16 + 1.5, 80, cold.z() * 16 + 1.5, 0, 0);
            listener.teleport(second.x() * 16 + 0.5, 80, second.z() * 16 + 0.5, 0, 0);
            helper.assertTrue(tickets.getTickets(second.pack()).size() == 1, "Duplicate hints leave a slot for another group");
            listener.teleport(third.x() * 16 + 0.5, 80, third.z() * 16 + 0.5, 0, 0);
            helper.assertTrue(tickets.getTickets(third.pack()).isEmpty(), "Cap new destinations per server tick");
        } finally {
            chunks.removeTicketWithRadius(type, cold, 1);
            chunks.removeTicketWithRadius(type, second, 1);
            chunks.removeTicketWithRadius(type, third, 1);
        }
        helper.succeed();
    }

    @GameTest
    public void firstBreakAfterTeleportRechecksOpeningBeforeRoomDelivery(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 20);
            var wall = origin.offset(4, 1, 0);
            var ore = wall.east();
            var other = origin.offset(4, 0, 4);
            for (int y = -1; y <= 2; y++) for (int z = -1; z <= 5; z++) for (int x = -1; x <= 6; x++) {
                boolean corridor = y >= 0 && y <= 1 && z == 0 && x >= 0 && x < 4;
                boolean booth = y >= 0 && y <= 1 && z == 4 && x == 4;
                terrain.put(origin.offset(x, y, z), (corridor || booth ? Blocks.AIR : Blocks.STONE).defaultBlockState());
            }
            terrain.put(ore, Blocks.DIAMOND_ORE.defaultBlockState());
            try (var miner = new Viewer(helper, origin.atY(200)); var neighbor = new Viewer(helper, other.atY(200))) {
                var viewers = List.of(miner, neighbor);
                viewers.forEach(v -> v.connection.send(v.source()));
                drive(helper, settings.runtime, viewers, () -> viewers.stream().allMatch(v -> !v.chunks().isEmpty()),
                        "before-first-break");
                for (var v : viewers) {
                    var dest = v == miner ? origin : other;
                    v.player.setPos(dest.getX() + 0.5, dest.getY(), dest.getZ() + 0.5);
                    var pose = new net.minecraft.world.entity.PositionMoveRotation(v.player.position(),
                            net.minecraft.world.phys.Vec3.ZERO, 0, 0);
                    v.connection.send(new net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket(
                            1, pose, java.util.Set.of()));
                    v.history.clear();
                }
                // The client holds the chunk, but the correction reset its discovery mask.
                // Even when writes are batched, a later teleport confirmation must not delay the ore.
                miner.player.connection.suspendFlushing();
                try {
                    settings.runtime.beginTick();
                    helper.assertTrue(miner.player.gameMode.destroyBlock(wall), "Server rejected the test break");
                    for (var viewer : viewers) viewer.pump();
                    helper.assertTrue(miner.history.stream().anyMatch(p -> p instanceof ClientboundBlockUpdatePacket update
                            && update.getPos().equals(wall) && update.getBlockState().isAir()),
                            "First break needs the open wall without waiting for room lighting");
                    helper.assertTrue(receivedOre(miner, ore), "The reveal must reach the wire before the next inbound packet");
                } finally {
                    miner.player.connection.resumeFlushing();
                }
                settings.runtime.refresh(helper.getLevel());
                neighbor.pump();
                helper.assertTrue(!receivedOre(neighbor, ore) && neighbor.history.stream().noneMatch(p ->
                        p instanceof ClientboundBlockUpdatePacket update && update.getPos().equals(wall)
                                && update.getBlockState().isAir()), "The nearby sealed booth has no line of sight");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void miningAcknowledgementFollowsOnlyFreshPublishedBreak(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 20);
            var wall = origin.offset(4, 1, 0);
            var ore = wall.east();
            for (int y = -1; y <= 2; y++) for (int z = -1; z <= 1; z++) for (int x = -1; x <= 6; x++) {
                boolean tunnel = y >= 0 && y <= 1 && z == 0 && x >= 0 && x < 4;
                terrain.put(origin.offset(x, y, z), (tunnel ? Blocks.AIR : Blocks.STONE).defaultBlockState());
            }
            terrain.put(ore, Blocks.DIAMOND_ORE.defaultBlockState());
            try (var miner = new Viewer(helper, origin)) {
                var listener = miner.player.connection;
                listener.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
                miner.player.getAbilities().instabuild = true;
                miner.connection.send(miner.source());
                drive(helper, settings.runtime, List.of(miner), () -> !miner.chunks().isEmpty(), "mining-ack");
                miner.history.clear();
                var pending = ServerGamePacketListenerImpl.class.getDeclaredField("ackBlockChangesUpTo");
                pending.setAccessible(true);
                var start = ServerboundPlayerActionPacket.Action.START_DESTROY_BLOCK;
                var face = net.minecraft.core.Direction.WEST;
                var runtime = settings.runtime;
                var config = runtime.configuration();
                runtime.beginTick();
                // Model an expensive chunk batch sent after the last dimension refresh.
                // It must exhaust this tick, appear in diagnostics, and leave the next
                // tick's mining work independent of the previous batch.
                var packetCost = BlindstoneRuntime.class.getDeclaredField("packetWorkNanos");
                packetCost.setAccessible(true);
                long late = config.current().settings().budgets().maxWorkNanosPerTick();
                packetCost.setLong(runtime, late);
                helper.assertTrue(!runtime.tryTrackingStep(), "Late packet cost must limit this tick");
                var report = runtime.diagnostics().sanitizedReport(config.current(), config.generation());
                long before = JsonParser.parseString(report).getAsJsonObject().getAsJsonObject("timings")
                        .getAsJsonObject("TICK_WORK").get("totalNanos").getAsLong();
                runtime.beginTick();
                report = runtime.diagnostics().sanitizedReport(config.current(), config.generation());
                long after = JsonParser.parseString(report).getAsJsonObject().getAsJsonObject("timings")
                        .getAsJsonObject("TICK_WORK").get("totalNanos").getAsLong();
                helper.assertTrue(after - before == late && packetCost.getLong(runtime) == 0,
                        "Charge late packet work exactly once, before accepting the next break");
                listener.suspendFlushing();
                try {
                    listener.handlePlayerAction(new ServerboundPlayerActionPacket(start, wall, face, 11));
                    miner.pump();
                    var replies = miner.history.stream().filter(p -> p instanceof ClientboundBlockChangedAckPacket
                            || p instanceof ClientboundBlockUpdatePacket b && (b.getPos().equals(wall)
                            || b.getPos().equals(ore))).toList();
                    helper.assertTrue(replies.size() == 3
                            && replies.get(0) instanceof ClientboundBlockUpdatePacket air && air.getPos().equals(wall)
                            && air.getBlockState().isAir()
                            && replies.get(1) instanceof ClientboundBlockUpdatePacket diamond && diamond.getPos().equals(ore)
                            && diamond.getBlockState().is(Blocks.DIAMOND_ORE)
                            && replies.get(2) instanceof ClientboundBlockChangedAckPacket ack && ack.sequence() == 11,
                            "Expected air, ore, then one acknowledgement before listener tick: " + replies);
                    helper.assertTrue(pending.getInt(listener) == -1, "Connection tick would repeat the acknowledgement");
                } finally {
                    listener.resumeFlushing();
                }
                miner.history.clear();
                listener.handlePlayerAction(new ServerboundPlayerActionPacket(start, wall, face, 12));
                miner.pump();
                helper.assertTrue(pending.getInt(listener) == 12 && miner.history.stream().noneMatch(
                        ClientboundBlockChangedAckPacket.class::isInstance), "A repeat cannot reuse an earlier publication");

                terrain.put(wall, Blocks.STONE.defaultBlockState());
                settings.runtime.beginTick();
                listener.handlePlayerAction(new ServerboundPlayerActionPacket(start, wall, face, 13));
                miner.pump();
                helper.assertTrue(helper.getLevel().getBlockState(wall).isAir() && pending.getInt(listener) == 13
                        && miner.history.stream().noneMatch(ClientboundBlockChangedAckPacket.class::isInstance),
                        "An older prediction must keep the cumulative acknowledgement in the vanilla queue");
            }
        }
        helper.succeed();
    }

    private static boolean receivedOre(Viewer viewer, BlockPos ore) {
        return viewer.history.stream().anyMatch(packet ->
                packet instanceof net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket update
                && update.getPos().equals(ore) && update.getBlockState().is(Blocks.DIAMOND_ORE));
    }

    @GameTest
    public void redundantPublicRefreshKeepsExplicitSendsAndRealEdits(GameTestHelper helper) throws Exception {
        var origin = center(helper, 200);
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel());
                var viewer = new Viewer(helper, origin)) {
            // The viewer's own chunk always has a body safety mask. Use an empty
            // chunk beyond its light halo, away from the GameTest block entity.
            // The test grid moves as tests are added, so a fixed offset can land on a neighbor's.
            var edit = java.util.stream.IntStream.range(0, 16)
                    .mapToObj(n -> origin.offset((4 + n / 4) * (n % 2 == 0 ? 16 : -16), 0, n % 4 < 2 ? 0 : 64))
                    .filter(pos -> helper.getLevel().getChunkAt(pos).getBlockEntities().isEmpty()).findFirst().orElseThrow();
            // Unloaded neighbors would conservatively hide the whole column.
            for (int dz = -1; dz <= 1; dz++) for (int dx = -1; dx <= 1; dx++)
                helper.getLevel().getChunk((edit.getX() >> 4) + dx, (edit.getZ() >> 4) + dz);
            var remote = helper.getLevel().getChunkAt(edit);
            helper.assertTrue(remote.getBlockEntities().isEmpty(), "Expected an empty public fixture");
            var viewers = List.of(viewer);
            viewer.connection.send(viewer.source());
            drive(helper, settings.runtime, viewers, () -> !viewer.chunks().isEmpty(), "public-spawn");
            viewer.history.clear();
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(remote,
                    helper.getLevel().getLightEngine(), null, null));
            drive(helper, settings.runtime, viewers, () -> !viewer.chunks().isEmpty(), "public-original");
            var center = remote.getPos();
            settings.runtime.chunksChanged(helper.getLevel(), new ChunkPos(center.x() + 1, center.z()));
            drive(helper, settings.runtime, viewers, () -> settings.runtime.inspect(viewer.player).contains("queued=0;"),
                    "public-identical");
            helper.assertTrue(viewer.chunks().size() == 1, "Identical public data needs no unsolicited resend");
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(remote,
                    helper.getLevel().getLightEngine(), null, null));
            drive(helper, settings.runtime, viewers, () -> viewer.chunks().size() == 2, "public-explicit");
            terrain.put(edit, Blocks.GLOWSTONE.defaultBlockState());
            drive(helper, settings.runtime, viewers, () -> viewer.chunks().size() > 2, "public-changed");
            helper.assertTrue(block(helper.getLevel(), viewer.chunks().getLast(), edit).is(Blocks.GLOWSTONE),
                    "An actual public change must still reach the viewer");
        }
        helper.succeed();
    }

    @GameTest
    public void positionCorrectionsRetainOnlySettledPublicChunks(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var origin = room(helper, terrain).inside();
            try (var viewer = new Viewer(helper, origin)) {
                var remote = helper.getLevel().getChunkAt(origin.east(64));
                viewer.connection.send(viewer.source());
                viewer.connection.send(new ClientboundLevelChunkWithLightPacket(remote,
                        helper.getLevel().getLightEngine(), null, null));
                drive(helper, settings.runtime, List.of(viewer), () -> viewer.chunks().size() >= 2
                        && settings.runtime.inspect(viewer.player).contains("queued=0;")
                        && block(helper.getLevel(), viewer.chunks().getFirst(), origin).isAir(), "before-correction");
                viewer.history.clear();
                viewer.player.setPos(origin.getX() + 0.5, 200, origin.getZ() + 0.5);
                var pose = new net.minecraft.world.entity.PositionMoveRotation(viewer.player.position(),
                        net.minecraft.world.phys.Vec3.ZERO, 0, 0);
                for (int id = 1; id <= 2; id++) {
                    viewer.connection.send(new net.minecraft.network.protocol.game.ClientboundPlayerPositionPacket(
                            id, pose, java.util.Set.of()));
                    helper.assertTrue(settings.runtime.inspect(viewer.player).contains("queued=1;"),
                            "Only the old private room needs a refresh after each correction");
                }
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "after-correction");
                var concealed = viewer.chunks().getFirst();
                helper.assertTrue(concealed.x() == viewer.player.chunkPosition().x()
                        && block(helper.getLevel(), concealed, origin).is(Blocks.STONE), "The former room must be concealed again");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void oreExposureDeliversOnlyToNearbyDiscoveringViewer(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var ore = center(helper, 161);
            for(int y=-1;y<=1;y++) for(int z=-1;z<=1;z++) for(int x=-1;x<=1;x++)
                terrain.put(ore.offset(x,y,z), Blocks.STONE.defaultBlockState());
            terrain.put(ore, Blocks.DIAMOND_ORE.defaultBlockState());
            try(var explorer = new Viewer(helper,ore.offset(-4,-1,0)); var observer = new Viewer(helper,ore.atY(200))) {
                var viewers = List.of(explorer, observer);
                explorer.connection.send(explorer.source()); observer.connection.send(observer.source());
                drive(helper,settings.runtime,viewers,()->!explorer.chunks().isEmpty()&&!observer.chunks().isEmpty(),"sealed-ore-initial");
                helper.assertTrue(block(helper.getLevel(),explorer.chunks().getLast(),ore).is(Blocks.STONE),"Sealed ore must start hidden");
                helper.assertTrue(block(helper.getLevel(),observer.chunks().getLast(),ore).is(Blocks.STONE),"Distant observer must start hidden");
                terrain.put(ore.west(), Blocks.AIR.defaultBlockState());
                drive(helper,settings.runtime,viewers,()->!explorer.chunks().isEmpty()
                        &&block(helper.getLevel(),explorer.chunks().getLast(),ore).is(Blocks.DIAMOND_ORE),"ore-exposure");
                observer.connection.send(observer.source());
                int before = observer.chunks().size();
                drive(helper,settings.runtime,viewers,()->observer.chunks().size()>before,"ore-observer-resend");
                helper.assertTrue(block(helper.getLevel(),observer.chunks().getLast(),ore).is(Blocks.STONE),"Explorer must not reveal ore to distant observer");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void deterministicProductionBenchmark(GameTestHelper helper) throws Exception {
        var results = new ArrayList<Map<String, Object>>();
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 30);
            for (int y=-3;y<=4;y++) for(int z=-4;z<=4;z++) for(int x=-4;x<=4;x++)
                terrain.put(origin.offset(x,y,z), (Math.abs(x)<=2 && Math.abs(z)<=2 && y>=0 && y<=2
                        ? Blocks.AIR : Blocks.STONE).defaultBlockState());
            for (boolean underground : List.of(false, true)) for (int count : List.of(1,2,4,8)) {
                var viewers = new ArrayList<Viewer>();
                try {
                    for(int i=0;i<count;i++) {
                        var v = new Viewer(helper, origin.atY(underground ? 30 : 65)); viewers.add(v);
                        v.connection.send(v.source());
                    }
                    for(int i=0;i<512;i++) benchmarkTick(helper,settings.runtime,viewers);
                    for(var v:viewers) helper.assertTrue(!v.chunks().isEmpty() && v.connection.isConnected(), "Benchmark must settle delivered viewers");
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=true;
                    for(String event:List.of("stationary","movement","edit")) {
                        com.evanchubbuck.blindstone.diagnostics.WorkMetrics.reset();
                        int before=viewers.stream().mapToInt(v->v.history.size()).sum();
                        if(event.equals("movement")) for(var v:viewers) v.player.setPos(v.player.getX()+0.5,v.player.getY(),v.player.getZ());
                        if(event.equals("edit")) terrain.put(origin.east(), Blocks.TORCH.defaultBlockState());
                        long[] times=new long[64];
                        for(int i=0;i<times.length;i++) {
                            long start=System.nanoTime(); serverFrame(helper,settings.runtime,viewers); times[i]=System.nanoTime()-start; LightWorkers.betweenTicks();
                        }
                        Arrays.sort(times);
                        Map<String,Object> row=new LinkedHashMap<>();
                        row.put("underground",underground);row.put("viewers",count);row.put("event",event);
                        row.putAll(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.snapshot());
                        row.put("packets",viewers.stream().mapToInt(v->v.history.size()).sum()-before);
                        row.put("p50_ns",times[31]);row.put("p95_ns",times[60]);row.put("p99_ns",times[63]);row.put("max_ns",times[63]);
                        results.add(row);
                        if(event.equals("edit")) terrain.put(origin.east(),Blocks.AIR.defaultBlockState());
                        for(int i=0;i<128;i++) benchmarkTick(helper,settings.runtime,viewers);
                    }
                } finally {com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=false;for(var v:viewers)v.close();}
            }
        }
        var output=Path.of("benchmark.json");
        Files.writeString(output,new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(results));
        LoggerFactory.getLogger("blindstone-benchmark").info("Benchmark results: {}",output.toAbsolutePath());
        for(var row:results) if(row.get("event").equals("stationary")) {
            helper.assertTrue(((Number)row.get("safetyCaptures")).longValue()==0
                    && ((Number)row.get("captures")).longValue()==0 && ((Number)row.get("rayChecks")).longValue()==0
                    && ((Number)row.get("chunkFilters")).longValue()==0 && ((Number)row.get("lightJobs")).longValue()==0,
                    "Settled viewers must perform zero repeated geometry/safety captures, rays, chunk filters or light jobs");
        }
        helper.succeed();
    }

    /** Isolated, settled edit gates; no repeating events can hide an undrained queue. */
    @GameTest
    public void matchedMountainOreQueueAcceptance(GameTestHelper helper) throws Exception {
        matchedMountainOreQueueAcceptance(helper, false);
    }

    @GameTest
    public void coldMountainOreQueueAcceptance(GameTestHelper helper) throws Exception {
        matchedMountainOreQueueAcceptance(helper, true);
    }

    private void matchedMountainOreQueueAcceptance(GameTestHelper helper, boolean cold) throws Exception {
        var results = new ArrayList<Map<String,Object>>();
        var failures = new ArrayList<String>();
        try (var settings = new Settings(helper,true); var terrain = new Terrain(helper.getLevel())) {
            for(int count:List.of(1,2,4,8)) {
                var origin = center(helper,192).offset(cold ? 8192 + count * 1024 : 0,0,0);
                var initial=new LinkedHashMap<String,Object>();
                initial.put("cache_mode",cold?"cold":"warm-shared");initial.put("origin",origin.toShortString());
                initial.put("event","initial");initial.put("viewers",count);initial.put("status","terrain-preparing");results.add(initial);
                // Deterministic 3x3-chunk geological roof and broad interior, plus high ores.
                if(cold || count==1) for(int y=191;y<=208;y++) for(int z=-20;z<=20;z++) for(int x=-20;x<=20;x++) {
                    boolean room = y>=192&&y<=195&&Math.abs(x)<=15&&Math.abs(z)<=15;
                    var block = room ? Blocks.AIR : (y==208?Blocks.GRASS_BLOCK:Blocks.STONE);
                    if(y==196&&(x&3)==0&&(z&3)==0) block=Blocks.DIAMOND_ORE;
                    terrain.put(origin.offset(x,y-192,z),block.defaultBlockState());
                }
                // Prepare incoming terrain outside runtime timing, like the original loaded-chunk fixture.
                // Eight chunks of separation exceeds all terrain/light/snapshot neighborhoods.
                var incoming = origin.offset(128,0,0);
                if(cold || count==1) for(int y=191;y<=208;y++) for(int z=-20;z<=20;z++) for(int x=-20;x<=20;x++)
                    terrain.put(incoming.offset(x,y-192,z),(y>=192&&y<=195&&Math.abs(x)<=15&&Math.abs(z)<=15
                            ? Blocks.AIR : y==208?Blocks.GRASS_BLOCK:Blocks.STONE).defaultBlockState());
                terrain.put(origin.offset(1,1,1),Blocks.AIR.defaultBlockState());
                for(int x=0;x<4;x++) terrain.put(origin.offset(x,1,-1),Blocks.AIR.defaultBlockState());
                terrain.put(origin.offset(0,3,0),Blocks.STONE.defaultBlockState());
                terrain.put(origin.offset(0,16,0),Blocks.GRASS_BLOCK.defaultBlockState());
                for(int y=4;y<=16;y++) terrain.put(origin.offset(1,y,0),(y==16?Blocks.GRASS_BLOCK:Blocks.STONE).defaultBlockState());
                var viewers = new ArrayList<Viewer>();
                initial.put("status","viewer-preparing");
                try {
                    long preparationStart=System.nanoTime();
                    for(int n=0;n<count;n++) viewers.add(new Viewer(helper,origin));
                    long viewerPreparationNanos=System.nanoTime()-preparationStart;
                    long[] sendNanos={0};
                    // Viewer/terrain setup is not production work. Packet construction, synchronous
                    // interception, and channel processing all belong to the first measured frame.
                    initial.putAll(settleBenchmark(helper,settings.runtime,viewers,()-> {
                        long start=System.nanoTime();
                        for(var viewer:viewers) {
                            var cp=viewer.player.chunkPosition();
                            for(int z=-1;z<=1;z++) for(int x=-1;x<=1;x++) {
                                var chunk=helper.getLevel().getChunk(cp.x()+x,cp.z()+z);
                                viewer.connection.send(new ClientboundLevelChunkWithLightPacket(chunk,helper.getLevel().getLightEngine(),null,null));
                            }
                        }
                        sendNanos[0]=System.nanoTime()-start;
                    }));
                    // Retain the original event gate's entire setup+send scope as well.
                    long preparationNanos=viewerPreparationNanos+sendNanos[0];
                    initial.put("event_ns",preparationNanos);
                    initial.put("viewer_preparation_ns",viewerPreparationNanos);
                    initial.put("initial_send_ns",sendNanos[0]);
                    if(count==8) acceptanceGate(initial,failures,"event_ns",preparationNanos,"<",50_000_000,preparationNanos<50_000_000);
                    initial.put("status","delivered");
                    for(var viewer:viewers) {
                        int chunks=viewer.chunks().size();
                        boolean delivered=chunks>=9 && settings.runtime.inspect(viewer.player).startsWith("Tracked chunks=9;");
                        if(!delivered) {
                            acceptanceGate(initial,failures,"delivered_chunks",chunks,">=",9,chunks>=9);
                            String tracked=settings.runtime.inspect(viewer.player);
                            acceptanceGate(initial,failures,"tracked_chunks",tracked,"startsWith","Tracked chunks=9;",tracked.startsWith("Tracked chunks=9;"));
                        }
                        helper.assertTrue(delivered,"Initial workload must deliver and track nine chunks per viewer: "+String.join("; ",failures));
                    }
                    if(cold) {
                        long scans=((Number)initial.get("boundaryScans")).longValue();
                        acceptanceGate(initial,failures,"boundaryScans",scans,">=",9*256,scans>=9*256);
                        var first=(Map<?,?>)initial.get("first_frame_work");
                        // Regression: every initial send must enter the measured frame, even
                        // when the production budget defers the subsequent sight/light work.
                        long firstQueued=((Number)first.get("queued")).longValue();
                        acceptanceGate(initial,failures,"first_frame_work.queued",firstQueued,">=",9L*count,firstQueued>=9L*count);
                        // Safety can scan columns during interception. If it doesn't, packet
                        // work may defer sight. Prove fresh columns within the active prefix;
                        // legitimate reuse later in that same frame is not prewarming.
                        @SuppressWarnings("unchecked") var work=(List<Map<String,Long>>)initial.get("frame_work");
                        int scanFrame=-1;long hitsBeforeScan=0;
                        for(int frame=0;frame<work.size();frame++) {
                            if(work.get(frame).get("boundaryScans")>0) {scanFrame=frame;break;}
                            hitsBeforeScan+=work.get(frame).get("boundaryCacheHits");
                        }
                        initial.put("first_scan_frame",scanFrame);initial.put("cache_hits_before_first_scan",hitsBeforeScan);
                        acceptanceGate(initial,failures,"first_scan_frame",scanFrame,">=",0,scanFrame>=0);
                        int active=((Number)initial.get("active_samples")).intValue();
                        acceptanceGate(initial,failures,"first_scan_frame",scanFrame,"<",active,scanFrame>=0&&scanFrame<active);
                        acceptanceGate(initial,failures,"cache_hits_before_first_scan",hitsBeforeScan,"==",0,hitsBeforeScan==0);
                        acceptanceGate(initial,failures,"boundaryScans",scans,"==",9*256,scans==9*256);
                        if(scanFrame>=0) {
                            initial.put("first_scan_frame_work",work.get(scanFrame));
                            long freshScans=work.get(scanFrame).get("boundaryScans");
                            acceptanceGate(initial,failures,"first_scan_frame_work.boundaryScans",freshScans,"==",9*256,freshScans==9*256);
                        }
                        long classifications=((Number)initial.get("boundaryClassifications")).longValue();
                        acceptanceGate(initial,failures,"boundaryClassifications",classifications,">=",1,classifications>=1);
                        acceptanceGate(initial,failures,"boundaryClassifications",classifications,"<=",64,classifications<=64);
                        long reads=((Number)initial.get("boundaryCellReads")).longValue();
                        acceptanceGate(initial,failures,"boundaryCellReads",reads,"<=",scans*32,reads<=scans*32);
                    }
                    int activeSamples=((Number)initial.get("active_samples")).intValue();
                    acceptanceGate(initial,failures,"active_samples",activeSamples,"<=",200,activeSamples<=200);
                    if(count==8) acceptanceFrameGates(initial,failures);
                    for(String event:List.of("single-edit","ore-exposure","four-cell-burst","roof","shaft","movement","resend","stream")) {
                        var row=new LinkedHashMap<String,Object>();
                        row.put("cache_mode",cold?"cold":"warm-shared");row.put("event",event);row.put("viewers",count);
                        row.put("status","preparing");results.add(row);
                        if(count==8 && event.equals("ore-exposure"))
                            assertBenchmarkOre(helper,viewers,origin,Blocks.STONE);
                        Runnable firstFrame=()->{};
                        if(event.equals("stream")) {
                            // Interception classifies the body synchronously. As with initial delivery,
                            // start the frame counters before sending any destination chunks.
                            firstFrame=()-> {
                                long start=System.nanoTime();
                                streamMountainChunks(helper,viewers,incoming);
                                row.put("event_ns",System.nanoTime()-start);
                            };
                        } else {
                            long start=System.nanoTime();
                            if(event.equals("single-edit")) terrain.put(origin.offset(1,1,1),Blocks.STONE.defaultBlockState());
                            if(event.equals("ore-exposure")) terrain.put(origin.offset(0,3,0),Blocks.AIR.defaultBlockState());
                            if(event.equals("four-cell-burst")) for(int x=0;x<4;x++) terrain.put(origin.offset(x,1,-1),Blocks.STONE.defaultBlockState());
                            if(event.equals("roof")) terrain.put(origin.offset(0,16,0),Blocks.AIR.defaultBlockState());
                            if(event.equals("shaft")) for(int y=4;y<=16;y++) terrain.put(origin.offset(1,y,0),Blocks.AIR.defaultBlockState());
                            if(event.equals("movement")) for(var viewer:viewers) viewer.player.setPos(origin.getX()+3.5,origin.getY(),origin.getZ()+0.5);
                            if(event.equals("resend")) for(var viewer:viewers) viewer.connection.send(viewer.source());
                            row.put("event_ns",System.nanoTime()-start);
                        }
                        row.put("status","settling");
                        try { row.putAll(settleBenchmark(helper,settings.runtime,viewers,firstFrame));row.put("status","delivered"); }
                        catch(RuntimeException | Error failure) {row.put("status","failed");row.put("failure",failure.toString());throw failure;}
                        long eventNanos=((Number)row.get("event_ns")).longValue();
                        if(count==8 && event.equals("ore-exposure")) {
                            assertBenchmarkOre(helper,viewers,origin,Blocks.DIAMOND_ORE);
                            row.put("concealed_before_open",true);row.put("discovered_after_open",true);
                            row.putAll(repeatOreBenchmark(helper,settings.runtime,viewers,terrain,origin,row,failures));
                        }
                        if(count==8 && event.equals("roof"))
                            row.putAll(repeatRoofBenchmark(helper,settings.runtime,viewers,terrain,origin,row,failures));
                        for(var viewer:viewers) {
                            String tracked=settings.runtime.inspect(viewer.player);
                            boolean delivered=tracked.startsWith("Tracked chunks=9;");
                            acceptanceGate(row,failures,"tracked_chunks",tracked,"startsWith","Tracked chunks=9;",delivered);
                            helper.assertTrue(delivered,"Event workload must keep nine tracked chunks per viewer: "+String.join("; ",failures));
                        }
                        row.put("cache_mode",cold?"cold":"warm-shared");row.put("event",event);row.put("viewers",count);row.put("event_ns",eventNanos);
                        int drain=((Number)row.getOrDefault("drain_refreshes",((Number)row.get("samples")).intValue()-16)).intValue();
                        row.put("drain_refreshes",drain);
                        if(cold && event.equals("stream")) {
                            var first=(Map<?,?>)row.get("first_frame_work");
                            long queued=((Number)first.get("queued")).longValue();
                            acceptanceGate(row,failures,"first_frame_work.queued",queued,">=",9L*count,queued>=9L*count);
                            long scans=((Number)row.get("boundaryScans")).longValue();
                            acceptanceGate(row,failures,"boundaryScans",scans,">=",9*256,scans>=9*256);
                        }
                        if(event.equals("single-edit")) acceptanceGate(row,failures,"drain_refreshes",drain,"<=",20,drain<=20);
                        if(List.of("four-cell-burst","ore-exposure","roof","shaft").contains(event))
                            acceptanceGate(row,failures,"drain_refreshes",drain,"<=",40,drain<=40);
                        if(count==8) {
                            acceptanceFrameGates(row,failures);
                            acceptanceGate(row,failures,"event_ns",eventNanos,"<",50_000_000,eventNanos<50_000_000);
                        }
                    }
                } finally {for(var viewer:viewers)viewer.close();}
            }
        } finally {
            Files.writeString(Path.of(cold?"mountain-ore-cold-acceptance.json":"mountain-ore-acceptance.json"),new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(results));
        }
        helper.assertTrue(failures.isEmpty(),"Mountain/ore cold="+cold+" acceptance gate failures: "+String.join("; ",failures));
        helper.succeed();
    }

    private static void streamMountainChunks(GameTestHelper helper, List<Viewer> viewers, BlockPos incoming) {
        var destination = ChunkPos.containing(incoming);
        for (var viewer : viewers) {
            var previous = viewer.player.chunkPosition();
            for (int z=-1; z<=1; z++) for (int x=-1; x<=1; x++)
                viewer.connection.send(new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(
                        new ChunkPos(previous.x()+x, previous.z()+z)));
            viewer.player.setPos(incoming.getX()+0.5, incoming.getY(), incoming.getZ()+0.5);
            // Same lifecycle reset as an accepted teleport; never forge a 128-block body sweep.
            viewer.runtime.reset(viewer.player);
            for (int z=-1; z<=1; z++) for (int x=-1; x<=1; x++)
                sendChunk(helper,viewer,new ChunkPos(destination.x()+x,destination.z()+z));
        }
    }

    /** Twenty identical roof openings with measured restorations between them. Quiet
     * confirmations never enter either active distribution; every cycle keeps its own gates. */
    private static Map<String,Object> repeatRoofBenchmark(GameTestHelper helper, BlindstoneRuntime runtime,
            List<Viewer> viewers,Terrain terrain,BlockPos origin,Map<String,Object> first,List<String> failures) {
        var cycles=new ArrayList<Map<String,Object>>();
        var initial=new LinkedHashMap<String,Object>(first);initial.put("cycle",0);initial.put("direction","open");
        cycles.add(initial);first.put("roof_cycles",cycles);
        for(int cycle=1;cycle<20;cycle++) for(boolean opening:List.of(false,true)) {
            var row=new LinkedHashMap<String,Object>();
            row.put("cache_mode",first.get("cache_mode"));row.put("event","roof");row.put("viewers",8);row.put("cycle",cycle);
            row.put("direction",opening?"open":"restore");
            long start=System.nanoTime();
            terrain.put(origin.offset(0,16,0),opening?Blocks.AIR.defaultBlockState():Blocks.GRASS_BLOCK.defaultBlockState());
            long eventNanos=System.nanoTime()-start;
            row.put("event_ns",eventNanos);row.putAll(settleBenchmark(helper,runtime,viewers));
            cycles.add(row);
        }
        return aggregateEventCycles(cycles,first,failures,"roof_cycles","20 roof-opening cycles");
    }

    private static void assertBenchmarkOre(GameTestHelper helper,List<Viewer> viewers,BlockPos origin,
            net.minecraft.world.level.block.Block expected) {
        var target=origin.offset(0,4,0);
        for(var viewer:viewers) {
            var packet=viewer.chunks().stream().filter(c->c.x()==(target.getX()>>4)&&c.z()==(target.getZ()>>4)).reduce((a,c)->c).orElseThrow();
            helper.assertTrue(block(helper.getLevel(),packet,target).is(expected),"Independent ore cycle must deliver "+expected+" at its target");
        }
    }

    /** Fresh sessions discard all discoveries; restoring a block alone does not conceal known ore. */
    private static Map<String,Object> repeatOreBenchmark(GameTestHelper helper,BlindstoneRuntime runtime,
            List<Viewer> viewers,Terrain terrain,BlockPos origin,Map<String,Object> first,List<String> failures) throws Exception {
        var cycles=new ArrayList<Map<String,Object>>();
        var initial=new LinkedHashMap<String,Object>(first);initial.put("cycle",0);initial.put("direction","open");
        cycles.add(initial);first.put("ore_cycles",cycles);
        var setups=new ArrayList<Map<String,Object>>();first.put("ore_cycle_setups",setups);
        for(int cycle=1;cycle<20;cycle++) {
            var restore=new LinkedHashMap<String,Object>();restore.put("cycle",cycle);restore.put("direction","restore");
            restore.put("event","ore-exposure");restore.put("viewers",8);
            long start=System.nanoTime();terrain.put(origin.offset(0,3,0),Blocks.STONE.defaultBlockState());
            restore.put("event_ns",System.nanoTime()-start);restore.putAll(settleBenchmark(helper,runtime,viewers));cycles.add(restore);
            // New players, same location and nine chunks, same production defaults. Keep all
            // setup frames separately so they cannot dilute either event distribution.
            for(var viewer:viewers) viewer.close();viewers.clear();
            start=System.nanoTime();
            for(int n=0;n<8;n++) viewers.add(new Viewer(helper,origin));
            long preparation=System.nanoTime()-start;long[] send={0};
            var setup=new LinkedHashMap<String,Object>();setup.put("event","ore-cycle-initial");setup.put("cycle",cycle);setup.put("viewers",8);
            setup.putAll(settleBenchmark(helper,runtime,viewers,()-> {
                long sending=System.nanoTime();
                for(var viewer:viewers) {
                    var cp=viewer.player.chunkPosition();
                    for(int z=-1;z<=1;z++) for(int x=-1;x<=1;x++)
                        viewer.connection.send(new ClientboundLevelChunkWithLightPacket(helper.getLevel().getChunk(cp.x()+x,cp.z()+z),helper.getLevel().getLightEngine(),null,null));
                }
                send[0]=System.nanoTime()-sending;
            }));
            setup.put("viewer_preparation_ns", preparation);
            setup.put("initial_send_ns", send[0]);
            setup.put("event_ns",preparation+send[0]);setups.add(setup);
            long setupMax=((Number)setup.get("max_ns")).longValue();
            acceptanceGate(setup,failures,"max_ns",setupMax,"<",50_000_000,setupMax<50_000_000);
            long setupEvent=preparation+send[0];
            acceptanceGate(setup,failures,"event_ns",setupEvent,"<",50_000_000,setupEvent<50_000_000);
            int refreshes=((Number)setup.get("active_samples")).intValue();
            acceptanceGate(setup,failures,"active_samples",refreshes,"<=",200,refreshes<=200);
            assertBenchmarkOre(helper,viewers,origin,Blocks.STONE);
            var opening=new LinkedHashMap<String,Object>();opening.put("cycle",cycle);opening.put("direction","open");
            opening.put("event","ore-exposure");opening.put("viewers",8);
            start=System.nanoTime();terrain.put(origin.offset(0,3,0),Blocks.AIR.defaultBlockState());
            opening.put("event_ns",System.nanoTime()-start);opening.putAll(settleBenchmark(helper,runtime,viewers));cycles.add(opening);
            assertBenchmarkOre(helper,viewers,origin,Blocks.DIAMOND_ORE);
            opening.put("concealed_before_open",true);opening.put("discovered_after_open",true);
        }
        // These are repeated warm-cache initializations with fresh player state, not cold
        // initial evidence. Keep their own distribution apart from both event directions.
        var setupActive=new ArrayList<Long>();
        for(var setup:setups) {
            @SuppressWarnings("unchecked") var times=(List<Long>)setup.get("frame_times_ns");
            int active=((Number)setup.get("active_samples")).intValue();
            setupActive.addAll(times.subList(0,active));
        }
        setupActive.sort(Long::compare);
        long setupP95=setupActive.get((int)Math.ceil(setupActive.size()*0.95)-1);
        first.put("ore_setup_active_samples",setupActive.size());first.put("ore_setup_active_p95_ns",setupP95);
        first.put("ore_setup_sample_scope","19 warm-cache fresh-viewer initializations; each excludes its own 16 quiet confirmations");
        acceptanceGate(first,failures,"ore_setup_active_p95_ns",setupP95,"<=",10_000_000,setupP95<=10_000_000);
        return aggregateEventCycles(cycles,first,failures,"ore_cycles","20 ore-opening cycles with fresh viewer state");
    }

    private static Map<String,Object> aggregateEventCycles(List<Map<String,Object>> cycles,Map<String,Object> first,
            List<String> failures,String cycleKey,String scope) {
        var times=new ArrayList<Long>();var active=new ArrayList<Long>();var restoration=new ArrayList<Long>();
        var frames=new ArrayList<Map<String,Long>>();var diagnostics=new ArrayList<Map<String,Long>>();
        var totals=new LinkedHashMap<String,Long>();int maxDrain=0;
        for(var cycle:cycles) {
            @SuppressWarnings("unchecked") var ct=(List<Long>)cycle.get("frame_times_ns");
            @SuppressWarnings("unchecked") var cw=(List<Map<String,Long>>)cycle.get("frame_work");
            @SuppressWarnings("unchecked") var cd=(List<Map<String,Long>>)cycle.get("frame_diagnostics");
            int drain=ct.size()-16;maxDrain=Math.max(maxDrain,drain);cycle.put("drain_refreshes",drain);
            acceptanceGate(cycle,failures,"drain_refreshes",drain,"<=",40,drain<=40);
            long max=((Number)cycle.get("max_ns")).longValue(),event=((Number)cycle.get("event_ns")).longValue();
            acceptanceGate(cycle,failures,"max_ns",max,"<",50_000_000,max<50_000_000);
            acceptanceGate(cycle,failures,"event_ns",event,"<",50_000_000,event<50_000_000);
            (cycle.get("direction").equals("open")?active:restoration).addAll(ct.subList(0,drain));
            times.addAll(ct);frames.addAll(cw);diagnostics.addAll(cd);
            for(var frame:cw) frame.forEach((key,value)->totals.merge(key,value,key.equals("maxSightStepRays")?Math::max:Long::sum));
        }
        var result=new LinkedHashMap<String,Object>();result.putAll(totals);
        result.put(cycleKey,cycles);result.put("samples",times.size());result.put("drain_refreshes",maxDrain);
        result.put("active_sample_scope",scope+"; each cycle excludes its own 16 quiet confirmations");
        result.put("active_samples",active.size());
        active.sort(Long::compare);restoration.sort(Long::compare);
        for(int percentile:List.of(50,95,99)) result.put("active_p"+percentile+"_ns",active.get((int)Math.ceil(active.size()*percentile/100.0)-1));
        long restoreP95=restoration.get((int)Math.ceil(restoration.size()*0.95)-1);
        result.put("restoration_active_samples",restoration.size());result.put("restoration_active_p95_ns",restoreP95);
        acceptanceGate(first,failures,"restoration_active_p95_ns",restoreP95,"<=",10_000_000,restoreP95<=10_000_000);
        long max=times.stream().mapToLong(Long::longValue).max().orElseThrow();int peak=times.indexOf(max);
        var sorted=times.stream().mapToLong(Long::longValue).sorted().toArray();
        for(int percentile:List.of(50,95,99)) result.put("p"+percentile+"_ns",sorted[(int)Math.ceil(sorted.length*percentile/100.0)-1]);
        result.put("max_ns",max);result.put("max_frame_index",peak);result.put("max_frame_work",frames.get(peak));
        result.put("frame_times_ns",times);result.put("frame_work",frames);result.put("frame_diagnostics",diagnostics);
        return result;
    }

    private static void acceptanceFrameGates(Map<String,Object> row,List<String> failures) {
        long p95=((Number)row.get("active_p95_ns")).longValue();
        long max=((Number)row.get("max_ns")).longValue();
        acceptanceGate(row,failures,"active_p95_ns",p95,"<=",10_000_000,p95<=10_000_000);
        acceptanceGate(row,failures,"max_ns",max,"<",50_000_000,max<50_000_000);
    }

    private static void acceptanceGate(Map<String,Object> row,List<String> failures,String gate,
                                       Object measured,String operator,Object bound,boolean passed) {
        if(passed) return;
        var failure=new LinkedHashMap<String,Object>();
        failure.put("event",row.get("event"));failure.put("viewers",row.get("viewers"));
        if(row.containsKey("cycle")) {failure.put("cycle",row.get("cycle"));failure.put("direction",row.get("direction"));}
        failure.put("gate",gate);failure.put("measured",measured);
        failure.put("required_operator",operator);failure.put("required_bound",bound);
        @SuppressWarnings("unchecked")
        var rowFailures=(List<Map<String,Object>>)row.computeIfAbsent("gate_failures",key->new ArrayList<Map<String,Object>>());
        rowFailures.add(failure);
        failures.add("event="+row.get("event")+" viewers="+row.get("viewers")
                +(row.containsKey("cycle")?" cycle="+row.get("cycle")+" direction="+row.get("direction"):"")
                +" gate="+gate+" measured="+measured+" required="+operator+" "+bound);
    }

    /** Default configuration, repeated accepted rebases and nine real tracked chunks per viewer. */
    @GameTest
    public void defaultRangeProductionBenchmark(GameTestHelper helper) throws Exception {
        var results = new ArrayList<Map<String,Object>>();
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 30);
            // Two positions three blocks apart in a sealed gallery; all geometry is real loaded state.
            for (int y=-2;y<=4;y++) for(int z=-5;z<=5;z++) for(int x=-5;x<=9;x++)
                terrain.put(origin.offset(x,y,z), (y>=0 && y<=2 && Math.abs(z)<=2 && x>=-2 && x<=6
                        ? Blocks.AIR : Blocks.STONE).defaultBlockState());
            for(boolean underground:List.of(false,true)) for(int count:List.of(1,2,4,8)) {
                var viewers=new ArrayList<Viewer>();
                try {
                    for(int n=0;n<count;n++) {
                        var v=new Viewer(helper,origin.atY(underground?30:65));viewers.add(v);
                        var cp=v.player.chunkPosition();
                        helper.getLevel().getChunk(cp.x()+2,cp.z()); // Load the entering edge outside measurement.
                        for(int z=-1;z<=1;z++) for(int x=-1;x<=1;x++) {
                            var chunk=helper.getLevel().getChunk(cp.x()+x,cp.z()+z);
                            v.connection.send(new ClientboundLevelChunkWithLightPacket(chunk,helper.getLevel().getLightEngine(),null,null));
                        }
                    }
                    settleBenchmark(helper,settings.runtime,viewers);
                    for(var v:viewers)helper.assertTrue(v.chunks().size()>=9 && v.connection.isConnected(),"Nine tracked chunks must settle");
                    for(String event:List.of("static","movement","edit","burst","stream")) {
                        var active=new ArrayList<Long>();var settling=new ArrayList<Long>();
                        var mutations=new ArrayList<Long>();var refreshes=new ArrayList<Long>();
                        var activeCounts=new LinkedHashMap<String,Long>();var settlingCounts=new LinkedHashMap<String,Long>();
                        for(int cycle=0;cycle<32;cycle++) {
                            for(int phase=0;phase<5;phase++) {
                                com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=true;
                                com.evanchubbuck.blindstone.diagnostics.WorkMetrics.reset();
                                int before=viewers.stream().mapToInt(v->v.history.size()).sum();
                                long start=System.nanoTime();
                                if(phase==0) {
                                    if(event.equals("movement"))for(var v:viewers)v.player.setPos(origin.getX()+0.5+(cycle%2==0?3:0),v.player.getY(),origin.getZ()+0.5);
                                    if(event.equals("edit")||event.equals("burst"))for(int b=0;b<(event.equals("burst")?4:1);b++)
                                        terrain.put(origin.offset(b,1,1),(cycle%2==0?Blocks.STONE:Blocks.AIR).defaultBlockState());
                                    if(event.equals("stream"))for(var v:viewers) {
                                        var cp=v.player.chunkPosition();
                                        var leaving=new ChunkPos(cp.x()+(cycle%2==0?-1:2),cp.z());
                                        var entering=new ChunkPos(cp.x()+(cycle%2==0?2:-1),cp.z());
                                        v.connection.send(new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(leaving));
                                        var chunk=helper.getLevel().getChunk(entering.x(),entering.z());
                                        v.connection.send(new ClientboundLevelChunkWithLightPacket(chunk,helper.getLevel().getLightEngine(),null,null));
                                    }
                                }
                                long refreshStart=System.nanoTime();
                                serverFrame(helper,settings.runtime,viewers);
                                long finished=System.nanoTime();
                                long elapsed=finished-start;
                                if(phase==0) {mutations.add(refreshStart-start);refreshes.add(finished-refreshStart);}
                                LightWorkers.betweenTicks();
                                var counts=phase==0?activeCounts:settlingCounts;
                                com.evanchubbuck.blindstone.diagnostics.WorkMetrics.snapshot().forEach((key,value)->counts.merge(key,((Number)value).longValue(),key.equals("maxSightStepRays")?Math::max:Long::sum));
                                counts.merge("packets",(long)viewers.stream().mapToInt(v->v.history.size()).sum()-before,Long::sum);
                                (phase==0?active:settling).add(elapsed);
                                com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=false;
                                for(var v:viewers)helper.assertTrue(v.connection.isConnected(),"Benchmark viewers must remain connected");
                            }
                        }
                        for(boolean eventFrame:List.of(true,false)) {
                            var times=(eventFrame?active:settling).stream().mapToLong(Long::longValue).sorted().toArray();
                            var row=new LinkedHashMap<String,Object>();row.put("range",16);row.put("workGuardNanos",settings.runtime.configuration().current().settings().budgets().maxWorkNanosPerTick());row.put("trackedChunksPerViewer",9);
                            row.put("underground",underground);row.put("viewers",count);row.put("event",event);row.put("eventFrame",eventFrame);row.put("samples",times.length);
                            row.putAll(eventFrame?activeCounts:settlingCounts);
                            for(int percentile:List.of(50,95,99))row.put("p"+percentile+"_ns",times[(int)Math.ceil(times.length*percentile/100.0)-1]);
                            if(eventFrame) {
                                var edits=mutations.stream().mapToLong(Long::longValue).sorted().toArray();
                                var updates=refreshes.stream().mapToLong(Long::longValue).sorted().toArray();
                                row.put("event_path_p95_ns",edits[30]);row.put("refresh_p95_ns",updates[30]);
                            }
                            row.put("max_ns",times[times.length-1]);results.add(row);
                        }
                        var tail=new LinkedHashMap<String,Object>(settleBenchmark(helper,settings.runtime,viewers));
                        tail.put("range",16);tail.put("workGuardNanos",settings.runtime.configuration().current().settings().budgets().maxWorkNanosPerTick());
                        tail.put("trackedChunksPerViewer",9);tail.put("underground",underground);tail.put("viewers",count);
                        tail.put("event",event+"-tail");tail.put("eventFrame",false);results.add(tail);
                    }
                } finally {com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=false;for(var v:viewers)v.close();}
            }
        }
        Files.writeString(Path.of("default-range-benchmark.json"),new com.google.gson.GsonBuilder().setPrettyPrinting().create().toJson(results));
        for(var row:results)if(row.get("event").equals("static")) {
            for(String counter:List.of("captures","safetyCaptures","rayChecks","chunkFilters","lightJobs","lightOperations","queued","packets"))
                helper.assertTrue(((Number)row.get(counter)).longValue()==0,"Settled default-range controls must remain idle: "+counter);
        }
        for(int count:List.of(1,2,4,8)) {
            long captures=results.stream().filter(row->row.get("viewers").equals(count)&&row.get("underground").equals(true)
                    &&row.get("event").equals("movement")).mapToLong(row->((Number)row.get("captures")).longValue()).sum();
            helper.assertTrue(captures==32L*count,"Every three-block movement must actually trigger a sight rebase for every viewer");
        }

        for(var row:results) if(row.get("viewers").equals(8)) {
            helper.assertTrue(((Number)row.get("p95_ns")).longValue()<=10_000_000
                    && ((Number)row.get("max_ns")).longValue()<50_000_000,
                    "Default-range eight-viewer timing acceptance failed: "+row.get("event"));
            if(row.get("event").equals("edit-tail")) helper.assertTrue(((Number)row.get("samples")).intValue()-16<=20,"Default edit tail must drain within twenty refreshes");
            if(row.get("event").equals("burst-tail")) helper.assertTrue(((Number)row.get("samples")).intValue()-16<=40,"Default burst tail must drain within forty refreshes");
        }
        helper.succeed();
    }

    @jdk.jfr.Name("blindstone.BenchmarkFrame")
    @jdk.jfr.StackTrace(false)
    static final class BenchmarkFrameEvent extends jdk.jfr.Event { long frameId; }
    private static long benchmarkFrameId;

    private static Map<String,Object> settleBenchmark(GameTestHelper helper, BlindstoneRuntime runtime,List<Viewer> viewers) {
        return settleBenchmark(helper,runtime,viewers,()->{});
    }

    private static Map<String,Object> settleBenchmark(GameTestHelper helper, BlindstoneRuntime runtime,List<Viewer> viewers,
            Runnable initialSend) {
        var times=new ArrayList<Long>();var frames=new ArrayList<Map<String,Long>>();var counts=new LinkedHashMap<String,Long>();
        var diagnostics=new ArrayList<Map<String,Long>>();
        var threadBean=java.lang.management.ManagementFactory.getThreadMXBean();
        if(threadBean.isCurrentThreadCpuTimeSupported() && !threadBean.isThreadCpuTimeEnabled())
            threadBean.setThreadCpuTimeEnabled(true);
        var collectors=java.lang.management.ManagementFactory.getGarbageCollectorMXBeans();
        try {
            com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=true;
            int idle=0;
            for(int i=0;i<20000;i++) {
                com.evanchubbuck.blindstone.diagnostics.WorkMetrics.reset();
                int before=viewers.stream().mapToInt(v->v.history.size()).sum();
                long gcCountStart=collectors.stream().mapToLong(b->Math.max(0,b.getCollectionCount())).sum();
                long gcMillisStart=collectors.stream().mapToLong(b->Math.max(0,b.getCollectionTime())).sum();
                var frameEvent=new BenchmarkFrameEvent();frameEvent.frameId=++benchmarkFrameId;
                var frameInstant=java.time.Instant.now();
                frameEvent.begin();
                long cpuStart=threadBean.getCurrentThreadCpuTime();
                long start=System.nanoTime();
                runtime.beginTick();
                if(i==0) initialSend.run();
                runtime.refresh(helper.getLevel());
                for(var viewer:viewers) viewer.pump();
                times.add(System.nanoTime()-start);
                long cpuNanos=threadBean.getCurrentThreadCpuTime()-cpuStart;
                frameEvent.end();frameEvent.commit();
                diagnostics.add(Map.of("frame_id",frameEvent.frameId,"start_epoch_ns",frameInstant.getEpochSecond()*1_000_000_000L+frameInstant.getNano(),
                    "thread_cpu_ns",cpuNanos,
                    "gc_collections",collectors.stream().mapToLong(b->Math.max(0,b.getCollectionCount())).sum()-gcCountStart,
                    "gc_time_ms",collectors.stream().mapToLong(b->Math.max(0,b.getCollectionTime())).sum()-gcMillisStart));
                LightWorkers.betweenTicks();
                var snapshot=com.evanchubbuck.blindstone.diagnostics.WorkMetrics.snapshot();
                frames.add(new LinkedHashMap<>(snapshot));
                snapshot.forEach((key,value)->counts.merge(key,value,key.equals("maxSightStepRays")?Math::max:Long::sum));
                long packets=viewers.stream().mapToInt(v->v.history.size()).sum()-before;counts.merge("packets",packets,Long::sum);
                boolean quiet=packets==0&&snapshot.entrySet().stream().allMatch(e->e.getKey().equals("boundaryCacheHits")||e.getValue()==0);
                idle=quiet?idle+1:0;
                for(var v:viewers)helper.assertTrue(v.connection.isConnected(),"Settling viewers must remain connected");
                if(idle==16) {
                    for(var frame:frames) helper.assertTrue(frame.get("maxSightStepRays")<=16384,
                            "Every production sight refresh must remain within 16384 rays: "+frame);
                    var sorted=times.stream().mapToLong(Long::longValue).sorted().toArray();
                    var result=new LinkedHashMap<String,Object>();result.putAll(counts);result.put("samples",sorted.length);
                    for(int percentile:List.of(50,95,99))result.put("p"+percentile+"_ns",sorted[(int)Math.ceil(sorted.length*percentile/100.0)-1]);
                    var active=times.subList(0,Math.max(1,times.size()-16)).stream().mapToLong(Long::longValue).sorted().toArray();
                    result.put("active_samples",active.length);
                    for(int percentile:List.of(50,95,99)) result.put("active_p"+percentile+"_ns",active[(int)Math.ceil(active.length*percentile/100.0)-1]);
                    result.put("max_ns",sorted[sorted.length-1]);
                    int peak=times.indexOf(sorted[sorted.length-1]);
                    result.put("frame_times_ns",List.copyOf(times));
                    result.put("frame_work",List.copyOf(frames));
                    result.put("frame_diagnostics",List.copyOf(diagnostics));
                    result.put("first_frame_work",frames.getFirst());
                    result.put("max_frame_index",peak);result.put("max_frame_work",frames.get(peak));
                    return result;
                }
            }
            throw new IllegalStateException("Benchmark failed to settle within 20000 refreshes");
        } finally {com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=false;}
    }

    private static void benchmarkTick(GameTestHelper helper, BlindstoneRuntime runtime,List<Viewer> viewers) {
        serverFrame(helper,runtime,viewers);
        LightWorkers.betweenTicks();
    }

    /** Server-thread work only. Timed callers stop their clock before the simulated gap between ticks. */
    private static void serverFrame(GameTestHelper helper, BlindstoneRuntime runtime,List<Viewer> viewers) {
        runtime.beginTick();runtime.refresh(helper.getLevel());for(var v:viewers)v.pump();
    }

    @GameTest
    public void darkLocalEditReusesLightButNewTorchReconstructsIt(GameTestHelper helper) throws Exception {
        try(var settings=new Settings(helper,true);var terrain=new Terrain(helper.getLevel())) {
            var room=room(helper,terrain);
            terrain.put(room.torch(),Blocks.AIR.defaultBlockState());
            var edit=room.inside().offset(1,1,1);
            try(var viewer=new Viewer(helper,room.inside())) {
                viewer.connection.send(viewer.source());settleBenchmark(helper,settings.runtime,List.of(viewer));
                viewer.history.clear();
                terrain.put(edit,Blocks.STONE.defaultBlockState());
                var dark=settleBenchmark(helper,settings.runtime,List.of(viewer));
                helper.assertTrue(((Number)dark.get("lightJobs")).longValue()==0,"Settled dark edit must not rebuild any light halo");
                helper.assertTrue(viewer.chunks().stream().anyMatch(packet->block(helper.getLevel(),packet,edit).is(Blocks.STONE)),"Dark shortcut still delivers actual changed geometry");
                viewer.history.clear();terrain.put(edit,Blocks.TORCH.defaultBlockState());
                var lit=settleBenchmark(helper,settings.runtime,List.of(viewer));
                helper.assertTrue(((Number)lit.get("lightJobs")).longValue()>0,"An emitter must reject the dark proof");
                helper.assertTrue(viewer.chunks().stream().anyMatch(packet->light(helper.getLevel(),packet.lightData(),edit,false)==14),"New authorized emission reaches the client");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void stationaryEntitySightSurvivesTicksAndRejectsLocalEdits(GameTestHelper helper) throws Exception {
        try(var settings=new Settings(helper);var terrain=new Terrain(helper.getLevel())) {
            var room=room(helper,terrain);
            try(var viewer=new Viewer(helper,room.inside())) {
                viewer.connection.send(viewer.source());
                for(int i=0;i<512;i++)benchmarkTick(helper,settings.runtime,List.of(viewer));
                var entity=net.minecraft.world.entity.EntityTypes.ARMOR_STAND.create(helper.getLevel(),net.minecraft.world.entity.EntitySpawnReason.COMMAND);
                try {
                    entity.setPos(viewer.player.getX()+2,viewer.player.getY(),viewer.player.getZ());
                    helper.assertTrue(settings.runtime.entityMayBeSeen(viewer.player,entity),"Visible authorized entity fixture must be allowed");
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=true;
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.reset();
                    for(int i=0;i<16;i++) {
                        settings.runtime.beginTick();
                        helper.assertTrue(settings.runtime.entityMayBeSeen(viewer.player,entity),"Stationary entity remains visible");
                    }
                    helper.assertTrue(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.captures==0
                            &&com.evanchubbuck.blindstone.diagnostics.WorkMetrics.rayChecks==0,"Stationary entity sight must reuse geometry across ticks");
                    settings.runtime.chunksChanged(helper.getLevel(),viewer.player.chunkPosition());
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.reset();
                    settings.runtime.entityMayBeSeen(viewer.player,entity);
                    helper.assertTrue(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.captures>0,"Chunk lifecycle must invalidate cached entity sight");
                    var json = JsonParser.parseString(Files.readString(settings.file)).getAsJsonObject();
                    var limits = json.getAsJsonObject("budgets");
                    limits.addProperty("maxGeometryChecksPerTickPerViewer", 1);
                    limits.addProperty("maxGeometryChecksPerTickGlobal", 1);
                    Files.writeString(settings.file, json.toString());
                    settings.runtime.reload();
                    boolean visible = false;
                    for (int i = 0; i < 12 && !visible; i++) {
                        settings.runtime.beginTick();
                        try (var pass = settings.runtime.beginTracking(helper.getLevel())) {
                            helper.assertTrue(pass != null && pass.step(), "Tracking still has a scheduling turn");
                            visible = settings.runtime.entityMayBeSeen(viewer.player, entity);
                        }
                    }
                    helper.assertTrue(visible, "Single-check ray slices must eventually pair the stationary entity");
                    for(int y=0;y<=2;y++) terrain.put(viewer.player.blockPosition().east().above(y),Blocks.STONE.defaultBlockState());
                    helper.assertTrue(!settings.runtime.entityMayBeSeen(viewer.player,entity),"A local opaque edit must revoke cached entity sight");
                } finally {com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled=false;entity.discard();}
            }
        }
        helper.succeed();
    }

    @GameTest
    @SuppressWarnings("unchecked")
    public void localEditsRetainDistantUnsentPlans(GameTestHelper helper) throws Exception {
        try(var settings=new Settings(helper);var viewer=new Viewer(helper,surface(helper))) {
            viewer.connection.send(viewer.source());
            Object session=session(viewer);
            var field=session.getClass().getDeclaredField("desired");field.setAccessible(true);
            var desired=(Map<Long,Map<Integer,SectionVisibility>>)field.get(session);
            var local=viewer.player.chunkPosition();var remote=new ChunkPos(local.x()+10,local.z());
            var bits=new BitSet(4096);bits.set(0);
            var mask=Map.of(1,SectionVisibility.from(bits));
            desired.put(local.pack(),mask);desired.put(remote.pack(),mask);
            settings.runtime.geometryChanged(helper.getLevel(),new BlockPos(local.x()*16,20,local.z()*16));
            helper.assertTrue(desired.containsKey(remote.pack()),"A local edit must preserve distant unsent plans");
            helper.assertTrue(!desired.getOrDefault(local.pack(),Map.of()).containsKey(1),"A local edit must revoke nearby unsent authorization");
        }
        helper.succeed();
    }

    @GameTest
    public void surfaceYLayersConcealShaftsGlassFoliageAndSealedRooms(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var ground = center(helper, 55);
            exteriorYard(terrain, ground);
            terrain.put(ground.above(10),Blocks.GLASS.defaultBlockState());
            terrain.put(ground.above(12),Blocks.OAK_LEAVES.defaultBlockState());
            var chest=ground.above(2);
            terrain.put(chest,Blocks.CHEST.defaultBlockState());
            terrain.put(chest.east(),Blocks.TORCH.defaultBlockState());
            try (var viewer=new Viewer(helper,ground.atY(65))) {
                viewer.connection.send(viewer.source());
                drive(helper,settings.runtime,List.of(viewer),()->!viewer.chunks().isEmpty(),"protected-shaft");
                for(int i=0;i<128;i++)benchmarkTick(helper,settings.runtime,List.of(viewer));
                var packet=viewer.chunks().getLast();
                var expected=ChunkFilter.snapshot(helper.getLevel().getChunkAt(ground),settings.runtime.configuration().current().policy(),Map.of());
                helper.assertTrue(Arrays.equals(chunkBytes(helper.getLevel(),packet.chunkData()),chunkBytes(helper.getLevel(),expected)),
                        "Delivered Y-layer palettes/counts/air/heightmaps/tags must match uniform replacement beneath a surface viewer, including open/glass/foliage shafts");
                helper.assertTrue(block(helper.getLevel(),packet,ground.above(10)).is(Blocks.GLASS)
                        && block(helper.getLevel(),packet,ground.above(12)).is(Blocks.OAK_LEAVES),"Above-cutoff terrain must remain real");
                helper.assertTrue(!tags(packet).contains(chest) && light(helper.getLevel(),packet.lightData(),chest.east(),false)==0,
                        "Hidden block entities and light sources must remain concealed");
                viewer.connection.send(viewer.source());
                int before=viewer.chunks().size();
                drive(helper,settings.runtime,List.of(viewer),()->viewer.chunks().size()>before,"protected-shaft-resend");
                helper.assertTrue(Arrays.equals(chunkBytes(helper.getLevel(),viewer.chunks().getLast().chunkData()),chunkBytes(helper.getLevel(),expected)),"Resends must preserve concealment");
            }
        }
        helper.succeed();
    }

    private static byte[] chunkBytes(ServerLevel level,net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData data) {
        var buffer=new RegistryFriendlyByteBuf(Unpooled.buffer(),level.registryAccess());
        try {net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData.STREAM_CODEC.encode(buffer,data);byte[] bytes=new byte[buffer.readableBytes()];buffer.getBytes(0,bytes);return bytes;}
        finally {buffer.release();}
    }

    private static void exteriorYard(Terrain terrain, BlockPos ground) {
        for (int z = -3; z <= 3; z++) for (int x = -3; x <= 3; x++) {
            terrain.put(ground.offset(x, 0, z), Blocks.GRASS_BLOCK.defaultBlockState());
            for (int y = 1; y <= 16; y++) terrain.put(ground.offset(x, y, z), Blocks.AIR.defaultBlockState());
        }
    }

    private static long geometrySamples(BlindstoneRuntime runtime) {
        return JsonParser.parseString(runtime.diagnostics().sanitizedReport(runtime.configuration().current(), runtime.configuration().generation()))
                .getAsJsonObject().getAsJsonObject("timings").getAsJsonObject("GEOMETRY").get("samples").getAsLong();
    }

    @GameTest
    public void deferredBatchKeepsOrderCallbacksSkyAndAuthorizedTorch(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel());
                var viewer = new Viewer(helper, surface(helper))) {
            BlockPos torch = viewer.player.blockPosition().offset(1, 1, 0);
            terrain.put(torch.below(), Blocks.STONE.defaultBlockState());
            terrain.put(torch, Blocks.TORCH.defaultBlockState());
            var source = viewer.source();
            var completed = new AtomicInteger();
            var successful = new AtomicBoolean();
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            viewer.connection.send(source, future -> { completed.incrementAndGet(); successful.set(future.isSuccess()); });
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(1));
            viewer.pump();
            helper.assertTrue(viewer.history.isEmpty() && completed.get() == 0,
                    "A deferred vanilla chunk batch and callback must stay pending until coherent publication");
            drive(helper, settings.runtime, List.of(viewer), () -> completed.get() == 1 && !viewer.chunks().isEmpty(), "surface-batch");
            helper.assertTrue(successful.get(), "Publication must complete the original chunk callback successfully exactly once");
            int start = indexOf(viewer.history, ClientboundChunkBatchStartPacket.class);
            int chunk = indexOf(viewer.history, ClientboundLevelChunkWithLightPacket.class);
            int finish = indexOf(viewer.history, ClientboundChunkBatchFinishedPacket.class);
            helper.assertTrue(start >= 0 && start < chunk && chunk < finish
                            && ((ClientboundChunkBatchFinishedPacket) viewer.history.get(finish)).batchSize() == 1,
                    "The start, delivered chunk and accurate finished count must retain vanilla batch order");
            var packet = viewer.chunks().getFirst();
            helper.assertTrue(block(helper.getLevel(), packet, torch).is(Blocks.TORCH), "Authorized surface torch must remain real");
            helper.assertTrue(light(helper.getLevel(), packet.lightData(), torch, false) == Blocks.TORCH.defaultBlockState().getLightEmission(),
                    "Actual pipeline output must carry reconstructed torch light, not constant darkness");
            helper.assertTrue(light(helper.getLevel(), packet.lightData(), viewer.player.blockPosition().above(5), true) > 0,
                    "Actual pipeline output must retain ordinary daylight above protection");
            assertHeightmap(helper, packet, torch);
        }
        helper.succeed();
    }

    @GameTest
    public void bodySafetyThenSightPublishCoherentChunkBlockEntitiesAndHeightmaps(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var room = room(helper, terrain);
            try (var viewer = new Viewer(helper, room.inside())) {
                viewer.connection.send(viewer.source());
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "initial-body-safety");
                var first = viewer.chunks().getFirst();
                helper.assertTrue(block(helper.getLevel(), first, viewer.player.blockPosition()).isAir(),
                        "The very first client chunk must contain accepted body air instead of a persistent fake wall");
                helper.assertTrue(block(helper.getLevel(), first, room.chest()).is(Blocks.STONE) && !tags(first).contains(room.chest()),
                        "Initial body safety must not authorize a neighboring chest before sight delivery");
                assertHeightmap(helper, first, room.chest());
                drive(helper, settings.runtime, List.of(viewer), () -> viewer.chunks().stream().anyMatch(packet ->
                        block(helper.getLevel(), packet, room.chest()).is(Blocks.CHEST) && tags(packet).contains(room.chest())
                                && light(helper.getLevel(), packet.lightData(), room.torch(), false) > 0), "visible-room-resend");
                var last = viewer.chunks().getLast();
                helper.assertTrue(block(helper.getLevel(), last, room.chest()).is(Blocks.CHEST) && tags(last).contains(room.chest()),
                        "Sight must publish matching real chest state and block-entity data in a coherent full resend");
                helper.assertTrue(block(helper.getLevel(), last, room.torch()).is(Blocks.TORCH), "Visible torch geometry must match its reconstructed light");
                assertHeightmap(helper, last, room.chest());
                helper.assertTrue(helper.getLevel().getBlockState(room.chest()).is(Blocks.CHEST)
                                && helper.getLevel().getBlockEntity(room.chest()) != null,
                        "Outgoing reconstruction must leave the real chest and block entity intact");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void mountainInteriorDiscoveryAndUpdatesRemainPrivateToEachConnection(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var center = center(helper, 192);
            for (int y = 191; y <= 208; y++) for (int z = -8; z < 8; z++) for (int x = -8; x < 8; x++) {
                boolean room = y >= 192 && y <= 194 && Math.abs(x) <= 2 && Math.abs(z) <= 2;
                terrain.put(center.offset(x, y - 192, z),
                        (room ? Blocks.AIR : y == 208 ? Blocks.GRASS_BLOCK : Blocks.STONE).defaultBlockState());
            }
            var chest = center.offset(0, 1, -1);
            var torch = center.offset(1, 1, 0);
            terrain.put(chest, Blocks.CHEST.defaultBlockState());
            terrain.put(torch.below(), Blocks.STONE.defaultBlockState());
            terrain.put(torch, Blocks.TORCH.defaultBlockState());
            try (var outside = new Viewer(helper, center.atY(210)); var inside = new Viewer(helper, center)) {
                outside.connection.send(outside.source()); inside.connection.send(inside.source());
                drive(helper, settings.runtime, List.of(outside, inside), () -> !outside.chunks().isEmpty()
                        && inside.chunks().stream().anyMatch(packet -> block(helper.getLevel(), packet, chest).is(Blocks.CHEST)
                        && tags(packet).contains(chest) && light(helper.getLevel(), packet.lightData(), torch, false) > 0),
                        "mountain-private-exploration");
                outside.connection.send(new net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket(chest, Blocks.CHEST.defaultBlockState()));
                outside.pump();
                helper.assertTrue(outside.connection.isConnected() && outside.history.stream()
                        .filter(net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket.class::isInstance)
                        .map(net.minecraft.network.protocol.game.ClientboundBlockUpdatePacket.class::cast)
                        .noneMatch(packet -> packet.getPos().equals(chest)), "Remote storage coordinates stay hidden");
                for (var packet : outside.chunks()) {
                    helper.assertTrue(block(helper.getLevel(), packet, center).is(Blocks.STONE)
                            && block(helper.getLevel(), packet, chest).is(Blocks.STONE) && !tags(packet).contains(chest)
                            && light(helper.getLevel(), packet.lightData(), torch, false) == 0,
                            "Surface connection never inherits interior discovery or lighting");
                    helper.assertTrue(block(helper.getLevel(), packet, center.atY(208)).is(Blocks.GRASS_BLOCK)
                            && block(helper.getLevel(), packet, center.atY(209)).isAir(), "Mountain exterior remains real");
                }
            }
        }
        helper.succeed();
    }

    @GameTest
    public void independentViewersReceiveDifferentSealedRoomGeometryAndLight(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var room = room(helper, terrain);
            try (var outside = new Viewer(helper, room.outside()); var inside = new Viewer(helper, room.inside())) {
                var source = inside.source();
                byte[] original = encode(helper.getLevel(), source);
                outside.connection.send(source);
                inside.connection.send(source);
                drive(helper, settings.runtime, List.of(outside, inside), () -> !outside.chunks().isEmpty()
                        && inside.chunks().stream().anyMatch(packet -> block(helper.getLevel(), packet, room.chest()).is(Blocks.CHEST)
                            && tags(packet).contains(room.chest())), "independent-sealed-room");
                for (var packet : outside.chunks()) {
                    helper.assertTrue(block(helper.getLevel(), packet, room.chest()).is(Blocks.STONE)
                                    && !tags(packet).contains(room.chest())
                                    && light(helper.getLevel(), packet.lightData(), room.torch(), false) == 0,
                            "A second viewer must retain concealed room geometry, absent chest tags and no hidden torch light");
                }
                helper.assertTrue(Arrays.equals(original, encode(helper.getLevel(), source)),
                        "The shared original chunk packet must remain byte-identical after both viewer pipelines");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void geometryChangedBeforePreparationCannotPublishCapturedOldBlockOrLight(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel());
                var viewer = new Viewer(helper, surface(helper))) {
            BlockPos torch = viewer.player.blockPosition().offset(1, 1, 0);
            terrain.put(torch.below(), Blocks.STONE.defaultBlockState());
            terrain.put(torch, Blocks.TORCH.defaultBlockState());
            var old = viewer.source();
            var completed = new AtomicInteger();
            viewer.connection.send(old, future -> completed.incrementAndGet());
            viewer.pump();
            helper.assertTrue(completed.get() == 0 && viewer.chunks().isEmpty(), "The old snapshot must still be deferred");
            terrain.put(torch, Blocks.SOUL_TORCH.defaultBlockState());
            drive(helper, settings.runtime, List.of(viewer), () -> completed.get() == 1 && !viewer.chunks().isEmpty(), "geometry-before-publication");
            helper.assertTrue(block(helper.getLevel(), old, torch).is(Blocks.TORCH), "The input fixture must actually contain stale torch data");
            for (var packet : viewer.chunks()) {
                helper.assertTrue(block(helper.getLevel(), packet, torch).is(Blocks.SOUL_TORCH)
                                && light(helper.getLevel(), packet.lightData(), torch, false) == Blocks.SOUL_TORCH.defaultBlockState().getLightEmission(),
                        "A pending old packet must be rebuilt from the current authorized block and matching light");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void reloadInvalidatesPendingGenerationWithoutLosingCompletion(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel());
                var viewer = new Viewer(helper, surface(helper))) {
            BlockPos torch = viewer.player.blockPosition().offset(1, 1, 0);
            terrain.put(torch.below(), Blocks.STONE.defaultBlockState());
            terrain.put(torch, Blocks.TORCH.defaultBlockState());
            var completions = new AtomicInteger();
            var success = new AtomicBoolean();
            viewer.connection.send(viewer.source(), future -> { completions.incrementAndGet(); success.set(future.isSuccess()); });
            viewer.pump();
            helper.assertTrue(completions.get() == 0 && viewer.chunks().isEmpty(), "Reload fixture must begin with a real queued delivery");
            settings.runtime.reload();
            terrain.put(torch, Blocks.SOUL_TORCH.defaultBlockState());
            viewer.pump();
            var replacementCompletions = new AtomicInteger();
            boolean canceled = completions.get() == 1 && !success.get();
            if (canceled) viewer.connection.send(viewer.source(), future -> {
                helper.assertTrue(future.isSuccess(), "Fresh replacement delivery must succeed after a canceled generation");
                replacementCompletions.incrementAndGet();
            });
            drive(helper, settings.runtime, List.of(viewer), () -> completions.get() == 1 && !viewer.chunks().isEmpty()
                    && (!canceled || replacementCompletions.get() == 1), "reload-pending-generation");
            helper.assertTrue(completions.get() == 1, "A stale queued frame's callback must complete exactly once, including explicit cancellation");
            for (var packet : viewer.chunks()) helper.assertTrue(block(helper.getLevel(), packet, torch).is(Blocks.SOUL_TORCH)
                            && light(helper.getLevel(), packet.lightData(), torch, false) == Blocks.SOUL_TORCH.defaultBlockState().getLightEmission(),
                    "Reload must never publish the previous generation's real block/light snapshot");
        }
        helper.succeed();
    }

    @GameTest
    public void closedDoorRevokesAuthorizedButUnsentRoomBeforeInitialPublication(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var room = room(helper, terrain);
            var barrier = room.inside().offset(0, 0, -3);
            terrain.put(barrier, Blocks.AIR.defaultBlockState());
            terrain.put(barrier.above(), Blocks.AIR.defaultBlockState());
            try (var viewer = new Viewer(helper, room.outside())) {
                // Establish a session without delivering terrain. Seed exactly the old sight
                // authorization to isolate the compute-versus-publication invalidation boundary.
                viewer.connection.send(new ClientboundCustomPayloadPacket(new BrandPayload("blindstone-fixture")));
                viewer.pump();
                Object session = session(viewer);
                var desiredField = session.getClass().getDeclaredField("desired");
                desiredField.setAccessible(true);
                @SuppressWarnings("unchecked")
                var desired = (Map<Long, Map<Integer, SectionVisibility>>) desiredField.get(session);
                var bits = new BitSet();
                bits.set(SectionVisibility.index(room.chest().getX() & 15, room.chest().getY() & 15, room.chest().getZ() & 15));
                long key = ChunkPos.pack(room.chest());
                desired.put(key, Map.of(room.chest().getY() >> 4, SectionVisibility.from(bits)));
                var source = viewer.source();
                viewer.connection.send(source);
                viewer.pump();
                helper.assertTrue(viewer.chunks().isEmpty() && pendingContains(session, key, room.chest()),
                        "Fixture must really queue the previously authorized chest before delivering any terrain");
                terrain.put(barrier, Blocks.STONE.defaultBlockState());
                terrain.put(barrier.above(), Blocks.STONE.defaultBlockState());
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "closed-door-revokes-unsent-room");
                for (var packet : viewer.chunks()) helper.assertTrue(block(helper.getLevel(), packet, room.chest()).is(Blocks.STONE)
                                && !tags(packet).contains(room.chest()),
                        "Closing the barrier must revoke unsent room authorization before old chunk/light work can publish it");
                helper.assertTrue(block(helper.getLevel(), source, room.chest()).is(Blocks.CHEST),
                        "Fixture's original packet must still hold the real chest that the protected boundary concealed");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void closedDoorRevokesTracedButUnsentRoom(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var room = room(helper, terrain);
            var barrier = room.inside().offset(0, 0, -3);
            terrain.put(barrier, Blocks.AIR.defaultBlockState());
            terrain.put(barrier.above(), Blocks.AIR.defaultBlockState());
            for (int y = 0; y <= 1; y++) terrain.put(room.outside().above(y), Blocks.AIR.defaultBlockState());
            try (var viewer = new Viewer(helper, room.outside())) {
                long key = ChunkPos.pack(room.chest());
                viewer.connection.send(viewer.source());
                Object session = session(viewer);
                // Let production sight discover the room, then shut the only opening before light finishes.
                for (int tick = 0; tick < 40 && !desires(session, key, room.chest()); tick++) {
                    settings.runtime.beginTick();
                    settings.runtime.refresh(helper.getLevel());
                }
                helper.assertTrue(desires(session, key, room.chest()), "Production sight must authorize the chest through the opening");
                terrain.put(room.inside().offset(6, 0, 0), Blocks.AIR.defaultBlockState());
                helper.assertTrue(desires(session, key, room.chest()), "An edit behind solid rock keeps the traced room queued");
                terrain.put(barrier, Blocks.STONE.defaultBlockState());
                terrain.put(barrier.above(), Blocks.STONE.defaultBlockState());
                helper.assertTrue(!desires(session, key, room.chest()) && !pendingContains(session, key, room.chest()),
                        "Closing the opening revokes the traced room at once");
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "closed-door-revokes-traced-room");
                for (var packet : viewer.chunks()) helper.assertTrue(block(helper.getLevel(), packet, room.chest()).is(Blocks.STONE),
                        "The first delivery after closing must not contain the room");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void forgettingLampChunkRelightsOnlyThatViewer(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper,true); var terrain = new Terrain(helper.getLevel())) {
            var seam = gallery(helper,terrain);
            var lamp = seam.offset(1,1,0);
            var beside = seam.offset(-1,1,0);
            terrain.put(lamp,Blocks.GLOWSTONE.defaultBlockState());
            var near = ChunkPos.containing(beside);
            var far = ChunkPos.containing(lamp);
            try (var a = new Viewer(helper,seam.west(3)); var b = new Viewer(helper,seam.west(3))) {
                var viewers = List.of(a,b);
                for (var viewer : viewers) {
                    sendChunk(helper,viewer,near);
                    sendChunk(helper,viewer,far);
                }
                settleBenchmark(helper,settings.runtime,viewers);
                helper.assertTrue(lastLight(helper,a,near,beside)>=13 && lastLight(helper,b,near,beside)>=13,
                        "Both viewers should discover the source");
                a.connection.send(new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(far));
                settleBenchmark(helper,settings.runtime,viewers);
                helper.assertTrue(lastLight(helper,a,near,beside)==0 && lastLight(helper,b,near,beside)>=13,
                        "A retained server chunk must lose only the forgetting viewer's halo");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void publicTravelDoesNotAuthorizeLaterOrePlacement(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var feet = center(helper,160);
            terrain.put(feet,Blocks.AIR.defaultBlockState());
            try (var a = new Viewer(helper,feet); var b = new Viewer(helper,feet.east(6))) {
                var viewers = List.of(a,b);
                var chunk = ChunkPos.containing(feet);
                for (var viewer : viewers) sendChunk(helper, viewer, chunk);
                var session = session(a);
                helper.assertTrue(pending(session,chunk.pack()) != null && !pendingContains(session,chunk.pack(),feet),
                        "Public air must not grant private body knowledge while queued");
                settings.runtime.chunksChanged(helper.getLevel(),new ChunkPos(chunk.x()+1,chunk.z()));
                helper.assertTrue(pending(session,chunk.pack()) != null && !pendingContains(session,chunk.pack(),feet),
                        "Neighbor reclassification must keep public air out of the queued mask");
                settleBenchmark(helper,settings.runtime,viewers);
                helper.assertTrue(settings.runtime.inspect(a.player).contains("reserved mask bytes=0;"),
                        "Walking through public air must not reserve private masks");
                a.player.setPos(b.player.position());
                settleBenchmark(helper,settings.runtime,viewers);
                terrain.put(feet,Blocks.DIAMOND_ORE.defaultBlockState());
                for (var viewer : viewers) {
                    viewer.connection.send(new ClientboundBlockUpdatePacket(feet,Blocks.DIAMOND_ORE.defaultBlockState()));
                    sendChunk(helper,viewer,chunk);
                }
                settleBenchmark(helper,settings.runtime,viewers);
                for (var viewer : viewers) {
                    helper.assertTrue(block(helper.getLevel(),last(viewer,chunk),feet).is(Blocks.STONE)
                            && viewer.history.stream().noneMatch(o->o instanceof ClientboundBlockUpdatePacket update
                                && update.getPos().equals(feet) && update.getBlockState().is(Blocks.DIAMOND_ORE)),
                            "A public coordinate must not expose later protected content");
                }
            }
        }
        helper.succeed();
    }

    @GameTest
    public void removedRoofDropsUndeliveredBodyKnowledge(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var feet = center(helper,160);
            var roof = feet.above(3);
            terrain.put(feet,Blocks.AIR.defaultBlockState());
            terrain.put(roof,Blocks.STONE.defaultBlockState());
            try (var viewer = new Viewer(helper,feet)) {
                var chunk = ChunkPos.containing(feet);
                sendChunk(helper,viewer,chunk);
                helper.assertTrue(!settings.runtime.inspect(viewer.player).contains("reserved mask bytes=0;"),
                        "Initial covered body must require private delivery");
                terrain.put(roof,Blocks.AIR.defaultBlockState());
                viewer.player.setPos(feet.getX()+6.5,feet.getY(),feet.getZ()+0.5);
                // Recollect public safety before the still-unpublished first chunk is prepared.
                sendChunk(helper,viewer,chunk);
                helper.assertTrue(settings.runtime.inspect(viewer.player).contains("reserved mask bytes=0;"),
                        "The removed roof must also release pending private safety");
                terrain.put(feet,Blocks.DIAMOND_ORE.defaultBlockState());
                settleBenchmark(helper,settings.runtime,List.of(viewer));
                helper.assertTrue(!viewer.chunks().isEmpty() && viewer.chunks().stream().allMatch(packet->
                        block(helper.getLevel(),packet,feet).is(Blocks.STONE)),
                        "The former body location must not authorize a later ore");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void settledStoneReplacementRevealsFormerLidSpace(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper,true); var terrain = new Terrain(helper.getLevel())) {
            var base = center(helper,20).west(3);
            for (int x=-1;x<=6;x++) for(int z=-1;z<=1;z++) for(int y=-1;y<=2;y++)
                terrain.put(base.offset(x,y,z),(x<0||x>5||z!=0||y<0||y>1?Blocks.STONE:Blocks.AIR).defaultBlockState());
            var chest = base.east(3);
            var target = base.east(5).above();
            terrain.put(chest,Blocks.CHEST.defaultBlockState());
            try (var viewer = new Viewer(helper,base)) {
                var chunk = ChunkPos.containing(target);
                sendChunk(helper,viewer,chunk);
                settleBenchmark(helper,settings.runtime,List.of(viewer));
                helper.assertTrue(!visibleAir(helper,viewer,chunk,target), "The chest lid must occlude this tunnel");
                terrain.put(chest,Blocks.STONE.defaultBlockState());
                settleBenchmark(helper,settings.runtime,List.of(viewer));
                helper.assertTrue(visibleAir(helper,viewer,chunk,target), "A stationary viewer must discover the newly open ray");
            }
        }
        helper.succeed();
    }

    /** Two adjoining chunks share one gallery. The far chunk is still queued when its lamp breaks,
     * but the near chunk has already been delivered with that lamp's light. */
    @GameTest
    public void editsToQueuedCellsRelightDeliveredNeighbors(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var seam = gallery(helper, terrain);
            var lamp = seam.offset(1, 1, 0);
            var beside = seam.offset(-1, 1, 0);
            terrain.put(lamp, Blocks.GLOWSTONE.defaultBlockState());
            try (var viewer = new Viewer(helper, seam.offset(-3, 0, 0))) {
                var near = ChunkPos.containing(beside);
                var far = ChunkPos.containing(lamp);
                sendChunk(helper, viewer, near);
                // An unfinished vanilla batch tracks the far chunk but cannot deliver it yet.
                viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                sendChunk(helper, viewer, far);
                for (int tick = 0; tick < 60 && lastLight(helper, viewer, near, beside) < 13; tick++)
                    benchmarkTick(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(lastLight(helper, viewer, near, beside) >= 13 && last(viewer, far) == null,
                        "Fixture must deliver the near chunk with lamp light while the far chunk is queued");
                terrain.put(lamp, Blocks.AIR.defaultBlockState());
                viewer.connection.send(new ClientboundChunkBatchFinishedPacket(1));
                settleBenchmark(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(lastLight(helper, viewer, near, beside) == 0 && lastLight(helper, viewer, far, lamp) == 0,
                        "No delivered chunk may keep light from a lamp that is gone");
            }
        }
        helper.succeed();
    }

    /** A dark edit reuses finished light. A lamp placed in the same tick must still replace it. */
    @GameTest
    public void lampAddedAfterDarkEditIsLit(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var seam = gallery(helper, terrain);
            try (var viewer = new Viewer(helper, seam.offset(-3, 0, 0))) {
                var near = ChunkPos.containing(seam.offset(-1, 0, 0));
                sendChunk(helper, viewer, near);
                sendChunk(helper, viewer, ChunkPos.containing(seam));
                settleBenchmark(helper, settings.runtime, List.of(viewer));
                terrain.put(seam.offset(-2, 0, 1), Blocks.STONE.defaultBlockState());
                terrain.put(seam.offset(1, 1, 0), Blocks.GLOWSTONE.defaultBlockState());
                settleBenchmark(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(lastLight(helper, viewer, near, seam.offset(-1, 1, 0)) == 13,
                        "Reused darkness must not outlive the new lamp");
            }
        }
        helper.succeed();
    }

    /** Several pistons in view change an occluder every tick, across a chunk seam. */
    @GameTest
    public void nonstopVisibleMachineryCannotBlockAnUndergroundJoin(GameTestHelper helper) throws Exception {
        joinBesideMachinery(helper, 5_000_000, true);
        helper.succeed();
    }

    /** One sight pass overruns this whole budget, like the default budget on a very slow host. A
     * room cannot be traced between edits then, so it stays hidden until the machine pauses. */
    @GameTest
    public void slowHostsStillJoinBesideNonstopMachinery(GameTestHelper helper) throws Exception {
        joinBesideMachinery(helper, 500_000, false);
        helper.succeed();
    }

    /** The joiner is never first on even ticks here. A turn tied to tick parity would skip it forever. */
    @GameTest
    public void slowHostsGiveEveryJoinerALightingTurn(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var seam = gallery(helper, terrain);
            var machine = seam.offset(2, 0, 1);
            budget(settings, 500_000);
            try (var settled = new Viewer(helper, seam.offset(-3, 0, 0)); var joiner = new Viewer(helper, seam.offset(-3, 0, 0))) {
                var both = List.of(settled, joiner);
                var near = ChunkPos.containing(seam.offset(-1, 0, 0));
                sendChunk(helper, settled, near);
                sendChunk(helper, settled, ChunkPos.containing(machine));
                settleBenchmark(helper, settings.runtime, both);
                joiner.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                sendChunk(helper, joiner, near);
                sendChunk(helper, joiner, ChunkPos.containing(machine));
                joiner.connection.send(new ClientboundChunkBatchFinishedPacket(2));
                int ticks = 0;
                while (joiner.chunks().stream().map(p -> ChunkPos.pack(p.x(), p.z())).distinct().count() < 2 && ticks < 220) {
                    terrain.put(machine, (ticks++ % 2 == 0 ? Blocks.STONE : Blocks.AIR).defaultBlockState());
                    benchmarkTick(helper, settings.runtime, both);
                    helper.assertTrue(joiner.connection.isConnected() && settled.connection.isConnected(), "Both viewers must stay connected");
                }
                LoggerFactory.getLogger("blindstone-playable-tests").info("Second viewer joined after {} ticks", ticks);
                helper.assertTrue(ticks <= 80, "The second viewer must join within four seconds: " + ticks);
            }
        }
        helper.succeed();
    }

    private static void budget(Settings settings, long nanos) throws Exception {
        var json = JsonParser.parseString(Files.readString(settings.file)).getAsJsonObject();
        json.getAsJsonObject("budgets").addProperty("maxWorkNanosPerTick", nanos);
        Files.writeString(settings.file, json.toString());
        settings.runtime.reload();
    }

    private static void joinBesideMachinery(GameTestHelper helper, long budget, boolean revealsWhileRunning) throws Exception {
        var results = new ArrayList<String>();
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            budget(settings, budget);
            var seam = gallery(helper, terrain);
            var machine = seam.offset(2, 0, 1);
            for (var state : List.of(Blocks.STONE.defaultBlockState(), Blocks.GLOWSTONE.defaultBlockState())) {
                try (var viewer = new Viewer(helper, seam.offset(-3, 0, 0))) {
                    var near = ChunkPos.containing(seam.offset(-1, 0, 0));
                    var far = ChunkPos.containing(machine);
                    // Vanilla's first batch fails as a whole when any member stays queued for ten seconds.
                    viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                    sendChunk(helper, viewer, near);
                    sendChunk(helper, viewer, far);
                    viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2));
                    int ticks = 0;
                    while (viewer.chunks().stream().map(p -> ChunkPos.pack(p.x(), p.z())).distinct().count() < 2 && ticks < 220) {
                        terrain.put(machine, ticks++ % 2 == 0 ? state : Blocks.AIR.defaultBlockState());
                        benchmarkTick(helper, settings.runtime, List.of(viewer));
                        helper.assertTrue(viewer.connection.isConnected(), "Visible machinery disconnected a joining viewer");
                    }
                    int joined = ticks;
                    // The machine keeps running while the rest of the gallery, lamp-lit or not, must appear.
                    var corner = seam.offset(-4, 2, -1);
                    while (revealsWhileRunning && !visibleAir(helper, viewer, near, corner) && ticks < 220) {
                        terrain.put(machine, ticks++ % 2 == 0 ? state : Blocks.AIR.defaultBlockState());
                        benchmarkTick(helper, settings.runtime, List.of(viewer));
                        helper.assertTrue(viewer.connection.isConnected(), "Visible machinery disconnected a settled viewer");
                    }
                    results.add(state.getBlock().getDescriptionId() + " join=" + joined + " view=" + ticks);
                    if (!revealsWhileRunning) {
                        settleBenchmark(helper, settings.runtime, List.of(viewer));
                        helper.assertTrue(visibleAir(helper, viewer, near, corner), "A paused machine must let the gallery appear");
                    }
                    // Cells that first arrived as block updates must still light the chunk next door.
                    terrain.put(machine, Blocks.GLOWSTONE.defaultBlockState());
                    settleBenchmark(helper, settings.runtime, List.of(viewer));
                    helper.assertTrue(lastLight(helper, viewer, near, seam.offset(-1, 1, 0)) == 10,
                            "A lamp across the seam must light the delivered neighbor");
                    terrain.put(machine, Blocks.AIR.defaultBlockState());
                    settleBenchmark(helper, settings.runtime, List.of(viewer));
                    var settledFar = last(viewer, far);
                    helper.assertTrue(settledFar != null, "Missing settled chunk " + far);
                    var settledBlock = block(helper.getLevel(), settledFar, machine);
                    int settledLight = lastLight(helper, viewer, near, seam.offset(-1, 1, 0));
                    helper.assertTrue(settledBlock.isAir() && settledLight == 0,
                            "After removing lamp, expected air and light 0, got " + settledBlock
                            + " and " + settledLight + " after " + state + ", join ticks " + joined);
                }
            }
        }
        LoggerFactory.getLogger("blindstone-playable-tests").info("Join ticks beside nonstop machinery, budget {} ns: {}", budget, results);
        helper.assertTrue(results.stream().allMatch(result -> Integer.parseInt(result.substring(result.lastIndexOf('=') + 1)) <= 60),
                "Both chunks, and the gallery when affordable, must arrive within three seconds: " + results);
    }

    /** A sealed 9x3x3 room centered on a chunk seam, deep in rock. */
    private static BlockPos gallery(GameTestHelper helper, Terrain terrain) {
        var center = center(helper, 20);
        var seam = new BlockPos((center.getX() >> 4) * 16 + 16, 20, center.getZ());
        for (int y = -1; y <= 3; y++) for (int z = -2; z <= 2; z++) for (int x = -5; x <= 4; x++)
            terrain.put(seam.offset(x, y, z), (y < 0 || y > 2 || Math.abs(z) > 1 || x == -5 || x == 4
                    ? Blocks.STONE : Blocks.AIR).defaultBlockState());
        return seam;
    }
    private static void sendChunk(GameTestHelper helper, Viewer viewer, ChunkPos pos) {
        viewer.connection.send(new ClientboundLevelChunkWithLightPacket(helper.getLevel().getChunk(pos.x(), pos.z()),
                helper.getLevel().getLightEngine(), null, null));
    }
    private static ClientboundLevelChunkWithLightPacket last(Viewer viewer, ChunkPos pos) {
        return viewer.chunks().stream().filter(p -> p.x() == pos.x() && p.z() == pos.z()).reduce((a, b) -> b).orElse(null);
    }
    /** Follows chunk packets and later single-cell updates, in arrival order. */
    private static boolean visibleAir(GameTestHelper helper, Viewer viewer, ChunkPos chunk, BlockPos pos) {
        boolean air = false;
        for (var packet : viewer.history) {
            if (packet instanceof ClientboundLevelChunkWithLightPacket full && full.x() == chunk.x() && full.z() == chunk.z())
                air = block(helper.getLevel(), full, pos).isAir();
            else if (packet instanceof ClientboundBlockUpdatePacket update && update.getPos().equals(pos)) air = update.getBlockState().isAir();
        }
        return air;
    }
    private static int lastLight(GameTestHelper helper, Viewer viewer, ChunkPos chunk, BlockPos pos) {
        var packet = last(viewer, chunk);
        return packet == null ? -1 : light(helper.getLevel(), packet.lightData(), pos, false);
    }

    @GameTest
    public void oneBlockDescentSwitchesFromOreOnlyToInteriorSight(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var feet = center(helper, 63);
            var target = feet.east(2);
            // Force a completed ore-only job above the cutoff.
            terrain.put(feet.west(2).above(), Blocks.DIAMOND_ORE.defaultBlockState());
            for (int x = 0; x <= 3; x++) for (int y = -1; y <= 2; y++)
                terrain.put(feet.offset(x,y,0), Blocks.AIR.defaultBlockState());
            try (var viewer = new Viewer(helper, feet)) {
                viewer.connection.send(viewer.source());
                for (int i = 0; i < 40; i++) benchmarkTick(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(block(helper.getLevel(), viewer.chunks().getLast(), target).is(Blocks.STONE),
                        "Exterior eyes cannot publish underground air");
                viewer.player.setPos(feet.getX()+0.5, 62, feet.getZ()+0.5);
                drive(helper, settings.runtime, List.of(viewer),
                        () -> block(helper.getLevel(), viewer.chunks().getLast(), target).isAir(), "short entrance");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void queueAdmitsWholeBatchesAcrossViewers(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper)) {
            var json = JsonParser.parseString(Files.readString(settings.file)).getAsJsonObject();
            var limits = json.getAsJsonObject("budgets");
            limits.addProperty("maxQueuedChunksPerViewer", 2);
            limits.addProperty("maxGlobalQueuedChunks", 2);
            limits.addProperty("maxTrackedChunksPerViewer", 128);
            Files.writeString(settings.file, json.toString());
            settings.runtime.reload();
            var origin = surface(helper);
            try (var first = new Viewer(helper, origin); var second = new Viewer(helper, origin);
                 var third = new Viewer(helper, origin)) {
                var viewers = List.of(first, second, third);
                var callbacks = new AtomicInteger();
                third.connection.send(third.source());
                var next = ChunkPos.containing(origin.east(16));
                for (var viewer : List.of(first, second)) {
                    viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
                    viewer.connection.send(viewer.source(), f -> { if (f.isSuccess()) callbacks.incrementAndGet(); });
                    sendChunk(helper, viewer, next);
                    viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2));
                    helper.assertTrue(pending(session(viewer), ChunkPos.pack(origin)) == null,
                            "A single spare slot must never admit half a batch");
                }
                limits.addProperty("maxTrackedChunksPerViewer", 256);
                Files.writeString(settings.file, json.toString());
                settings.runtime.reload();
                var field = session(first).getClass().getDeclaredField("state");
                field.setAccessible(true);
                var state = (ViewerState)field.get(session(first));
                for (int i = 1; i <= 127; i++)
                    helper.assertTrue(state.track(ChunkPos.pack(10000+i, 10000)), "Connected viewer accepts key 129");
                for (int i = 1; i <= 127; i++) state.untrack(ChunkPos.pack(10000+i, 10000));
                drive(helper, settings.runtime, viewers, () -> callbacks.get() == 2 && !third.chunks().isEmpty(), "atomic-admission");
                for (var viewer : List.of(first, second)) {
                    helper.assertTrue(viewer.history.stream().filter(p -> p instanceof ClientboundChunkBatchFinishedPacket end
                            && end.batchSize() == 2).count() == 1, "Each batch completes once with both keys");
                }
            }
        }
        helper.succeed();
    }

    @GameTest
    public void forgottenBatchMemberReleasesItsSlotAndCallback(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var viewer = new Viewer(helper, surface(helper))) {
            var next = viewer.player.blockPosition().east(16);
            var level = helper.getLevel();
            var calls = new AtomicInteger();
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            viewer.connection.send(viewer.source());
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(level.getChunkAt(next),level.getLightEngine(),null,null),
                    f -> { if (f.isSuccess()) calls.incrementAndGet(); });
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2));
            viewer.connection.send(new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(ChunkPos.containing(next)));
            drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "partial-forget");
            helper.assertTrue(calls.get() == 1 && last(viewer, ChunkPos.containing(next)) == null
                    && viewer.history.stream().filter(p -> p instanceof ClientboundChunkBatchFinishedPacket end
                            && end.batchSize() == 1).count() == 1, "Only the surviving frame counts toward the acknowledgement");
        }
        helper.succeed();
    }

    @GameTest
    public void oneSlotSenderLeavesTheNextChunkPending(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper)) {
            var json = JsonParser.parseString(Files.readString(settings.file)).getAsJsonObject();
            json.getAsJsonObject("budgets").addProperty("maxGlobalQueuedChunks", 1);
            Files.writeString(settings.file, json.toString());
            settings.runtime.reload();
            var origin = surface(helper);
            try (var viewer = new Viewer(helper, origin)) {
                var sender = viewer.player.connection.chunkSender;
                var first = helper.getLevel().getChunkAt(origin);
                var next = helper.getLevel().getChunkAt(origin.east(16));
                sender.markChunkPendingToSend(first);
                sender.markChunkPendingToSend(next);
                sender.sendNextChunks(viewer.player);
                helper.assertTrue(sender.isPending(next.getPos().pack()) && !sender.isPending(first.getPos().pack()),
                        "Vanilla must select just the nearest pending chunk");
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "one slot");
                sender.onChunkBatchReceivedByClient(9);
                sender.sendNextChunks(viewer.player);
                drive(helper, settings.runtime, List.of(viewer), () -> last(viewer,next.getPos()) != null, "next slot");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void bundledForgetRelightsTheRetainedSeam(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var seam = gallery(helper, terrain);
            var lamp = seam.offset(1,1,0);
            var beside = seam.offset(-1,1,0);
            terrain.put(lamp, Blocks.GLOWSTONE.defaultBlockState());
            try (var viewer = new Viewer(helper, seam.offset(-3,0,0))) {
                var near = ChunkPos.containing(beside);
                var far = ChunkPos.containing(lamp);
                sendChunk(helper, viewer, near);
                sendChunk(helper, viewer, far);
                settleBenchmark(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(lastLight(helper, viewer, near, beside) >= 13, "Lamp lights the seam");
                var calls = new AtomicInteger();
                viewer.connection.send(new net.minecraft.network.protocol.game.ClientboundBundlePacket(List.of(
                        new net.minecraft.network.protocol.game.ClientboundLightUpdatePacket(far.x(), far.z(),
                                new ClientboundLightUpdatePacketData(far,helper.getLevel().getLightEngine(),null,null)),
                        new net.minecraft.network.protocol.game.ClientboundForgetLevelChunkPacket(far))),
                        f -> { if (f.isSuccess()) calls.incrementAndGet(); });
                settleBenchmark(helper, settings.runtime, List.of(viewer));
                helper.assertTrue(calls.get() == 1 && settings.runtime.inspect(viewer.player).contains("Tracked chunks=1")
                        && lastLight(helper, viewer, near, beside) == 0, "Forgotten source must leave no ghost light");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void saturatedQueueRetriesTrackedChunksAndReloads(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper)) {
            var json = JsonParser.parseString(Files.readString(settings.file)).getAsJsonObject();
            json.getAsJsonObject("budgets").addProperty("maxQueuedChunksPerViewer", 1);
            json.getAsJsonObject("budgets").addProperty("maxGlobalQueuedChunks", 1);
            // Only the body chunk has a private mask. Two fully hidden chunks must fit too.
            json.getAsJsonObject("budgets").addProperty("maxMaskBytes", 24 * 1024);
            Files.writeString(settings.file, json.toString());
            settings.runtime.reload();
            try (var viewer = new Viewer(helper, surface(helper))) {
                var cp = viewer.player.chunkPosition();
                var completed = new AtomicInteger();
                for (int x = 0; x < 3; x++) {
                    var chunk = helper.getLevel().getChunk(cp.x()+x, cp.z());
                    viewer.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, helper.getLevel().getLightEngine(), null, null),
                            f -> { if (f.isSuccess()) completed.incrementAndGet(); });
                }
                drive(helper, settings.runtime, List.of(viewer), () -> completed.get() == 3, "queue retry");
                helper.assertTrue(viewer.chunks().stream().map(p -> p.x()).distinct().count()==3, "Every queued chunk arrived");
                settings.runtime.reload();
                viewer.history.clear();
                drive(helper, settings.runtime, List.of(viewer),
                        () -> viewer.chunks().stream().map(p -> p.x()).distinct().count()==3, "reload retry");
                helper.assertTrue(completed.get()==3, "Each callback must complete once");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void busyOverworldLeavesTimeForNetherDelivery(GameTestHelper helper) throws Exception {
        var level = helper.getLevel();
        var nether = level.getServer().getLevel(net.minecraft.world.level.Level.NETHER);
        try (var settings = new Settings(helper);
             var first = new Viewer(helper, surface(helper));
             var second = new Viewer(nether, new BlockPos(8, 80, 8))) {
            var runtime = settings.runtime;
            var config = runtime.configuration();
            var before = JsonParser.parseString(runtime.diagnostics().sanitizedReport(config.current(), config.generation()))
                    .getAsJsonObject().getAsJsonObject("timings").getAsJsonObject("CHUNK_SNAPSHOT").get("samples").getAsLong();
            first.connection.send(first.source());
            second.connection.send(second.source());
            for (int tick = 0; tick < 5 && second.chunks().isEmpty(); tick++) {
                runtime.beginTick();
                runtime.recordTrackingWork(config.current().settings().budgets().maxWorkNanosPerTick() / 2);
                runtime.refresh(level);
                first.pump();
                helper.assertTrue(first.chunks().isEmpty() && !runtime.tryTrackingStep(),
                        "The first level must leave the other level's share available");
                runtime.refresh(nether);
                second.pump();
            }
            helper.assertTrue(!second.chunks().isEmpty(), "Nether must progress within the remaining tick allowance");
            var after = JsonParser.parseString(runtime.diagnostics().sanitizedReport(config.current(), config.generation()))
                    .getAsJsonObject().getAsJsonObject("timings").getAsJsonObject("CHUNK_SNAPSHOT").get("samples").getAsLong();
            helper.assertTrue(after > before, "Published snapshots must contribute to the timing report");
        }
        helper.succeed();
    }

    @GameTest
    public void coldDestinationWaitsForAvailabilityBeforePublishing(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var viewer = new Viewer(helper, surface(helper))) {
            var destination = center(helper, 20).offset(16384, 0, 0);
            var cp = ChunkPos.containing(destination);
            var level = helper.getLevel();
            helper.assertTrue(level.getChunkSource().getChunkNow(cp.x(), cp.z()) == null, "Destination must start unloaded");
            viewer.player.setPos(destination.getX()+0.5, destination.getY(), destination.getZ()+0.5);
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            for (int i=0; i<3; i++) benchmarkTick(helper,settings.runtime,List.of(viewer));
            helper.assertTrue(viewer.connection.isConnected() && viewer.history.isEmpty()
                    && level.getChunkSource().getChunkNow(cp.x(), cp.z()) == null, "Wait without loading or sending");
            var geometry = com.evanchubbuck.blindstone.visibility.VisibilityEvaluator.captureSight(level,
                    viewer.player.getEyePosition(), viewer.player.getEyePosition().add(1,0,0), 4096);
            helper.assertTrue(geometry.unavailableBlocks() == geometry.blocks()
                    && level.getChunkSource().getChunkNow(cp.x(), cp.z()) == null, "Missing sight slots stay unavailable");
            var chunk = level.getChunkAt(destination);
            viewer.connection.send(viewer.source());
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(1));
            drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "cold destination");
            helper.assertTrue(block(level,viewer.chunks().getFirst(),destination).equals(chunk.getBlockState(destination)),
                    "First real destination chunk includes body safety");
        }
        helper.succeed();
    }

    @GameTest
    public void hiddenFluidChangesDoNotRestartInitialDelivery(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var origin = surface(helper);
            // Open surface air needs no private mask. Put the body under a geological roof.
            terrain.put(origin, Blocks.AIR.defaultBlockState());
            terrain.put(origin.above(3), Blocks.STONE.defaultBlockState());
            var buried = origin.atY(-20);
            terrain.put(buried, Blocks.WATER.defaultBlockState());
            try (var viewer = new Viewer(helper, origin)) {
                viewer.connection.send(viewer.source());
                Object queued = pending(session(viewer), ChunkPos.pack(origin));
                helper.assertTrue(queued != null && pendingContains(session(viewer), ChunkPos.pack(origin), origin),
                        "Initial chunk waits with its body safety cells");
                // Buried fluids tick for a long time after generation. Body safety depends on
                // position and availability, so these edits must not discard its light job.
                for (int i = 0; i < 4; i++) {
                    terrain.put(buried, (i % 2 == 0 ? Blocks.AIR : Blocks.WATER).defaultBlockState());
                    helper.assertTrue(pending(session(viewer), ChunkPos.pack(origin)) == queued,
                            "A buried edit restarted the initial chunk");
                }
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "buried fluid");
                helper.assertTrue(block(helper.getLevel(), viewer.chunks().getFirst(), origin).isAir(),
                        "The first chunk must deliver the covered body as air");
                helper.assertTrue(block(helper.getLevel(), viewer.chunks().getFirst(), buried).is(Blocks.DEEPSLATE),
                        "The buried fluid stays concealed");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void neighborLoadsAndNewSectionsKeepBodySafetyQueued(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var origin = surface(helper);
            var higher = origin.above(32);
            // Both occupied sections must be private for the queue to need either bit.
            terrain.put(origin, Blocks.AIR.defaultBlockState());
            terrain.put(higher, Blocks.AIR.defaultBlockState());
            terrain.put(higher.above(3), Blocks.STONE.defaultBlockState());
            long key = ChunkPos.pack(origin);
            try (var viewer = new Viewer(helper, origin)) {
                viewer.connection.send(viewer.source());
                var session = session(viewer);
                helper.assertTrue(pendingContains(session, key, origin), "Initial covered body must be queued");
                // Another player can be far from a retained chunk. Only its tracked centers
                // determine which jobs need invalidation, even across the edge of the light halo.
                try (var second = new Viewer(helper, origin)) {
                    second.connection.send(second.source());
                    second.player.setPos(origin.getX() + 256.5, origin.getY(), origin.getZ() + 0.5);
                    Object original = pending(session(second), key);
                    settings.runtime.chunksChanged(helper.getLevel(), new ChunkPos(ChunkPos.getX(key) + 3, ChunkPos.getZ(key)));
                    helper.assertTrue(original != null && pending(session(second), key) == original,
                            "Unrelated chunk load restarted a distant light job");
                    for (int i = 0; i < 3; i++) {
                        settings.runtime.chunksChanged(helper.getLevel(), new ChunkPos(ChunkPos.getX(key) + 2, ChunkPos.getZ(key)));
                        helper.assertTrue(pendingContains(session(viewer), key, origin),
                                "A neighboring chunk load dropped body safety from the queued chunk");
                        Object replacement = pending(session(second), key);
                        helper.assertTrue(replacement != null && replacement != original,
                                "The second viewer still tracks the affected chunk after moving away");
                        original = replacement;
                    }
                }
                // Exercise both terrain reclassification and the outer lighting neighborhood.
                for (int distance : List.of(2, 1, 2)) {
                    settings.runtime.chunksChanged(helper.getLevel(), new ChunkPos(ChunkPos.getX(key) + distance, ChunkPos.getZ(key)));
                    helper.assertTrue(pendingContains(session, key, origin),
                            "A neighboring chunk load dropped body safety from the queued chunk");
                }
                viewer.player.setPos(higher.getX() + 0.5, higher.getY(), higher.getZ() + 0.5);
                viewer.connection.send(viewer.source());
                helper.assertTrue(pendingContains(session, key, origin) && pendingContains(session, key, higher),
                        "Both occupied sections must remain queued until first delivery");
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "queued body sections");
                var first = viewer.chunks().getFirst();
                helper.assertTrue(block(helper.getLevel(), first, origin).isAir() && block(helper.getLevel(), first, higher).isAir(),
                        "The first chunk must deliver both covered body cells");
            }
        }
        helper.succeed();
    }

    /** Repeats one server change every interval ticks and reports how long the reveal took. */
    private static int ticksUntil(GameTestHelper helper, BlindstoneRuntime runtime, Viewer viewer, int interval,
            java.util.function.IntConsumer change, BooleanSupplier complete) {
        for (int tick = 0; tick < 60; tick++) {
            if (complete.getAsBoolean()) return tick;
            if (tick % interval == 0) change.accept(tick / interval);
            benchmarkTick(helper, runtime, List.of(viewer));
            helper.assertTrue(viewer.connection.isConnected(), "Nearby activity must not disconnect the viewer");
        }
        return 60;
    }

    @GameTest
    public void continuousActivityDoesNotStarveUndergroundJoinsOrReveals(GameTestHelper helper) throws Exception {
        var results = new ArrayList<String>();
        try (var settings = new Settings(helper, true); var terrain = new Terrain(helper.getLevel())) {
            var room = room(helper, terrain);
            var hidden = room.inside().atY(-40);
            var clock = room.inside().offset(-1, 0, -1);
            // Water ticks, a visible redstone clock, then distant and nearby moving walls.
            record Activity(String name, int interval, BlockPos pos, BlockState on, BlockState off) { }
            for (var activity : List.of(
                    new Activity("buried water", 1, hidden, Blocks.WATER.defaultBlockState(), Blocks.AIR.defaultBlockState()),
                    new Activity("visible redstone", 1, clock, Blocks.REDSTONE_WIRE.defaultBlockState(),
                            Blocks.REDSTONE_WIRE.defaultBlockState().setValue(net.minecraft.world.level.block.RedstoneWireBlock.POWER, 15)),
                    new Activity("buried wall", 1, hidden, Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState()),
                    new Activity("nearby piston wall", 1, room.inside().offset(6, 0, 0), Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState()),
                    new Activity("visible piston clock", 4, clock, Blocks.STONE.defaultBlockState(), Blocks.AIR.defaultBlockState()))) {
                terrain.put(activity.pos(), activity.off());
                try (var viewer = new Viewer(helper, room.inside())) {
                    viewer.connection.send(viewer.source());
                    int ticks = ticksUntil(helper, settings.runtime, viewer, activity.interval(),
                            i -> terrain.put(activity.pos(), i % 2 == 0 ? activity.on() : activity.off()),
                            () -> !viewer.chunks().isEmpty()
                                    && block(helper.getLevel(), viewer.chunks().getLast(), room.chest()).is(Blocks.CHEST));
                    results.add(activity.name() + "=" + ticks);
                    if (!activity.pos().equals(clock)) for (var packet : viewer.chunks()) helper.assertTrue(
                            block(helper.getLevel(), packet, activity.pos()).is(activity.pos().getY() < 0 ? Blocks.DEEPSLATE : Blocks.STONE),
                            "Hidden activity stays concealed: " + activity.name());
                }
                terrain.put(activity.pos(), Blocks.STONE.defaultBlockState());
                if (activity.pos().equals(clock)) terrain.put(clock, Blocks.AIR.defaultBlockState());
            }
        }
        LoggerFactory.getLogger("blindstone-playable-tests").info("Reveal ticks under continuous activity: {}", results);
        // Hidden or harmless changes may cost nothing. A moving occluder in view may cost two interruptions.
        helper.assertTrue(results.stream().noneMatch(result -> Integer.parseInt(result.substring(result.indexOf('=') + 1))
                        > (result.startsWith("visible piston") ? 40 : 20)), "The occupied room must appear promptly: " + results);
        helper.succeed();
    }

    @GameTest
    public void fastMovementDoesNotRestartAnUndeliveredChunk(GameTestHelper helper) throws Exception {
        try (var settings = new Settings(helper); var terrain = new Terrain(helper.getLevel())) {
            var origin = center(helper, 100);
            // An uneven roof forces the general solver, which spans more than one tick.
            terrain.put(origin.atY(70), Blocks.STONE.defaultBlockState());
            try (var viewer = new Viewer(helper, origin)) {
                viewer.connection.send(viewer.source());
                int ticks = 0;
                while (viewer.chunks().isEmpty() && ticks < 20) {
                    viewer.player.setPos(origin.getX() + 0.5, origin.getY() + 2 * ++ticks, origin.getZ() + 0.5);
                    benchmarkTick(helper, settings.runtime, List.of(viewer));
                    helper.assertTrue(viewer.connection.isConnected(), "A fast player must stay connected");
                }
                helper.assertTrue(!viewer.chunks().isEmpty(), "Movement restarted the first chunk for " + ticks + " ticks");
                helper.assertTrue(settings.runtime.inspect(viewer.player).contains("delivered chunks=1"), "The first chunk settles");
                var check = BlindstoneRuntime.class.getDeclaredMethod("bodySafetyDelivered", session(viewer).getClass());
                check.setAccessible(true);
                helper.assertTrue((boolean) check.invoke(settings.runtime, session(viewer)),
                        "Cells entered while light was running arrive with the first chunk");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void enteringWaterRevealsNearbyWaterWithoutPublishingSealedAir(GameTestHelper helper) throws Exception {
        var level = helper.getLevel();
        try (var settings = new Settings(helper); var terrain = new Terrain(level)) {
            var water = center(helper,63);
            for(int z=-3;z<=3;z++) for(int x=-3;x<=3;x++) {
                terrain.put(water.offset(x,-2,z),Blocks.STONE.defaultBlockState());
                for(int y=-1;y<=0;y++) terrain.put(water.offset(x,y,z),Blocks.WATER.defaultBlockState());
                terrain.put(water.offset(x,1,z),Blocks.AIR.defaultBlockState());
            }
            var secret = water.below(3);
            terrain.put(secret,Blocks.AIR.defaultBlockState());
            try(var viewer = new Viewer(helper,water.above(2))) {
                viewer.connection.send(viewer.source());
                drive(helper, settings.runtime, List.of(viewer), () -> !viewer.chunks().isEmpty(), "water surface");
                helper.assertTrue(block(level, viewer.chunks().getFirst(),water).is(Blocks.STONE),
                        "Undiscovered water below 64 remains private");
                viewer.player.setPos(water.getX()+0.5,62,water.getZ()+0.5);
                drive(helper, settings.runtime, List.of(viewer),
                        () -> block(level,viewer.chunks().getLast(),water.east(2)).is(Blocks.WATER), "water entry");
                helper.assertTrue(viewer.chunks().stream().allMatch(chunk -> block(level,chunk,secret).is(Blocks.STONE))
                        && level.getBlockState(secret).isAir(), "Water sight stops at the unmodified lake bed");
            }
        }
        helper.succeed();
    }

    private static Object session(Viewer viewer) throws Exception {
        var field = BlindstoneRuntime.class.getDeclaredField("viewers");
        field.setAccessible(true);
        Object value = ((Map<?, ?>) field.get(viewer.runtime)).get(viewer.player.getUUID());
        if (value == null) throw new IllegalStateException("Fixture did not create its viewer session");
        return value;
    }

    private static Object pending(Object session, long chunk) throws Exception {
        var field = session.getClass().getDeclaredField("pending");
        field.setAccessible(true);
        return ((Map<?, ?>) field.get(session)).get(chunk);
    }

    @SuppressWarnings("unchecked")
    private static boolean desires(Object session, long chunk, BlockPos pos) throws Exception {
        var field = session.getClass().getDeclaredField("desired");
        field.setAccessible(true);
        return ((Map<Long, Map<Integer, SectionVisibility>>) field.get(session)).getOrDefault(chunk, Map.of())
                .getOrDefault(pos.getY() >> 4, SectionVisibility.none()).isRevealed(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }

    private static boolean pendingContains(Object session, long chunk, BlockPos position) throws Exception {
        Object pending = pending(session, chunk);
        if (pending == null) return false;
        var masksField = pending.getClass().getDeclaredField("masks");
        masksField.setAccessible(true);
        var masks = (Map<?, ?>) masksField.get(pending);
        Object mask = masks.get(position.getY() >> 4);
        return mask instanceof SectionVisibility visible
                && visible.isRevealed(position.getX() & 15, position.getY() & 15, position.getZ() & 15);
    }

    private static void drive(GameTestHelper helper, BlindstoneRuntime runtime, List<Viewer> viewers, BooleanSupplier complete, String label) {
        long started = System.nanoTime(), maximum = 0;
        int steps = 0;
        while (!complete.getAsBoolean() && steps < 400) {
            long step = System.nanoTime();
            runtime.beginTick();
            runtime.refresh(helper.getLevel());
            for (var viewer : viewers) {
                viewer.pump();
                helper.assertTrue(viewer.connection.isConnected(), "Deferred integration fixture must remain connected: " + runtime.inspect(viewer.player));
            }
            maximum = Math.max(maximum, System.nanoTime() - step);
            LightWorkers.betweenTicks();
            steps++;
        }
        helper.assertTrue(complete.getAsBoolean(), "Deferred delivery did not complete within 400 manually advanced runtime steps: " + label);
        LoggerFactory.getLogger("blindstone-playable-tests").info(
                "Fixture {}: manual runtime steps={}, measured wall ms={}, largest step ms={}. These are synthetic stepping measurements, not real server/client reveal latency.",
                label, steps, (System.nanoTime() - started) / 1000000.0, maximum / 1000000.0);
    }

    private static BlockPos center(GameTestHelper helper, int y) {
        var absolute = helper.absolutePos(BlockPos.ZERO);
        return new BlockPos((absolute.getX() >> 4) * 16 + 8, y, (absolute.getZ() >> 4) * 16 + 8);
    }
    private static BlockPos surface(GameTestHelper helper) { return center(helper, 65); }
    private record Room(BlockPos inside, BlockPos outside, BlockPos chest, BlockPos torch) { }
    private static Room room(GameTestHelper helper, Terrain terrain) {
        var center = center(helper, 20);
        for (int y = -1; y <= 3; y++) for (int z = -3; z <= 3; z++) for (int x = -3; x <= 3; x++) {
            boolean wall = y == -1 || y == 3 || x == -3 || x == 3 || z == -3 || z == 3;
            terrain.put(center.offset(x, y, z), (wall ? Blocks.STONE : Blocks.AIR).defaultBlockState());
        }
        var chest = center.offset(0, 1, -1);
        var torch = center.offset(1, 1, 0);
        terrain.put(chest, Blocks.CHEST.defaultBlockState());
        terrain.put(torch.below(), Blocks.STONE.defaultBlockState());
        terrain.put(torch, Blocks.TORCH.defaultBlockState());
        return new Room(center, center.offset(0, 0, -4), chest, torch);
    }

    private static List<BlockPos> tags(ClientboundLevelChunkWithLightPacket packet) {
        List<BlockPos> positions = new ArrayList<>();
        packet.chunkData().forEachBlockEntityTag(packet.x(), packet.z(), (pos, type, data) -> positions.add(pos.immutable()));
        return positions;
    }
    private static BlockState block(ServerLevel level, ClientboundLevelChunkWithLightPacket packet, BlockPos pos) {
        var data = packet.chunkData().getReadBuffer();
        try {
            for (int i = 0; i < level.getSectionsCount(); i++) {
                var section = new LevelChunkSection(level.palettedContainerFactory());
                section.read(data);
                if (i == level.getSectionIndex(pos.getY())) return section.getBlockState(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            }
            throw new IllegalArgumentException("Fixture position is outside packet section bounds");
        } finally { data.release(); }
    }
    private static int light(ServerLevel level, ClientboundLightUpdatePacketData packet, BlockPos pos, boolean sky) {
        int index = (pos.getY() >> 4) - (level.getMinSectionY() - 1);
        var mask = sky ? packet.skyYMask() : packet.blockYMask();
        if (!mask.get(index)) return 0;
        int entry = mask.get(0, index).cardinality();
        var updates = sky ? packet.skyUpdates() : packet.blockUpdates();
        return new DataLayer(updates.get(entry)).get(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
    }
    private static void assertHeightmap(GameTestHelper helper, ClientboundLevelChunkWithLightPacket packet, BlockPos column) {
        var raw = packet.chunkData().getHeightmaps().get(Heightmap.Types.WORLD_SURFACE);
        helper.assertTrue(raw != null, "Coherent chunk must include the vanilla client world-surface heightmap");
        int top = helper.getLevel().getMinY();
        var data = packet.chunkData().getReadBuffer();
        try {
            for (int i = 0; i < helper.getLevel().getSectionsCount(); i++) {
                var section = new LevelChunkSection(helper.getLevel().palettedContainerFactory()); section.read(data);
                for (int y = 0; y < 16; y++) if (!section.getBlockState(column.getX() & 15, y, column.getZ() & 15).isAir())
                    top = helper.getLevel().getMinY() + i * 16 + y + 1;
            }
        } finally { data.release(); }
        var source = helper.getLevel().getChunkAt(column);
        var map = new Heightmap(source, Heightmap.Types.WORLD_SURFACE); map.setRawData(source, Heightmap.Types.WORLD_SURFACE, raw);
        helper.assertTrue(map.getFirstAvailable(column.getX() & 15, column.getZ() & 15) == top,
                "Published heightmap must describe the actual filtered section representation");
    }
    private static int indexOf(List<Object> packets, Class<?> type) {
        for (int i = 0; i < packets.size(); i++) if (type.isInstance(packets.get(i))) return i;
        return -1;
    }
    private static byte[] encode(ServerLevel level, ClientboundLevelChunkWithLightPacket packet) {
        var data = new RegistryFriendlyByteBuf(Unpooled.buffer(), level.registryAccess());
        try {
            ClientboundLevelChunkWithLightPacket.STREAM_CODEC.encode(data, packet);
            byte[] bytes = new byte[data.readableBytes()]; data.readBytes(bytes); return bytes;
        } finally { data.release(); }
    }

    private static final class Settings implements AutoCloseable {
        final BlindstoneRuntime runtime;
        final Path file;
        final String original;
        Settings(GameTestHelper helper) throws Exception { this(helper, false); }
        Settings(GameTestHelper helper, boolean defaults) throws Exception {
            runtime = BlindstoneRuntime.get(helper.getLevel().getServer());
            if (runtime == null) throw new IllegalStateException("Runtime lifecycle was not initialized");
            file = FabricLoader.getInstance().getConfigDir().resolve("blindstone.json"); original = Files.readString(file);
            var json = JsonParser.parseString(defaults
                    ? com.evanchubbuck.blindstone.config.ConfigCodec.encode(com.evanchubbuck.blindstone.config.BlindstoneConfig.defaults())
                    : original).getAsJsonObject();
            json.addProperty("revealRangeBlocks", defaults ? 16 : 4);
            if(!defaults)json.getAsJsonObject("budgets").addProperty("maxWorkNanosPerTick", 50000000);
            Files.writeString(file, json.toString());
            try { runtime.reload(); }
            catch (Exception failure) { Files.writeString(file, original); throw failure; }
        }
        @Override public void close() throws Exception { Files.writeString(file, original); runtime.reload(); }
    }

    private static final class Terrain implements AutoCloseable {
        final ServerLevel level;
        final Map<BlockPos, BlockState> original = new LinkedHashMap<>();
        Terrain(ServerLevel level) { this.level = level; }
        void put(BlockPos pos, BlockState state) {
            var key = pos.immutable();
            if (!original.containsKey(key)) {
                if (level.getBlockEntity(key) != null) throw new IllegalStateException("Fixture refuses to overwrite an existing block entity");
                original.put(key, level.getBlockState(key));
            }
            level.setBlock(key, state, 2);
        }
        @Override public void close() {
            var positions = new ArrayList<>(original.keySet()); Collections.reverse(positions);
            for (var pos : positions) level.setBlock(pos, original.get(pos), 2);
        }
    }

    private static final class Viewer implements AutoCloseable {
        final ServerPlayer player;
        final Connection connection;
        final EmbeddedChannel channel;
        final BlindstoneRuntime runtime;
        final List<Object> history = new ArrayList<>();
        Viewer(GameTestHelper helper, BlockPos pos) throws Exception {
            this(helper.getLevel(), pos);
        }
        Viewer(ServerLevel level, BlockPos pos) throws Exception {
            var server = level.getServer(); runtime = BlindstoneRuntime.get(server);
            level.getChunkAt(pos);
            var profile = new GameProfile(UUID.randomUUID(), "blindstone_playable");
            player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
            player.setPos(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            connection = new Connection(PacketFlow.SERVERBOUND); channel = new EmbeddedChannel(connection);
            var listener = new ServerGamePacketListenerImpl(server, connection, player, CommonListenerCookie.createInitial(profile, false));
            var field = Connection.class.getDeclaredField("packetListener"); field.setAccessible(true); field.set(connection, listener);
        }
        ClientboundLevelChunkWithLightPacket source() {
            var chunk = player.level().getChunkAt(player.blockPosition());
            return new ClientboundLevelChunkWithLightPacket(chunk, player.level().getLightEngine(), null, null);
        }
        void pump() { channel.runPendingTasks(); Object packet; while ((packet = channel.readOutbound()) != null) history.add(packet); }
        List<ClientboundLevelChunkWithLightPacket> chunks() {
            return history.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance).map(ClientboundLevelChunkWithLightPacket.class::cast).toList();
        }
        @Override public void close() { runtime.remove(player); TestPlayers.discard(player); channel.runPendingTasks(); channel.finishAndReleaseAll(); }
    }
}
