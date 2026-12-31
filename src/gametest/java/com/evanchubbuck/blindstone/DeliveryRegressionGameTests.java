package com.evanchubbuck.blindstone;

import com.evanchubbuck.blindstone.diagnostics.WorkMetrics;
import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import com.evanchubbuck.blindstone.network.PacketFilter;
import com.google.gson.JsonParser;
import com.mojang.authlib.GameProfile;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelOutboundHandlerAdapter;
import io.netty.channel.ChannelPromise;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.core.particles.BlockParticleOption;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.core.particles.ExplosionParticleInfo;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.util.random.WeightedList;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Explosion;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.ServerExplosion;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Regressions for bounded delivery, bundle lifecycle, reload admission and explosion disclosure. */
public final class DeliveryRegressionGameTests {
    @GameTest
    public void sameLevelRespawnRecoversUndeliveredChunks(GameTestHelper h) throws Exception {
        var level=h.getLevel();
        try(var settings=new Settings(h,1); var viewer=new Viewer(h)) {
            var cp=viewer.player.chunkPosition();
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            viewer.sendChunk();
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(level.getChunk(cp.x()+1,cp.z()),
                    level.getLightEngine(),null,null));
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2));
            var replacement=new ServerPlayer(level.getServer(),level,viewer.player.getGameProfile(),ClientInformation.createDefault());
            replacement.setPos(viewer.player.position());
            replacement.connection=viewer.player.connection;
            replacement.connection.player=replacement;
            try {
                viewer.connection.send(new ClientboundBlockUpdatePacket(replacement.blockPosition(),Blocks.AIR.defaultBlockState()));
                viewer.runtime.remove(viewer.player); // A late callback must not tear down the new identity.
                for(int tick=0;tick<150 && viewer.chunkCount()<2;tick++) viewer.tick(h);
                h.assertTrue(viewer.connection.isConnected() && viewer.chunkCount()==2
                        && viewer.runtime.inspect(replacement).contains("delivered chunks=2;"),
                        "Same-level replacement must recover both undelivered chunks using one slot");
            } finally {
                viewer.runtime.remove(replacement);
                replacement.connection.player=viewer.player;
                TestPlayers.discard(replacement);
            }
        }
        h.succeed();
    }

    @GameTest
    public void firstChunkAuthorizesFollowingBundledBodyUpdates(GameTestHelper h) throws Exception {
        var level=h.getLevel();
        var pos=h.absolutePos(BlockPos.ZERO).atY(24);
        pos=new BlockPos((pos.getX()&~15)+8,24,(pos.getZ()&~15)+8);
        var previous=level.getBlockState(pos);
        h.assertTrue(level.getBlockEntity(pos)==null,"Body fixture requires no existing block entity");
        try(var config=new Settings(h,2);var viewer=new Viewer(level,pos)) {
            level.setBlock(pos,Blocks.AIR.defaultBlockState(),2);
            var changes=new it.unimi.dsi.fastutil.shorts.ShortOpenHashSet();
            changes.add(net.minecraft.core.SectionPos.sectionRelativePos(pos));
            var section=new net.minecraft.world.level.chunk.LevelChunkSection(level.palettedContainerFactory());
            viewer.connection.send(new ClientboundBundlePacket(List.of(
                    new ClientboundLevelChunkWithLightPacket(level.getChunkAt(pos),level.getLightEngine(),null,null),
                    new ClientboundBlockUpdatePacket(pos,Blocks.AIR.defaultBlockState()),
                    new ClientboundSectionBlocksUpdatePacket(net.minecraft.core.SectionPos.of(pos),changes,section),
                    new ClientboundLevelEventPacket(2001,pos,Block.getId(Blocks.STONE.defaultBlockState()),false))));
            for(int tick=0;tick<150 && viewer.runtime.chunkBacklogged(viewer.player);tick++) viewer.tick(h);
            var packets=new ArrayList<Object>();
            viewer.history.stream().filter(ClientboundBundlePacket.class::isInstance).forEach(p->flatten(p,packets));
            h.assertTrue(packets.size()==4 && packets.getFirst() instanceof ClientboundLevelChunkWithLightPacket
                    && packets.get(1) instanceof ClientboundBlockUpdatePacket update && update.getBlockState().isAir()
                    && packets.getLast() instanceof ClientboundLevelEventPacket,
                    "Following body update must use the preceding chunk's provisional masks");
            var cells=new AtomicInteger();
            ((ClientboundSectionBlocksUpdatePacket)packets.get(2)).runUpdates((cell,state)->{
                h.assertTrue(state.isAir(),"Section update must not refill newly revealed air");
                cells.incrementAndGet();
            });
            h.assertTrue(cells.get()==1,"One section update must survive");
        } finally {level.setBlock(pos,previous,2);}
        h.succeed();
    }

    @GameTest
    public void lowestNetherSectionTriggersEngineLightRefresh(GameTestHelper h) throws Exception {
        var nether=h.getLevel().getServer().getLevel(Level.NETHER);
        try(var config=new Settings(h,2);var viewer=new Viewer(nether,new BlockPos(8,260,8))) {
            viewer.sendChunk();
            for(int tick=0;tick<100 && !viewer.hasChunk();tick++) {
                viewer.runtime.beginTick();
                viewer.runtime.refresh(nether);
                viewer.pump();
            }
            h.assertTrue(viewer.hasChunk(),"Nether fixture must have an initial chunk");
            var first=new BitSet();
            first.set(1);
            var data=new ClientboundLightUpdatePacketData(new BitSet(),first,new BitSet(),new BitSet(),
                    List.of(),List.of(new byte[2048]));
            var cp=viewer.player.chunkPosition();
            viewer.connection.send(new ClientboundLightUpdatePacket(cp.x(),cp.z(),data));
            h.assertTrue(viewer.runtime.inspect(viewer.player).contains("queued=1;"),
                    "The lowest real Nether engine-light section must schedule a fresh chunk");
        }
        h.succeed();
    }

    @GameTest
    public void discardedBatchReturnsVanillaSenderCreditExactlyOnce(GameTestHelper h) throws Exception {
        try (var config = new Settings(h,2); var viewer = new Viewer(h)) {
            var sender = viewer.player.connection.chunkSender;
            var field = sender.getClass().getDeclaredField("unacknowledgedBatches");
            field.setAccessible(true);
            field.setInt(sender,2); // One earlier batch was delivered and still awaits the real client.
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            viewer.sendChunk();
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(1));
            viewer.runtime.remove(viewer.player);
            viewer.runtime.remove(viewer.player);
            h.assertTrue(field.getInt(sender)==1 && viewer.connection.isConnected(),
                    "Only the unpublished original batch may be retired on a surviving connection");
            sender.onChunkBatchReceivedByClient(9);
            h.assertTrue(field.getInt(sender)==0,"The earlier batch must retain its normal acknowledgment");
        }
        h.succeed();
    }

    @GameTest
    public void playerTransitionsCannotBeOvertakenInsideDeferredChunks(GameTestHelper h) throws Exception {
        var level = h.getLevel();
        try (var config = new Settings(h, 2); var v = new Viewer(h)) {
            v.sendChunk();
            for (int i = 0; i < 100 && !v.hasChunk(); i++) v.tick(h);
            h.assertTrue(v.hasChunk(), "Source chunk must be delivered");
            var cp = v.player.chunkPosition();
            var other = new ClientboundLevelChunkWithLightPacket(level.getChunk(cp.x() + 1, cp.z()),
                    level.getLightEngine(), null, null);
            var pose = new net.minecraft.world.entity.PositionMoveRotation(v.player.position(), Vec3.ZERO, 0, 0);
            var controls = List.<net.minecraft.network.protocol.Packet<? super ClientGamePacketListener>>of(
                    new ClientboundPlayerPositionPacket(1, pose, Set.of()),
                    new ClientboundRespawnPacket(v.player.createCommonSpawnInfo(level), (byte) 0),
                    ClientboundStartConfigurationPacket.INSTANCE);
            for (var control : controls) {
                // The earlier forget must not execute if validation rejects a later child.
                var bundle = new ClientboundBundlePacket(List.of(new ClientboundForgetLevelChunkPacket(cp),
                        new ClientboundBundlePacket(List.of(control)), other));
                boolean rejected = false;
                try { v.runtime.intercept(v.player, bundle, null, true); }
                catch (IllegalStateException expected) { rejected = expected.getMessage().contains("Cannot defer"); }
                h.assertTrue(rejected && !v.runtime.chunkBacklogged(v.player)
                                && v.runtime.inspect(v.player).contains("delivered chunks=1;"),
                        "A delayed transition must be rejected before applying any controls");
            }
            var current = new ClientboundPlayerPositionPacket(2, pose, Set.of());
            h.assertTrue(v.runtime.filter(v.player, current) == current, "Standalone correction must still pass");
        }
        h.succeed();
    }

    @GameTest
    public void staleOreUpdatesAreRebuiltWhenNeighborBundlePublishes(GameTestHelper h) throws Exception {
        var level=h.getLevel();
        var cp=ChunkPos.containing(h.absolutePos(BlockPos.ZERO));
        var pos=new BlockPos(cp.x()*16+15,160,cp.z()*16+8);
        var original=level.getBlockState(pos);
        h.assertTrue(original.isAir(), "Fixture requires empty public exterior");
        try (var config = new Settings(h,4); var viewer = new Viewer(h)) {
            var ore=Blocks.DIAMOND_ORE.defaultBlockState();
            var section=new net.minecraft.world.level.chunk.LevelChunkSection(level.palettedContainerFactory());
            section.setBlockState(15,0,8,ore);
            var changes=new it.unimi.dsi.fastutil.shorts.ShortOpenHashSet();
            changes.add(net.minecraft.core.SectionPos.sectionRelativePos(pos));
            var batch=new ClientboundSectionBlocksUpdatePacket(net.minecraft.core.SectionPos.of(pos),changes,section);
            var other=level.getChunk(cp.x()+1,cp.z());
            level.setBlock(pos,ore,2);
            viewer.connection.send(new ClientboundBundlePacket(List.of(
                    new ClientboundLevelChunkWithLightPacket(other,level.getLightEngine(),null,null),
                    new ClientboundBlockUpdatePacket(pos,ore),batch,
                    new ClientboundLevelEventPacket(2001,pos,Block.getId(ore),false),
                    new ClientboundLevelEventPacket(2014,pos,Block.getId(ore),false),
                    new ClientboundLevelEventPacket(3008,pos,Block.getId(ore),false),
                    new ClientboundBlockEventPacket(pos,ore.getBlock(),1,1),
                    new ClientboundAddTransientBlockPacket(pos,ore),
                    new ClientboundLevelParticlesPacket(new BlockParticleOption(ParticleTypes.BLOCK,ore),false,false,
                            pos.getX()+0.5,pos.getY()+0.5,pos.getZ()+0.5,0,0,0,0,1))));
            level.setBlock(pos,original,2);
            for(int i=0;i<100 && viewer.runtime.chunkBacklogged(viewer.player);i++) viewer.tick(h);
            var packets=new ArrayList<Object>();
            viewer.history.forEach(packet->flatten(packet,packets));
            var seen=new AtomicInteger();
            for(var packet:packets) {
                if(packet instanceof ClientboundBlockUpdatePacket single && single.getPos().equals(pos)) {
                    h.assertTrue(single.getBlockState().isAir(),"Historical ore in a single update");
                    seen.incrementAndGet();
                }
                if(packet instanceof ClientboundSectionBlocksUpdatePacket multi) multi.runUpdates((cell,state)->{
                    h.assertTrue(cell.equals(pos) && state.isAir(),"Historical ore in a section update");
                    seen.incrementAndGet();
                });
            }
            h.assertTrue(seen.get()==2,"Both updates must describe the current public cell");
            h.assertTrue(packets.stream().noneMatch(packet -> packet instanceof ClientboundLevelEventPacket
                            || packet instanceof ClientboundBlockEventPacket || packet instanceof ClientboundAddTransientBlockPacket
                            || packet instanceof ClientboundLevelParticlesPacket),
                    "Public air must not authorize historical block IDs or particles");
        } finally {level.setBlock(pos,original,2);}
        h.succeed();
    }

    @GameTest
    public void capacityLimitedBatchMustEventuallyPublish(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 1); var v = new Viewer(h)) {
            var cp = v.player.chunkPosition();
            var first = h.getLevel().getChunk(cp.x(), cp.z());
            var second = h.getLevel().getChunk(cp.x()+1, cp.z());
            var completed = new ArrayList<String>();
            v.connection.send(ClientboundChunkBatchStartPacket.INSTANCE, f -> { if(f.isSuccess()) completed.add("start"); }, false);
            v.connection.send(new ClientboundLevelChunkWithLightPacket(first,h.getLevel().getLightEngine(),null,null),
                    f -> { if(f.isSuccess()) completed.add("first"); }, false);
            v.connection.send(new ClientboundLevelChunkWithLightPacket(second,h.getLevel().getLightEngine(),null,null),
                    f -> { if(f.isSuccess()) completed.add("second"); }, false);
            v.connection.send(new ClientboundChunkBatchFinishedPacket(2), f -> { if(f.isSuccess()) completed.add("finish"); }, true);
            for (int i=0;i<220 && v.connection.isConnected();i++) v.tick(h);
            long chunks = v.history.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance).count();
            h.assertTrue(chunks==2 && v.connection.isConnected(), "Both chunks must drain with a valid queue cap of 1; delivered="+chunks+", connected="+v.connection.isConnected()+", "+v.runtime.inspect(v.player));
            h.assertTrue(completed.equals(List.of("start","first","second","finish")), "Partial publication must complete every callback once and in order: "+completed);
            h.assertTrue(v.history.size()==4 && v.history.getFirst() instanceof ClientboundChunkBatchStartPacket
                    && v.history.getLast() instanceof ClientboundChunkBatchFinishedPacket end && end.batchSize()==2,
                    "Partial preparation must retain one ordered vanilla batch with its cumulative chunk count");
            v.runtime.remove(v.player);v.pump();
            h.assertTrue(completed.size()==4,"Teardown must not repeat callbacks for published frames");
        }
        h.succeed();
    }

    @GameTest
    public void forgottenPrefixCannotReappearAfterRetracking(GameTestHelper h) throws Exception {
        var level = h.getLevel();
        try (var config = new Settings(h, 2, 1); var viewer = new Viewer(h)) {
            var center = viewer.player.chunkPosition();
            var neighbor = level.getChunk(center.x() + 1, center.z());
            var completions = new ArrayList<String>();
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE);
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(level.getChunk(center.x(), center.z()),
                    level.getLightEngine(), null, null), f -> { if (f.isSuccess()) completions.add("forgotten"); });
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(neighbor, level.getLightEngine(), null, null),
                    f -> { if (f.isSuccess()) completions.add("neighbor"); });
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2),
                    f -> { if (f.isSuccess()) completions.add("finish"); });
            // Cancel the entire reserved group while the suffix is waiting for its only global slot.
            viewer.connection.send(new ClientboundForgetLevelChunkPacket(center));
            viewer.sendChunk();
            for (int tick = 0; tick < 150 && viewer.runtime.chunkBacklogged(viewer.player); tick++) viewer.tick(h);
            var chunks = viewer.history.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance)
                    .map(ClientboundLevelChunkWithLightPacket.class::cast).toList();
            h.assertTrue(viewer.connection.isConnected() && chunks.size() == 2
                    && chunks.getFirst().x() == center.x() + 1 && chunks.getLast().x() == center.x(),
                    "The new center frame must follow the surviving batch member");
            h.assertTrue(completions.equals(List.of("forgotten", "neighbor", "finish"))
                    && viewer.history.stream().filter(ClientboundChunkBatchStartPacket.class::isInstance).count() == 1
                    && viewer.history.stream().filter(p -> p instanceof ClientboundChunkBatchFinishedPacket end
                            && end.batchSize() == 1).count() == 1,
                    "Only the surviving member counts, with each callback completed once in order");
        }
        h.succeed();
    }

    @GameTest
    public void saturatedStandaloneChunkMustBeRetried(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 1); var v = new Viewer(h)) {
            var cp=v.player.chunkPosition();
            var first=h.getLevel().getChunk(cp.x(),cp.z());
            var second=h.getLevel().getChunk(cp.x()+1,cp.z());
            v.connection.send(new ClientboundLevelChunkWithLightPacket(first,h.getLevel().getLightEngine(),null,null));
            v.connection.send(new ClientboundLevelChunkWithLightPacket(second,h.getLevel().getLightEngine(),null,null));
            for (int i=0;i<220 && v.connection.isConnected();i++) v.tick(h);
            long chunks=v.history.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance).count();
            h.assertTrue(chunks==2 && !v.runtime.chunkBacklogged(v.player), "A saturated standalone chunk must be retried after capacity frees; delivered="+chunks+", backlogged="+v.runtime.chunkBacklogged(v.player)+", "+v.runtime.inspect(v.player));
        }
        h.succeed();
    }

    @GameTest
    public void globalQueueCapacityMustNotStarveOtherViewers(GameTestHelper h) throws Exception {
        try (var config=new Settings(h,2,1); var a=new Viewer(h); var b=new Viewer(h)) {
            a.sendChunk();b.sendChunk();
            for(int i=0;i<100 && (!a.hasChunk()||!b.hasChunk());i++) {a.tick(h);b.pump();}
            h.assertTrue(a.hasChunk() && b.hasChunk() && a.connection.isConnected() && b.connection.isConnected(),
                    "A single global preparation slot must eventually serve both viewers");
        }
        h.succeed();
    }

    @GameTest
    public void competingAtomicBundlesMustDrain(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 2, 2); var first = new Viewer(h); var second = new Viewer(h)) {
            first.sendChunk();
            second.sendChunk();
            for (int tick = 0; tick < 100 && (!first.hasChunk() || !second.hasChunk()); tick++) {
                first.tick(h);
                second.pump();
            }
            h.assertTrue(first.hasChunk() && second.hasChunk(), "Both viewers must initially receive their center chunk");
            var level = h.getLevel();
            var center = first.player.chunkPosition();
            var edit = first.player.blockPosition().atY(80);
            var old = level.getBlockState(edit);
            try {
                h.assertTrue(level.setBlock(edit, Blocks.STONE.defaultBlockState(), 2), "Edit must schedule a resend for both viewers");
                h.assertTrue(first.runtime.inspect(first.player).contains("queued=1;")
                        && second.runtime.inspect(second.player).contains("queued=1;"),
                        "The center resends must each hold one of the two global slots");
                var centerChunk = level.getChunk(center.x(), center.z());
                var neighbor = level.getChunk(center.x() + 1, center.z());
                var completions = new AtomicInteger();
                for (var viewer : List.of(first, second)) {
                    viewer.connection.send(new ClientboundBundlePacket(List.of(
                            new ClientboundLevelChunkWithLightPacket(centerChunk, level.getLightEngine(), null, null),
                            new ClientboundLevelChunkWithLightPacket(neighbor, level.getLightEngine(), null, null))),
                            future -> { if (future.isSuccess()) completions.incrementAndGet(); });
                }
                for (int tick = 0; tick < 240; tick++) {
                    first.tick(h);
                    second.pump();
                    if (!first.runtime.chunkBacklogged(first.player) && !second.runtime.chunkBacklogged(second.player)) break;
                }
                h.assertTrue(!first.runtime.chunkBacklogged(first.player) && !second.runtime.chunkBacklogged(second.player)
                        && first.connection.isConnected() && second.connection.isConnected(),
                        "Atomic bundles should both drain. First: " + first.runtime.inspect(first.player)
                                + " Second: " + second.runtime.inspect(second.player));
                for (var viewer : List.of(first, second)) {
                    var bundles = viewer.history.stream().filter(ClientboundBundlePacket.class::isInstance).toList();
                    h.assertTrue(bundles.size() == 1, "Each viewer must receive exactly one atomic bundle");
                    var chunks = new ArrayList<Object>();
                    flatten(bundles.getFirst(), chunks);
                    h.assertTrue(chunks.size() == 2 && chunks.getFirst() instanceof ClientboundLevelChunkWithLightPacket a
                            && a.x() == center.x() && a.z() == center.z()
                            && chunks.getLast() instanceof ClientboundLevelChunkWithLightPacket b
                            && b.x() == center.x() + 1 && b.z() == center.z(),
                            "Atomic publication must preserve both chunks in order");
                }
                h.assertTrue(completions.get() == 2, "Each atomic bundle must complete exactly once");
            } finally {
                level.setBlock(edit, old, 2);
            }
        }
        h.succeed();
    }

    @GameTest
    public void competingVanillaBatchesPublishEarliestChunksFirst(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 2, 2); var first = new Viewer(h); var second = new Viewer(h)) {
            var viewers = List.of(first, second);
            var level = h.getLevel();
            var center = first.player.chunkPosition();
            var edit = first.player.blockPosition().atY(80);
            var old = level.getBlockState(edit);
            try {
                for (var viewer : viewers) viewer.sendChunk();
                for (int tick = 0; tick < 100 && (!first.hasChunk() || !second.hasChunk()); tick++) {
                    first.tick(h);
                    second.pump();
                }
                h.assertTrue(first.hasChunk() && second.hasChunk(), "Both viewers must have a delivered center chunk");
                h.assertTrue(level.setBlock(edit, Blocks.STONE.defaultBlockState(), 2), "Edit must schedule both center resends");
                for (var viewer : viewers) {
                    h.assertTrue(viewer.runtime.inspect(viewer.player).contains("queued=1;"), "Each later chunk must hold a slot");
                    viewer.history.clear();
                }
                var centerChunk = level.getChunk(center.x(), center.z());
                var neighbor = level.getChunk(center.x() + 1, center.z());
                var callbacks = new IdentityHashMap<Viewer, List<String>>();
                for (var viewer : viewers) {
                    var completed = new ArrayList<String>();
                    callbacks.put(viewer, completed);
                    viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE, f -> { if (f.isSuccess()) completed.add("start"); }, false);
                    viewer.connection.send(new ClientboundLevelChunkWithLightPacket(neighbor, level.getLightEngine(), null, null),
                            f -> { if (f.isSuccess()) completed.add("neighbor"); }, false);
                    viewer.connection.send(new ClientboundLevelChunkWithLightPacket(centerChunk, level.getLightEngine(), null, null),
                            f -> { if (f.isSuccess()) completed.add("center"); }, false);
                    viewer.connection.send(new ClientboundChunkBatchFinishedPacket(2), f -> { if (f.isSuccess()) completed.add("finish"); });
                }
                for (int tick = 0; tick < 120; tick++) {
                    first.tick(h);
                    second.pump();
                    if (!first.runtime.chunkBacklogged(first.player) && !second.runtime.chunkBacklogged(second.player)) break;
                }
                for (var viewer : viewers) {
                    h.assertTrue(viewer.connection.isConnected() && callbacks.get(viewer).equals(List.of("start","neighbor","center","finish")),
                            "Each saturated vanilla batch must drain with ordered completions");
                    h.assertTrue(viewer.history.size() == 4 && viewer.history.getFirst() instanceof ClientboundChunkBatchStartPacket
                            && viewer.history.get(1) instanceof ClientboundLevelChunkWithLightPacket a && a.x() == center.x() + 1
                            && viewer.history.get(2) instanceof ClientboundLevelChunkWithLightPacket b && b.x() == center.x()
                            && viewer.history.getLast() instanceof ClientboundChunkBatchFinishedPacket end && end.batchSize() == 2,
                            "Publication must preserve vanilla framing, chunk order, and the cumulative count");
                }
            } finally {
                level.setBlock(edit, old, 2);
            }
        }
        h.succeed();
    }

    @GameTest
    public void bundledEngineLightUsesCoherentDelivery(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 16); var viewer = new Viewer(h)) {
            var level = h.getLevel();
            viewer.sendChunk();
            for (int tick = 0; tick < 100 && !viewer.hasChunk(); tick++) viewer.tick(h);
            h.assertTrue(viewer.hasChunk(), "Fixture must have a settled geometry and light generation");
            viewer.history.clear();
            var center = viewer.player.chunkPosition();
            var light = new ClientboundLightUpdatePacket(center.x(), center.z(), PacketFilter.darkLight(level));
            var update = new ClientboundBlockUpdatePacket(viewer.player.blockPosition(), Blocks.AIR.defaultBlockState());
            var completed = new AtomicInteger();
            viewer.connection.send(update, f -> { if (f.isSuccess()) completed.incrementAndGet(); }, false);
            viewer.connection.send(new ClientboundBundlePacket(List.of(light)), f -> { if (f.isSuccess()) completed.incrementAndGet(); }, true);
            viewer.pump();
            h.assertTrue(viewer.connection.isConnected() && completed.get() == 2
                    && viewer.history.size() == 1 && viewer.history.getFirst() instanceof ClientboundBlockUpdatePacket,
                    "A suppressed light-only bundle must complete once and retain the flush");
            viewer.history.clear();
            var other = level.getChunk(center.x() + 3, center.z());
            viewer.connection.send(new ClientboundBundlePacket(List.of(
                    light, new ClientboundLevelChunkWithLightPacket(other, level.getLightEngine(), null, null), update)),
                    f -> { if (f.isSuccess()) completed.incrementAndGet(); });
            for (int tick = 0; tick < 100 && completed.get() < 3 && viewer.connection.isConnected(); tick++) viewer.tick(h);
            var bundles = viewer.history.stream().filter(ClientboundBundlePacket.class::isInstance).toList();
            h.assertTrue(viewer.connection.isConnected() && completed.get() == 3 && bundles.size() == 1,
                    "A mixed deferred bundle must reach its connected viewer and complete exactly once");
            var children = new ArrayList<Object>();
            flatten(bundles.getFirst(), children);
            h.assertTrue(children.size() == 2 && children.getFirst() instanceof ClientboundLevelChunkWithLightPacket
                    && children.getLast() instanceof ClientboundBlockUpdatePacket,
                    "Only coherent chunk light and ordered safe children may be published");
        }
        h.succeed();
    }

    @GameTest
    public void closingDuringBatchPublicationFailsRemainingCallbacks(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 2); var viewer = new Viewer(h)) {
            viewer.channel.pipeline().addLast(new ChannelOutboundHandlerAdapter() {
                @Override public void write(ChannelHandlerContext ctx, Object message, ChannelPromise promise) {
                    ctx.write(message, promise);
                    if (message instanceof ClientboundChunkBatchStartPacket) {
                        ctx.flush();
                        ctx.close();
                    }
                }
            });
            var completions = new ArrayList<String>();
            viewer.connection.send(ClientboundChunkBatchStartPacket.INSTANCE,
                    future -> completions.add(future.isSuccess() ? "start sent" : "start failed"));
            var level = h.getLevel();
            var chunk = level.getChunkAt(viewer.player.blockPosition());
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null),
                    future -> completions.add(future.isSuccess() ? "chunk sent" : "chunk failed"));
            viewer.connection.send(new ClientboundChunkBatchFinishedPacket(1),
                    future -> completions.add(future.isSuccess() ? "end sent" : "end failed"));
            for (int tick = 0; tick < 100 && viewer.connection.isConnected(); tick++) viewer.tick(h);
            viewer.runtime.remove(viewer.player);
            viewer.pump();
            h.assertTrue(completions.equals(List.of("start sent", "chunk failed", "end failed")),
                    "A close after the first write must fail each unsent callback once in order: " + completions);
        }
        h.succeed();
    }

    @GameTest
    public void overflowCompletesRejectedFrameOnce(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 1); var viewer = new Viewer(h)) {
            var json = JsonParser.parseString(Files.readString(config.path)).getAsJsonObject();
            json.getAsJsonObject("budgets").addProperty("maxTrackedChunksPerViewer", 1);
            Files.writeString(config.path, json.toString());
            viewer.runtime.reload();
            for (int index = 0; index < 33; index++) viewer.sendChunk();
            var failed = new AtomicInteger();
            var level = h.getLevel();
            var chunk = level.getChunkAt(viewer.player.blockPosition());
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(chunk, level.getLightEngine(), null, null),
                    f -> { if (!f.isSuccess()) failed.incrementAndGet(); });
            viewer.pump();
            h.assertTrue(!viewer.connection.isConnected(), "Rejected frame must close the affected connection");
            viewer.runtime.remove(viewer.player);
            viewer.pump();
            h.assertTrue(failed.get() == 1, "Only the connection wrapper owns the rejected frame's callback");
        }
        h.succeed();
    }

    @GameTest
    public void distantEditDoesNotPrewarmTerrainForOtherViewers(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 16); var viewer = new Viewer(h)) {
            viewer.sendChunk();
            for (int tick = 0; tick < 100 && !viewer.hasChunk(); tick++) viewer.tick(h);
            h.assertTrue(viewer.hasChunk(), "Distant viewer must be registered and receive a chunk");
            var pos = viewer.player.blockPosition().offset(1024, 0, 0).atY(80);
            var level = h.getLevel();
            var previous = level.getBlockState(pos);
            try {
                WorkMetrics.reset();
                WorkMetrics.enabled = true;
                h.assertTrue(level.setBlock(pos, Blocks.STONE.defaultBlockState(), 2), "Fixture edit must change an untracked column");
                h.assertTrue(WorkMetrics.boundaryScans == 0,
                        "An unrelated viewer must leave the distant terrain cache cold");
            } finally {
                WorkMetrics.enabled = false;
                level.setBlock(pos, previous, 2);
            }
        }
        h.succeed();
    }

    @GameTest
    public void deferredBundleMustApplyNestedForgetBeforeNewChunk(GameTestHelper h) throws Exception {
        try (var config=new Settings(h,128); var v=new Viewer(h)) {
            v.sendChunk();
            for(int i=0;i<100 && !v.hasChunk();i++) v.tick(h);
            h.assertTrue(v.hasChunk(),"Source chunk must be delivered before the bundled unload");
            var cp=v.player.chunkPosition();var other=h.getLevel().getChunk(cp.x()+1,cp.z());
            var completed=new AtomicInteger();
            int before=v.history.size();
            v.connection.send(new ClientboundBundlePacket(List.of(
                    new ClientboundBundlePacket(List.of(new ClientboundForgetLevelChunkPacket(cp))),
                    new ClientboundLevelChunkWithLightPacket(other,h.getLevel().getLightEngine(),null,null))),
                    f -> {if(f.isSuccess())completed.incrementAndGet();});
            for(int i=0;i<100 && completed.get()==0;i++) v.tick(h);
            h.assertTrue(completed.get()==1 && v.runtime.inspect(v.player).startsWith("Tracked chunks=1;")
                    && v.runtime.inspect(v.player).contains("delivered chunks=1;"),
                    "Deferred nested forget must release old state and retain only the new chunk: "+v.runtime.inspect(v.player));
            var output=new ArrayList<Object>();
            for(var packet:v.history.subList(before,v.history.size())) {
                if(packet instanceof ClientboundBundlePacket bundle) for(var child:bundle.subPackets())
                    h.assertTrue(!(child instanceof ClientboundBundlePacket),"Deferred publication must flatten nested bundles for the vanilla codec");
                flatten(packet,output);
            }
            h.assertTrue(output.size()==2 && output.getFirst() instanceof ClientboundForgetLevelChunkPacket
                    && output.getLast() instanceof ClientboundLevelChunkWithLightPacket,
                    "The actual bundle must retain forget-before-chunk order");
        }
        h.succeed();
    }

    @GameTest
    public void bundledForgetMustUntrackChunk(GameTestHelper h) throws Exception {
        try (var config = new Settings(h,128); var v = new Viewer(h)) {
            v.sendChunk();
            for(int i=0;i<100 && !v.hasChunk();i++) v.tick(h);
            h.assertTrue(v.hasChunk() && v.runtime.inspect(v.player).startsWith("Tracked chunks=1;"), "Fixture must deliver its chunk");
            v.connection.send(new ClientboundBundlePacket(List.of(new ClientboundForgetLevelChunkPacket(v.player.chunkPosition()))));
            v.pump();
            h.assertTrue(v.runtime.inspect(v.player).startsWith("Tracked chunks=0;"), "Bundled forget must release chunk/mask/light state; "+v.runtime.inspect(v.player));
        }
        h.succeed();
    }

    @GameTest
    public void reloadCanRaiseActiveViewerTrackingLimit(GameTestHelper h) throws Exception {
        try (var config = new Settings(h, 1); var viewer = new Viewer(h)) {
            var json = JsonParser.parseString(Files.readString(config.path)).getAsJsonObject();
            var budgets = json.getAsJsonObject("budgets");
            budgets.addProperty("maxTrackedChunksPerViewer", 1);
            Files.writeString(config.path, json.toString());
            viewer.runtime.reload();
            viewer.sendChunk();
            for (int tick = 0; tick < 100 && !viewer.hasChunk(); tick++) viewer.tick(h);
            h.assertTrue(viewer.hasChunk(), "Viewer must fill its original tracking budget");

            budgets.addProperty("maxTrackedChunksPerViewer", 2);
            Files.writeString(config.path, json.toString());
            viewer.runtime.reload();
            var center = viewer.player.chunkPosition();
            var neighbor = h.getLevel().getChunk(center.x() + 1, center.z());
            viewer.connection.send(new ClientboundLevelChunkWithLightPacket(neighbor, h.getLevel().getLightEngine(), null, null));
            for (int tick = 0; tick < 100 && viewer.runtime.chunkBacklogged(viewer.player); tick++) viewer.tick(h);
            h.assertTrue(viewer.connection.isConnected() && viewer.runtime.inspect(viewer.player).contains("delivered chunks=2;"),
                    "An existing viewer must be able to use its increased limit: " + viewer.runtime.inspect(viewer.player));
        }
        h.succeed();
    }

    @GameTest
    public void reloadMustNotStrandAtomicChunkBundle(GameTestHelper h) throws Exception {
        try (var config=new Settings(h,2); var v=new Viewer(h)) {
            var cp=v.player.chunkPosition();
            var first=h.getLevel().getChunk(cp.x(),cp.z());var second=h.getLevel().getChunk(cp.x()+1,cp.z());
            v.connection.send(new ClientboundBundlePacket(List.of(
                    new ClientboundLevelChunkWithLightPacket(first,h.getLevel().getLightEngine(),null,null),
                    new ClientboundLevelChunkWithLightPacket(second,h.getLevel().getLightEngine(),null,null))));
            var json=JsonParser.parseString(Files.readString(config.path)).getAsJsonObject();
            json.getAsJsonObject("budgets").addProperty("maxQueuedChunksPerViewer",1);
            Files.writeString(config.path,json.toString());
            boolean rejected=false;
            try {v.runtime.reload();} catch(IllegalArgumentException expected) {rejected=true;}
            h.assertTrue(rejected,"Reload must reject a queue reduction that cannot prepare an already accepted atomic bundle");
        }
        h.succeed();
    }

    @GameTest
    public void explosionMustConcealAggregateOutsideNominalRadius(GameTestHelper h) throws Exception {
        var center=Vec3.atCenterOf(h.absolutePos(new BlockPos(2,2,2)).atY(30));
        float radius=4;
        var blast=new ServerExplosion(h.getLevel(),null,null,null,center,radius,false,Explosion.BlockInteraction.KEEP);
        var calculate=ServerExplosion.class.getDeclaredMethod("calculateExplodedPositions");calculate.setAccessible(true);
        @SuppressWarnings("unchecked") var actual=(List<BlockPos>)calculate.invoke(blast);
        Set<BlockPos> authorized=new HashSet<>();
        for(int y=(int)Math.floor(center.y-radius);y<=Math.floor(center.y+radius);y++)
            for(int z=(int)Math.floor(center.z-radius);z<=Math.floor(center.z+radius);z++)
                for(int x=(int)Math.floor(center.x-radius);x<=Math.floor(center.x+radius);x++) authorized.add(new BlockPos(x,y,z));
        long hidden=actual.stream().filter(p->!authorized.contains(p)).count();
        h.assertTrue(hidden>0,"Vanilla fixture must calculate blast cells outside nominal radius");
        var context=new PacketFilter.Context() {
            public net.minecraft.server.level.ServerLevel level(){return h.getLevel();}
            public ConcealmentPolicy policy(){return new ConcealmentPolicy(level().getMinY(),64);}
            public boolean isAuthorized(BlockPos p){return authorized.contains(p);}
            public boolean isEntityVisible(int id){return false;}
            public Map<Integer,SectionVisibility> masks(ChunkPos cp){return Map.of();}
        };
        var packet=new ClientboundExplodePacket(center,radius,actual.size(),Optional.empty(),ParticleTypes.EXPLOSION,
            SoundEvents.GENERIC_EXPLODE,WeightedList.<ExplosionParticleInfo>builder().build(),true);
        var safe=(ClientboundExplodePacket)PacketFilter.filter(packet,context);
        h.assertTrue(safe.blockCount()==0,"Explosion aggregate must be suppressed when actual blast includes hidden cells; hidden="+hidden+", leaked blockCount="+safe.blockCount());
        h.succeed();
    }

    private static final class Settings implements AutoCloseable {
        final Path path;final String original;final BlindstoneRuntime runtime;
        Settings(GameTestHelper h,int cap) throws Exception {
            this(h,cap,8192);
        }
        Settings(GameTestHelper h,int cap,int globalCap) throws Exception {
            runtime=BlindstoneRuntime.get(h.getLevel().getServer());
            path=FabricLoader.getInstance().getConfigDir().resolve("blindstone.json");original=Files.readString(path);
            var json=JsonParser.parseString(original).getAsJsonObject();
            json.addProperty("revealRangeBlocks",4);
            json.getAsJsonObject("budgets").addProperty("maxWorkNanosPerTick",50000000);
            json.getAsJsonObject("budgets").addProperty("maxQueuedChunksPerViewer",cap);
            json.getAsJsonObject("budgets").addProperty("maxGlobalQueuedChunks",globalCap);
            Files.writeString(path,json.toString());
            try {runtime.reload();} catch (Exception e) {Files.writeString(path,original);throw e;}
        }
        public void close() throws Exception {Files.writeString(path,original);runtime.reload();}
    }
    private static final class Viewer implements AutoCloseable {
        final ServerPlayer player;final Connection connection;final EmbeddedChannel channel;final BlindstoneRuntime runtime;
        final List<Object> history=new ArrayList<>();
        Viewer(GameTestHelper h) throws Exception {
            this(h.getLevel(),h.absolutePos(new BlockPos(2,2,2)).atY(340));
        }
        Viewer(ServerLevel level, BlockPos p) throws Exception {
            var server=level.getServer();runtime=BlindstoneRuntime.get(server);
            var profile=new GameProfile(UUID.randomUUID(),"blindstone_fix");
            player=new ServerPlayer(server,level,profile,ClientInformation.createDefault());
            level.getChunkAt(p);
            player.setPos(p.getX()+0.5,p.getY(),p.getZ()+0.5);
            connection=new Connection(PacketFlow.SERVERBOUND);channel=new EmbeddedChannel(connection);
            var listener=new ServerGamePacketListenerImpl(server,connection,player,CommonListenerCookie.createInitial(profile,false));
            var field=Connection.class.getDeclaredField("packetListener");field.setAccessible(true);field.set(connection,listener);
        }
        void sendChunk(){var level=player.level();connection.send(new ClientboundLevelChunkWithLightPacket(level.getChunkAt(player.blockPosition()),level.getLightEngine(),null,null));}
        void pump(){channel.runPendingTasks();Object p;while((p=channel.readOutbound())!=null)history.add(p);}
        boolean hasChunk(){return history.stream().anyMatch(ClientboundLevelChunkWithLightPacket.class::isInstance);}
        long chunkCount(){return history.stream().filter(ClientboundLevelChunkWithLightPacket.class::isInstance).count();}
        void tick(GameTestHelper h){runtime.beginTick();runtime.refresh(h.getLevel());LightWorkers.betweenTicks();pump();}
        public void close(){runtime.remove(player);TestPlayers.discard(player);channel.runPendingTasks();channel.finishAndReleaseAll();}
    }

    private static void flatten(Object packet,List<Object> output) {
        if(packet instanceof ClientboundBundlePacket bundle) for(var child:bundle.subPackets()) flatten(child,output);
        else output.add(packet);
    }
}
