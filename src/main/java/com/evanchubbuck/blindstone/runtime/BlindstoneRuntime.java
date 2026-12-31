package com.evanchubbuck.blindstone.runtime;

import com.evanchubbuck.blindstone.ChunkFilter;
import com.evanchubbuck.blindstone.ConcealmentPolicy;
import com.evanchubbuck.blindstone.SectionVisibility;
import com.evanchubbuck.blindstone.ViewerState;
import com.evanchubbuck.blindstone.TerrainBoundary;
import com.evanchubbuck.blindstone.visibility.GeometrySnapshot;
import com.evanchubbuck.blindstone.config.BlindstoneConfig;
import com.evanchubbuck.blindstone.config.ConfigManager;
import com.evanchubbuck.blindstone.diagnostics.BlindstoneDiagnostics;
import com.evanchubbuck.blindstone.network.LightScheduler;
import com.evanchubbuck.blindstone.network.PacketFilter;
import com.evanchubbuck.blindstone.visibility.VisibilityEvaluator;
import io.netty.channel.ChannelFutureListener;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.BlockPos;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Per-viewer filtered delivery. World capture and publication stay on the owning server thread. */
public final class BlindstoneRuntime {
    public static final int MAX_KNOWN_ENTITIES = 16384;
    private static final Map<MinecraftServer, BlindstoneRuntime> SERVERS = new ConcurrentHashMap<>();
    private final MinecraftServer server;
    private final ConfigManager configuration;
    private final Map<UUID, Session> viewers = new LinkedHashMap<>();
    private final BlindstoneDiagnostics diagnostics;
    private final LightScheduler.MemoryBudget lightMemory = new LightScheduler.MemoryBudget(128L * 1024 * 1024, LightScheduler.workers());
    private boolean failed;
    private boolean enabled = true;
    private boolean publishing;
    private long tick;
    private ServerLevel firstArrivalLevel;
    private long firstArrivalChunk;
    private ServerLevel secondArrivalLevel;
    private int arrivalCount;
    private int dispatchedArrivals;
    private long workSpentNanos;
    private long packetWorkNanos;
    private int rayWorkRemaining, trackingSteps;
    private ServerLevel firstLevel;
    private boolean reserveOtherLevel;
    private int reservedRayWork;
    private int streamingViewers;
    private boolean reserveArrival;

    public BlindstoneRuntime(MinecraftServer server, Path file) throws IOException {
        this.server = server;
        configuration = new ConfigManager(file);
        configuration.loadInitial(server.overworld());
        var loader = FabricLoader.getInstance();
        diagnostics = new BlindstoneDiagnostics(new BlindstoneDiagnostics.Versions(version(loader,"blindstone"),
                version(loader,"minecraft"),version(loader,"fabricloader"),version(loader,"fabric-api")));
        diagnostics.activation(BlindstoneDiagnostics.Activation.ENFORCING);
    }
    private static String version(FabricLoader loader,String id) {
        return loader.getModContainer(id).orElseThrow().getMetadata().getVersion().getFriendlyString();
    }
    public static void start(MinecraftServer server) {
        try { SERVERS.put(server,new BlindstoneRuntime(server,FabricLoader.getInstance().getConfigDir().resolve("blindstone.json"))); }
        catch (IOException|RuntimeException error) { throw new IllegalStateException("Blindstone cannot start safely; configuration or hooks failed",error); }
    }
    public static BlindstoneRuntime get(MinecraftServer server) { return SERVERS.get(server); }
    public static void stop(MinecraftServer server) {
        var runtime=SERVERS.remove(server);
        if(runtime!=null) runtime.viewers.values().forEach(Session::clearLighting);
    }
    public BlindstoneDiagnostics diagnostics() { return diagnostics; }
    public ConfigManager configuration() { return configuration; }
    public boolean admitsPlayers() { return !enabled||!failed; }
    public boolean enabled() { return enabled; }
    private void checkThread() { if(!server.isSameThread()) throw new IllegalStateException("Blindstone requires the owning server thread"); }
    private boolean protectedWorld(ServerPlayer player) { return enabled && supportedWorld(player.level()); }
    private boolean supportedWorld(ServerLevel level) { return level.dimension().equals(Level.OVERWORLD) || level.dimension().equals(Level.NETHER); }
    public boolean limitUnloads(ServerLevel level) {
        return enabled && !failed && supportedWorld(level) && !level.players().isEmpty();
    }
    private Connection connection(ServerPlayer p) {
        return ((com.evanchubbuck.blindstone.mixin.ServerCommonListenerAccess)p.connection).blindstone$connection();
    }
    private Session session(ServerPlayer player) {
        checkThread();
        var old=viewers.get(player.getUUID());
        if (old != null && old.player == player && old.level == player.level()
                && old.listener == player.connection) return old;
        if (old != null && old.level == player.level() && player.connection != null
                && old.listener == player.connection && old.transport == connection(player)) {
            // A respawn can replace the player while the same sender still awaits its batch ack.
            old.player = player;
            reset(old, false);
            return old;
        }
        if(old!=null) { old.clearLighting(); viewers.remove(player.getUUID()); }
        var config=configuration.current();
        if(viewers.size()>=config.settings().budgets().maxViewers()) throw new IllegalStateException("Blindstone viewer budget exhausted");
        var created=new Session(player,config);
        created.lights=new LightScheduler(16,128,lightMemory,created.level);
        created.lastSafeDelivery=tick;
        viewers.put(player.getUUID(),created);
        return created;
    }

    /** Returns true when the runtime owns deferred completion/publication of this frame. */
    public boolean intercept(ServerPlayer player,Packet<?> packet,ChannelFutureListener callback,boolean flush) {
        if(publishing) return interceptOwned(player,packet,callback,flush);
        long started=System.nanoTime();
        try {return interceptOwned(player,packet,callback,flush);}
        finally {packetWorkNanos+=System.nanoTime()-started;}
    }
    private boolean interceptOwned(ServerPlayer player,Packet<?> packet,ChannelFutureListener callback,boolean flush) {
        checkThread();
        if(!protectedWorld(player)) { remove(player); return false; }
        if(failed) throw new IllegalStateException("Blindstone is unavailable");
        var s=session(player);
        if(s.trustedPacket==packet) return false;
        if(packet instanceof ClientboundChunkBatchStartPacket) {
            if(s.openBatch!=null) throw new IllegalStateException("Nested vanilla chunk batch");
            checkFrameCapacity(s);
            s.openBatch=new Batch(true,tick);
            s.openBatch.frames.add(new Frame(packet,callback,flush));
            return true;
        }
        if(packet instanceof ClientboundChunkBatchFinishedPacket finish) {
            if(s.openBatch==null) throw new IllegalStateException("Chunk batch finish without start");
            if(finish.batchSize()!=s.openBatch.chunkCount) throw new IllegalStateException("Chunk batch count mismatch");
            var batch = s.openBatch;
            checkFrameCapacity(s);
            batch.frames.add(new Frame(packet,callback,flush));
            s.openBatch = null;
            submit(s, batch);
            return true;
        }
        if(packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            checkFrameCapacity(s);
            long key=ChunkPos.pack(chunk.x(),chunk.z());
            track(s,key);
            // Include the accepted destination body before its very first chunk is frozen for light.
            collectSafety(s,false);
            if(s.openBatch!=null) { s.openBatch.frames.add(new Frame(packet,callback,flush)); s.openBatch.chunkCount++; }
            else { var batch=new Batch(false,tick); batch.frames.add(new Frame(packet,callback,flush)); batch.chunkCount=1; submit(s,batch); }
            return true;
        }
        if(packet instanceof ClientboundLightUpdatePacket update) {
            engineUpdate(s, update);
            if(flush) connection(player).flushChannel();
            complete(s,callback,null);
            return true;
        }
        if(packet instanceof ClientboundBundlePacket bundle) {
            var batch = new Batch(false, tick);
            batch.frames.add(new Frame(packet, callback, flush));
            boolean deferred = !batch.keys().isEmpty();
            validateBundle(bundle, deferred, false);
            if (!deferred) return false;
            if (s.openBatch != null) throw new IllegalStateException("Nested chunk bundle inside batch");
            if (batch.keys().size() > batchLimit(player)) throw new IllegalStateException("Atomic chunk bundle exceeds preparation capacity");
            checkFrameCapacity(s);
            acceptBundle(s, bundle);
            collectSafety(s, false);
            submit(s, batch);
            return true;
        }
        return false;
    }

    private static boolean validateBundle(Packet<?> packet, boolean deferred, boolean seenPayload) {
        if(packet instanceof ClientboundBundlePacket bundle) {
            for(var child:bundle.subPackets()) seenPayload=validateBundle(child,deferred,seenPayload);
            return seenPayload;
        }
        if (packet instanceof ClientboundChunkBatchStartPacket || packet instanceof ClientboundChunkBatchFinishedPacket)
            throw new IllegalStateException("Vanilla batch framing inside a bundle");
        if (!deferred) return false;
        // These controls must never be overtaken by a later standalone correction
        // or protocol change while this bundle waits for filtered chunk light.
        if(packet instanceof ClientboundPlayerPositionPacket || packet instanceof ClientboundRespawnPacket
                || packet instanceof ClientboundStartConfigurationPacket)
            throw new IllegalStateException("Cannot defer a player or protocol transition with chunk data");
        if(packet instanceof ClientboundForgetLevelChunkPacket) {
            if (seenPayload)
                throw new IllegalStateException("Unsupported state transition inside chunk delivery (chunk forget must precede world data)");
            return false;
        }
        return seenPayload || !(packet instanceof ClientboundLightUpdatePacket);
    }
    private void acceptBundle(Session s,Packet<?> packet) {
        if(packet instanceof ClientboundBundlePacket bundle) {
            for(var child:bundle.subPackets()) acceptBundle(s,child);
        } else if(packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            track(s,ChunkPos.pack(chunk.x(),chunk.z()));
        } else transition(s,packet);
    }

    private static Set<Long> collectChunkKeys(Packet<?> packet) {
        Set<Long> keys=new HashSet<>();
        if(packet instanceof ClientboundLevelChunkWithLightPacket chunk) keys.add(ChunkPos.pack(chunk.x(),chunk.z()));
        else if(packet instanceof ClientboundBundlePacket bundle) for(var p:bundle.subPackets()) keys.addAll(collectChunkKeys(p));
        return keys;
    }
    public int batchLimit(ServerPlayer player) {
        if (!protectedWorld(player)) return Integer.MAX_VALUE;
        var limits = configuration.current().settings().budgets();
        return Math.min(limits.maxQueuedChunksPerViewer(), limits.maxGlobalQueuedChunks());
    }

    // Each closed frame group acquires all distinct slots together. A blocked group owns
    // none, and new refresh work cannot take capacity ahead of the oldest waiter.
    private final LinkedHashMap<Batch, Session> waiting = new LinkedHashMap<>();

    private void submit(Session s, Batch batch) {
        s.batches.add(batch);
        waiting.put(batch, s);
        admitBatches();
        if (batch.group == null || batch.hasSuffix()) {
            diagnostics.increment(BlindstoneDiagnostics.Counter.OVERLOADS);
            // A queued refresh for a later member must yield its slot, even
            // across viewers. It must not publish ahead of the ordered batch.
            for (long key : batch.keys()) {
                if (s.reserved.contains(key)) continue;
                if (s.pending.remove(key) != null) s.lights.forget(ChunkPos.unpack(key));
                s.deferred.add(key);
            }
            admitBatches();
        }
    }

    private void admitBatches() {
        var limits = configuration.current().settings().budgets();
        while (!waiting.isEmpty()) {
            var entry = waiting.firstEntry();
            var s = entry.getValue();
            var batch = entry.getKey();
            // An oversized stream retains its place until the suffix can start.
            // If the whole prefix was forgotten, select again before sending a start.
            if (batch.group != null && !batch.group.isEmpty()) return;
            var group = batch.nextGroup(Math.min(limits.maxQueuedChunksPerViewer(), limits.maxGlobalQueuedChunks()));
            int needed = 0;
            for (long key : group) {
                if (s.reserved.contains(key)) return; // a repeated send waits for publication
                if (!s.pending.containsKey(key)) needed++;
            }
            if (s.pending.size() + needed > limits.maxQueuedChunksPerViewer() || !globalSpace(needed)) return;
            batch.group = group;
            for (long key : group) {
                s.reserved.add(key);
                s.deferred.remove(key);
                if (!s.pending.containsKey(key)) enqueueGeneration(s, key);
            }
            if (batch.hasSuffix()) return;
            waiting.pollFirstEntry();
        }
    }

    private void published(Session s, Batch batch) {
        if (batch.frames.isEmpty()) {
            s.batches.remove();
            waiting.remove(batch);
        } else {
            batch.advance();
        }
        admitBatches();
    }

    private void checkFrameCapacity(Session s) {
        int count=s.batches.stream().mapToInt(b->b.frames.size()).sum()+(s.openBatch==null?0:s.openBatch.frames.size());
        // A vanilla batch can contain up to 64 chunks even with one preparation slot.
        int limit=configuration.current().settings().budgets().maxQueuedChunksPerViewer()+32;
        if(s.openBatch!=null) limit=Math.max(limit,66);
        if(count>=limit)
            throw new IllegalStateException("Blindstone deferred delivery queue exhausted");
    }
    public boolean chunkBacklogged(ServerPlayer player) {
        var s=viewers.get(player.getUUID());
        return protectedWorld(player)&&s!=null&&(!s.batches.isEmpty()||s.openBatch!=null);
    }

    public Packet<?> filter(ServerPlayer player,Packet<?> packet) {
        checkThread();
        if(!protectedWorld(player)) { remove(player);return packet; }
        if(failed) throw new IllegalStateException("Blindstone is unavailable");
        var s=session(player);
        if(s.trustedPacket==packet) return packet;
        long start=System.nanoTime();
        try {
            var safe=PacketFilter.filter(packet,new Context(s,null));
            diagnostics.hookLoaded(BlindstoneDiagnostics.PacketPath.DIRECT_CONNECTION);
            diagnostics.observed(BlindstoneDiagnostics.PacketPath.DIRECT_CONNECTION,safe!=packet);
            diagnostics.enforcement(BlindstoneDiagnostics.PacketPath.DIRECT_CONNECTION,true);
            if(safe==null) diagnostics.increment(BlindstoneDiagnostics.Counter.DROPPED_PACKETS);
            else if(safe!=packet) diagnostics.increment(BlindstoneDiagnostics.Counter.FILTERED_PACKETS);
            return safe;
        } finally {
            long cost=System.nanoTime()-start;
            diagnostics.timing(BlindstoneDiagnostics.Timing.PACKET_FILTER,cost);
            if(!publishing) packetWorkNanos+=cost;
        }
    }
    private void engineUpdate(Session s, ClientboundLightUpdatePacket update) {
        // Engine-equivalent Nether views use every section. Reconstructed views
        // only need the safe upper boundary in addition to geometry invalidation.
        int firstSafe=s.engineLight ? 0 : (s.policy.exteriorMinY()+16-s.level.getMinY())/16+1;
        var data=update.lightData();
        if(data.skyYMask().nextSetBit(firstSafe)>=0||data.blockYMask().nextSetBit(firstSafe)>=0
                ||data.emptySkyYMask().nextSetBit(firstSafe)>=0||data.emptyBlockYMask().nextSetBit(firstSafe)>=0)
            refreshLight(s,new ChunkPos(update.x(),update.z()));
    }

    private boolean transition(Session s, Packet<?> packet) {
        if (packet instanceof ClientboundLightUpdatePacket update) {
            engineUpdate(s, update);
            return false;
        }
        if (packet instanceof ClientboundPlayerPositionPacket) {
            requestArrival(s.player);
            reset(s, true);
            if (!s.clientChunks.isEmpty() && !s.clientChunks.contains(s.player.chunkPosition().pack())) {
                s.arrival = s.player.chunkPosition();
                s.arrivalTick = tick;
            }
        }
        if (packet instanceof ClientboundRespawnPacket || packet instanceof ClientboundStartConfigurationPacket) reset(s, false);
        if(packet instanceof ClientboundForgetLevelChunkPacket forget) forget(s,forget.pos().pack());
        if(packet instanceof ClientboundBlockEntityDataPacket entity) {
            var pending=s.pending.get(ChunkPos.pack(entity.getPos()));
            if(pending!=null) pending.prepared=null;
        }
        return true;
    }

    private long reservedMaskBytes() {
        long bytes = 0;
        for (var viewer : viewers.values()) bytes += viewer.maskBytesPerChunk() * viewer.maskReservations.size();
        return bytes;
    }
    // Tracked chunks with no private knowledge store no bitsets. Reserve both sent and
    // pending capacity before the first mask enters a session or a frozen light halo.
    private void desire(Session s, long key, Map<Integer, SectionVisibility> masks) {
        if (masks.isEmpty()) return;
        if (!s.maskReservations.contains(key)) {
            if (reservedMaskBytes() + s.maskBytesPerChunk() > configuration.current().settings().budgets().maxMaskBytes())
                throw new IllegalStateException("Blindstone visibility mask budget exhausted");
            s.maskReservations.add(key);
        }
        s.publicChunks.remove(key);
        s.desired.merge(key, masks, BlindstoneRuntime::union);
    }

    private void track(Session s,long key) {
        if(s.state.phase(key)!=ViewerState.Phase.UNTRACKED) return;
        var budgets = configuration.current().settings().budgets();
        int global = 0;
        if (viewers.size() * budgets.maxTrackedChunksPerViewer() > budgets.maxGlobalTrackedChunks())
            for (var viewer : viewers.values()) global += viewer.state.trackedCount();
        if (s.state.trackedCount() >= budgets.maxTrackedChunksPerViewer()
                || global >= budgets.maxGlobalTrackedChunks() || !s.state.track(key))
            throw new IllegalStateException("Blindstone tracking memory budget exhausted");
        if(s.job!=null&&s.job.intersectsChanged(ChunkPos.unpack(key)))s.job=null;
        s.dirty=true;
        // bodySafety holds only tracked private cells. Check the full cached
        // sweep when a new chunk enters tracking without a change of position.
        if (s.safetyResult != null && s.safetyResult.chunks().containsKey(key)) s.lastCollectedSafety = null;
    }
    private void queueChunk(Session s,long key) {
        if(s.state.phase(key)==ViewerState.Phase.UNTRACKED) return;
        if(s.pending.containsKey(key)) return;
        if (!s.reserved.contains(key) && (!s.clientChunks.contains(key) || !hasQueueSpace(s))) {
            // At most one key per tracked chunk. Never retain stale masks or jobs while waiting.
            if (s.deferred.add(key)) diagnostics.increment(BlindstoneDiagnostics.Counter.OVERLOADS);
            return;
        }
        s.deferred.remove(key);
        enqueueGeneration(s, key);
    }
    private void enqueueGeneration(Session s, long key) {
        Map<Integer,SectionVisibility> target=view(s,key,overdue(s,key));
        if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.queued++;
        s.pending.put(key,new Pending(key,target,++s.generation,tick));
    }
    /** Edits have restarted this chunk for half a second without one delivery in between. From here
     * its queued work holds only cells no edit can revoke, and completed sight skips the queue. */
    private boolean overdue(Session s,long key) {
        var since=s.interruptedSince.get(key);
        return since!=null&&tick-since>=10;
    }
    /** Sight that is left out here stays desired, so finishChunk queues it right after delivery. */
    private static Map<Integer,SectionVisibility> view(Session s,long key,boolean irrevocable) {
        if (s.state.phase(key) == ViewerState.Phase.UNTRACKED) return Map.of();
        return union(s.state.deliveredSections(key),(irrevocable?s.bodySafety:s.desired).getOrDefault(key,Map.of()));
    }
    private boolean hasQueueSpace(Session s) {
        var budgets = configuration.current().settings().budgets();
        return waiting.isEmpty() && s.pending.size() < budgets.maxQueuedChunksPerViewer() && globalSpace(1);
    }

    private boolean globalSpace(int needed) {
        var budgets = configuration.current().settings().budgets();
        if (viewers.size() * budgets.maxQueuedChunksPerViewer() <= budgets.maxGlobalQueuedChunks()) return true;
        int queued = 0;
        for (var viewer : viewers.values()) queued += viewer.pending.size();
        return queued + needed <= budgets.maxGlobalQueuedChunks();
    }

    private void retryDeferred(Session s) {
        if (!s.batches.isEmpty() && tick - s.batches.peek().tick > 200)
            throw new IllegalStateException("Protected chunk batch stalled for over 200 ticks");
        admitBatches();
        for (var it = s.deferred.iterator(); it.hasNext() && hasQueueSpace(s); ) {
            long key = it.next();
            if (!s.clientChunks.contains(key)) continue;
            it.remove();
            enqueueGeneration(s, key);
        }
    }

    private void forget(Session s,long key) {
        if (s.opening != null && ChunkPos.pack(s.opening) == key) s.opening = null;
        s.deferred.remove(key);
        s.reserved.remove(key);
        for (var batch : s.batches) batch.forget(key);
        // Preserve the source count for finish validation. A later re-track of the same
        // coordinate must not resurrect an earlier, cancelled frame.
        if (s.openBatch != null) {
            var frames = s.openBatch.frames.iterator();
            while (frames.hasNext()) {
                var frame = frames.next();
                if (frame.packet instanceof ClientboundLevelChunkWithLightPacket chunk
                        && ChunkPos.pack(chunk.x(), chunk.z()) == key) {
                    frames.remove();
                    complete(s, frame.callback, null);
                }
            }
        }
        s.publicChunks.remove(key);
        s.maskReservations.remove(key);
        s.interruptedSince.remove(key);
        if(s.bodySafety.containsKey(key)) {
            var body=new HashMap<>(s.bodySafety);body.remove(key);s.bodySafety=body;
        }
        s.state.untrack(key);s.lightContexts.remove(key);s.clientChunks.remove(key);s.pending.remove(key);s.desired.remove(key);
        var removed = ChunkPos.unpack(key);
        s.lights.forget(removed);
        s.entityVisibility.clear();
        for (int z = removed.z()-1; z <= removed.z()+1; z++) for (int x = removed.x()-1; x <= removed.x()+1; x++) {
            long neighbor = ChunkPos.pack(x,z);
            var pending = s.pending.get(neighbor);
            var delivered = s.lightContexts.get(neighbor);
            boolean stale = delivered != null && !delivered.masks(removed).isEmpty();
            if (stale) {
                s.lightContexts.remove(neighbor);
                s.publicChunks.remove(neighbor);
            }
            if (stale || pending != null && pending.context != null && !pending.context.masks(removed).isEmpty()) {
                s.lights.forget(new ChunkPos(x,z));
                if (pending != null) enqueueGeneration(s, neighbor);
                else queueChunk(s, neighbor);
            }
        }
        s.job=null;s.dirty=true;s.safetyResult=null;s.lastCollectedSafety=null;
    }

    public void beginTick() {
        checkThread();
        if (tick != 0) {
            // Vanilla can send chunks after the final world refresh. Account for
            // those writes in the tick that sent them, before inbound actions.
            chargePackets();
            diagnostics.timing(BlindstoneDiagnostics.Timing.TICK_WORK,workSpentNanos);
        }
        reserveArrival = false;
        firstLevel = null;
        firstArrivalLevel = secondArrivalLevel = null;
        arrivalCount = dispatchedArrivals = 0;
        reserveOtherLevel = false;
        reservedRayWork = 0;
        streamingViewers = 0;
        tick++;workSpentNanos=0;rayWorkRemaining=configuration.current().settings().budgets().maxGeometryChecksPerTickGlobal();
        trackingSteps = rayWorkRemaining;
        for(var s:List.copyOf(viewers.values())) {
            if(s.player.isRemoved()||!s.player.connection.isAcceptingMessages()) remove(s.player);
            else {s.rayWorkUsed=0;}
        }
        updateCounts();
    }

    /** A later packet in the same queue may wait for a cold chunk. Only expedite the
     * miner's own confirmed opening. Everyone else follows the ordinary refresh. */
    public void afterBlockBreak(ServerPlayer miner, BlockPos pos) {
        checkThread();
        if (!enabled || failed || publishing || !hasWorkBudget()) return;
        var s = viewers.get(miner.getUUID());
        if (s == null || s.player != miner || s.level != miner.level() || !pos.equals(s.opening)
                || s.lastExpeditedBreak == tick || miner.isRemoved() || !miner.connection.isAcceptingMessages()) return;
        s.lastExpeditedBreak = tick;
        s.publishedBreak = null;
        try {
            publishExposedOre(s, true);
        } catch (RuntimeException error) {
            deliveryFailed(s, error);
        }
    }

    public boolean canExpediteBreak(ServerPlayer miner) {
        checkThread();
        var s = viewers.get(miner.getUUID());
        return enabled && !failed && s != null && s.player == miner && s.level == miner.level()
                && s.lastExpeditedBreak != tick;
    }

    /** Only the filtered, flushed update for this miner can release a prediction. */
    public boolean publishedBreak(ServerPlayer miner, BlockPos pos) {
        checkThread();
        var s = viewers.get(miner.getUUID());
        if (!enabled || failed || s == null || s.player != miner || s.level != miner.level()
                || s.lastExpeditedBreak != tick || !pos.equals(s.publishedBreak)
                || !s.clientChunks.contains(ChunkPos.pack(pos))) return false;
        var chunk = s.level.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4);
        return chunk != null && chunk.getBlockState(pos).isAir() && authorized(s, pos);
    }

    private void chargePackets() {
        if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled)
            com.evanchubbuck.blindstone.diagnostics.WorkMetrics.chargedPacketNanos += packetWorkNanos;
        workSpentNanos += packetWorkNanos;
        packetWorkNanos = 0;
    }

    public void refresh(ServerLevel level) {
        checkThread();
        if(!enabled||failed||!supportedWorld(level)||publishing) return;
        chargePackets();
        // Each dimension ticks independently. Advancing one shared cursor twice per
        // tick starves alternate viewers when the first job uses the whole slice.
        var sessions = new ArrayList<Session>();
        for (var viewer : viewers.values()) if (viewer.level == level) sessions.add(viewer);
        if (sessions.isEmpty()) return;
        streamingViewers = 0;
        for (var s : sessions) if (!s.batches.isEmpty()) streamingViewers++;
        if (firstLevel == null) firstLevel = level;
        reserveOtherLevel = firstLevel == level && sessions.size() < viewers.size();
        reservedRayWork = reserveOtherLevel ? (configuration.current().settings().budgets().maxGeometryChecksPerTickGlobal()
                + (tick % 4 == 2 ? 1 : 0)) / 2 : 0;
        int start = Math.floorMod(tick, sessions.size());
        // Let small, local discoveries share the slice before a full lighting job consumes it.
        for (int i = 0; i < sessions.size() && hasWorkBudget(); i++) {
            var s = sessions.get((start + i) % sessions.size());
            if (s.opening == null || !s.player.connection.isAcceptingMessages()) continue;
            try {
                publishExposedOre(s, false);
            } catch (RuntimeException error) {
                deliveryFailed(s, error);
            }
        }
        for (int i = 0; i < sessions.size() && hasWorkBudget(); i++) {
            var s = sessions.get((start + i) % sessions.size());
            if (s.arrival == null) continue;
            if (!s.batches.isEmpty()) prepareArrival(s.player);
            if (s.arrival != null && s.batches.isEmpty() && hasWorkBudget()) sendTrackedArrival(s);
        }
        // Leave room for sendNextChunks later in this tick. Release it before
        // the sender runs, without increasing the configured global limit.
        for (var s : sessions) {
            if (s.arrival != null && s.batches.isEmpty() && holdForArrival(s.player)) {
                reserveArrival = true;
                break;
            }
        }
        for(int i=0;i<sessions.size();i++) {
            var s=sessions.get((start+i)%sessions.size());
            if (!s.player.connection.isAcceptingMessages()) continue;
            try {
                long safetyStart=System.nanoTime();
                if (!collectSafety(s,true)) {
                    workSpentNanos += System.nanoTime() - safetyStart;
                    int limit = s.clientChunks.isEmpty() ? 200
                            : configuration.current().settings().budgets().movementDeliveryDeadlineTicks();
                    if (tick - s.lastSafeDelivery > limit)
                        throw new IllegalStateException("Destination unavailable beyond movement safety deadline");
                    continue;
                }
                retryDeferred(s);
                workSpentNanos+=System.nanoTime()-safetyStart;
                // A destination chunk entering tracking invalidates intersecting sight.
                // Avoid building a full snapshot that cannot authorize that chunk yet.
                // Repeated edits restart sight, which can use every slice on a slow host.
                // Give a delivery that has waited for half a second the first turn on alternate rotations,
                // so every viewer gets both orders while it is first in line.
                if (Math.floorDiv(tick, sessions.size()) % 2 == 0 && !s.pending.isEmpty() && (!s.batches.isEmpty() && tick - s.batches.peek().tick >= 10
                        || s.pending.keySet().stream().anyMatch(key -> overdue(s, key)))) {
                    if (hasWorkBudget()) prepareLighting(s);
                    if (hasWorkBudget()) publishReady(s);
                }
                if (hasWorkBudget() && s.state.phase(s.player.chunkPosition().pack()) != ViewerState.Phase.UNTRACKED)
                    refreshSight(s);
                if (hasWorkBudget() && !s.pending.isEmpty()) prepareLighting(s);
                if (hasWorkBudget() && (!s.pending.isEmpty() || !s.batches.isEmpty())) publishReady(s);
                publishLateSafety(s);
                if(!s.clientChunks.contains(s.player.chunkPosition().pack())) {
                    if(tick-s.lastSafeDelivery>200) throw new IllegalStateException("Initial protected chunks could not be prepared within ten seconds");
                } else if(!bodySafetyDelivered(s)) {
                    if(tick-s.lastSafeDelivery>configuration.current().settings().budgets().movementDeliveryDeadlineTicks())
                        throw new IllegalStateException("Movement-safe view could not be delivered before deadline");
                } else s.lastSafeDelivery=tick;
            } catch(RuntimeException error) {
                deliveryFailed(s, error);
            }
        }
        updateCounts();
    }

    private void deliveryFailed(Session s, RuntimeException error) {
        diagnostics.failed(BlindstoneDiagnostics.Subsystem.PACKET_GATE, BlindstoneDiagnostics.Failure.INTERNAL_ERROR);
        org.slf4j.LoggerFactory.getLogger("blindstone").error("Filtered delivery failed", error);
        disconnect(s.player, "Blindstone could not safely prepare your world view: " + error.getMessage());
    }

    // One hint per viewer. Later edits may overwrite it. Ordinary discovery still runs
    // for obscured samples, partial blocks, emitters and any work we could not afford.
    private void publishExposedOre(Session s, boolean confirmedBreak) {
        long start = System.nanoTime();
        // A known air cell still passes through the ordinary packet filter. Its cost is
        // already part of this elapsed interval, so include it only once.
        long packetsAtStart = packetWorkNanos;
        long allowance = workLimit() - workSpentNanos - packetsAtStart;
        BlockPos opening = s.opening;
        boolean mayRetry = !s.retriedOpening;
        s.opening = null;
        s.retriedOpening = false;
        try {
            var eyes = s.player.getEyePosition();
            var settings = configuration.current().settings();
            int range = Math.min(7, settings.revealRangeBlocks());
            var source = s.level.getChunkSource();
            var wall = source.getChunkNow(opening.getX() >> 4, opening.getZ() >> 4);
            if (wall == null || !wall.getBlockState(opening).isAir()
                    || !s.clientChunks.contains(ChunkPos.pack(opening))) return;
            // Immediately after teleport, body safety may have arrived before the wall.
            // Use fresh eye rays for the new air cell. Exterior eyes may discover only ore.
            boolean sent = false;
            if (!authorized(s, opening)) {
                if (eyes.distanceToSqr(Vec3.atCenterOf(opening)) > range * range
                        || !s.policy.protects(s.level, BlockPos.containing(eyes))
                        || !publishVisibleCell(s, eyes, opening, start, allowance)) return;
                sent = true;
            } else if (confirmedBreak) {
                // Vanilla broadcasts known wall changes later. Deliver the air too, so
                // both halves of the opening reach the miner before the next packet.
                s.player.connection.send(new ClientboundBlockUpdatePacket(opening, wall.getBlockState(opening)));
                sent = true;
            }
            for (var direction : net.minecraft.core.Direction.values()) {
                if (System.nanoTime() - start >= allowance) break;
                var target = opening.relative(direction);
                var center = Vec3.atCenterOf(target);
                long key = ChunkPos.pack(target);
                if (!s.policy.protects(target.getY()) || !s.clientChunks.contains(key)
                        || eyes.distanceToSqr(center) > range * range) continue;
                var chunk = source.getChunkNow(target.getX() >> 4, target.getZ() >> 4);
                if (chunk == null) continue;
                var state = chunk.getBlockState(target);
                if (!s.policy.ores().hides(state, target.getY()) || state.hasBlockEntity()
                        || state.getLightEmission() != 0 || state.getLightDampening() != 15
                        || !state.isSolidRender() || authorized(s, target)) continue;
                sent |= publishVisibleCell(s, eyes, target, start, allowance);
            }
            // Preserve batching mode even when the listener has suspended writes.
            if (sent) {
                connection(s.player).flushChannel();
                if (confirmedBreak) s.publishedBreak = opening;
            }
        } finally {
            // The slice may end between the air and ore packets. Keep only the coordinate
            // for one more refresh. Both the wall state and all rays are checked again.
            if (mayRetry && s.opening == null && (System.nanoTime() - start >= allowance || rayWorkRemaining <= reservedRayWork
                    || s.rayWorkUsed >= configuration.current().settings().budgets().maxGeometryChecksPerTickPerViewer())) {
                s.opening = opening;
                s.retriedOpening = true;
            }
            workSpentNanos += System.nanoTime() - start - (packetWorkNanos - packetsAtStart);
        }
    }

    /** The edit is a scheduling hint only. Authorize exactly one cell in an already delivered chunk. */
    private boolean publishVisibleCell(Session s, Vec3 eyes, BlockPos target, long start, long allowance) {
        int remaining = Math.min(512, Math.min(rayWorkRemaining - reservedRayWork,
                configuration.current().settings().budgets().maxGeometryChecksPerTickPerViewer() - s.rayWorkUsed));
        if (remaining <= 0 || System.nanoTime() - start >= allowance) return false;
        var geometry = VisibilityEvaluator.captureSight(s.level, eyes, Vec3.atCenterOf(target), 1024);
        var sight = VisibilityEvaluator.blockSight(geometry, eyes, target, remaining);
        rayWorkRemaining -= sight.rayWork();
        s.rayWorkUsed += sight.rayWork();
        if (!sight.clear() || !sight.complete()) return false;
        var bits = new java.util.BitSet();
        bits.set(SectionVisibility.index(target.getX() & 15, target.getY() & 15, target.getZ() & 15));
        var masks = Map.of(target.getY() >> 4, SectionVisibility.from(bits));
        long key = ChunkPos.pack(target);
        desire(s, key, masks);
        publishImmediate(s, key, masks);
        return true;
    }

    /** Cells entered while the first chunk's light was running follow it in the same refresh. */
    private void publishLateSafety(Session s) {
        for (var entry : s.bodySafety.entrySet()) {
            if (s.clientChunks.contains(entry.getKey())) publishImmediate(s, entry.getKey(), entry.getValue());
        }
    }

    private void restart(Session s, long key) {
        s.interruptedSince.putIfAbsent(key, tick);
        s.pending.remove(key);
        s.lights.forget(ChunkPos.unpack(key));
        queueChunk(s, key);
    }

    private VisibilityEvaluator.SafetyInput safetyInput(Session s) {
        var paths=new ArrayList<VisibilityEvaluator.BodyPath>();
        paths.add(new VisibilityEvaluator.BodyPath(s.player.getBoundingBox(),s.previousBody));
        Entity vehicle=s.player.getRootVehicle();
        if(vehicle!=s.player) paths.add(new VisibilityEvaluator.BodyPath(vehicle.getBoundingBox(),
                vehicle.getId()==s.previousVehicleId?s.previousVehicle:null));
        return new VisibilityEvaluator.SafetyInput(paths,VisibilityEvaluator.DEFAULT_ACCEPTED_MOVEMENT);
    }
    private boolean collectSafety(Session s,boolean publish) {
        var input=safetyInput(s);
        if(!input.equals(s.lastCollectedSafety)||publish&&!s.safetyPublished) {
            var result=safetyResult(s,input);
            // Respawn or dimension entry can precede the destination's FULL chunk.
            // Retry without advancing the accepted sweep or publishing a partial view.
            if (!result.safetyComplete()) {
                s.safetyResult = null;
                s.lastCollectedSafety = null;
                return false;
            }
            s.lastCollectedSafety=input;s.safetyPublished=publish;
            // Keep every accepted cell of a chunk until its first delivery, however far the body moves.
            var body=new HashMap<Long,Map<Integer,SectionVisibility>>();
            result.chunks().forEach((key,masks)->{
                if(s.state.phase(key)==ViewerState.Phase.UNTRACKED) return;
                var needed=privateMasks(s,key,masks,false);
                if(!needed.isEmpty()) body.put(key,needed);
            });
            s.bodySafety.forEach((key,masks)->{if(!s.clientChunks.contains(key)&&s.state.phase(key)!=ViewerState.Phase.UNTRACKED) body.merge(key,masks,BlindstoneRuntime::union);});
            s.bodySafety=body;
            body.forEach((key,masks)-> {
                desire(s, key, masks);
                if (publish && s.clientChunks.contains(key)) publishImmediate(s,key,masks);
                else if (!s.clientChunks.contains(key)) {
                    var initial = s.pending.get(key);
                    // Once light has started, let it finish. Restarting for every cell a fast body
                    // enters could never complete. refresh() sends late cells with the first chunk.
                    if (initial != null && initial.context == null && !covers(initial.masks, masks)) {
                        restart(s, key);
                    }
                }
            });
        }
        if(publish) {
            s.previousBody=s.player.getBoundingBox();
            var vehicle=s.player.getRootVehicle();
            s.previousVehicle=vehicle==s.player?null:vehicle.getBoundingBox();
            s.previousVehicleId=vehicle==s.player?-1:vehicle.getId();
        }
        return true;
    }
    private VisibilityEvaluator.Result safetyResult(Session s,VisibilityEvaluator.SafetyInput input) {
        if(input.equals(s.cachedSafetyInput)&&s.safetyResult!=null) return s.safetyResult;
        int bound=VisibilityEvaluator.safetySnapshotBlockBound(input);
        if(bound>8192) throw new IllegalStateException("Accepted movement safety exceeds the explicit 16-block/body budget");
        if(input.bodies().stream().allMatch(path->path.body().minY-VisibilityEvaluator.SAFETY_MARGIN>=s.policy.maxY()
                &&(path.previousBody()==null||path.previousBody().minY-VisibilityEvaluator.SAFETY_MARGIN>=s.policy.maxY()))) {
            s.cachedSafetyInput=input;
            return s.safetyResult=new VisibilityEvaluator.Result(Map.of(),true,true,0,0,0,0);
        }
        var snapshot=VisibilityEvaluator.captureSafety(s.level,input,8192);
        s.cachedSafetyInput=input;
        s.safetyResult=VisibilityEvaluator.evaluateSafety(snapshot,input,s.policy);
        return s.safetyResult;
    }
    private void publishImmediate(Session s,long key,Map<Integer,SectionVisibility> masks) {
        if(!addsKnowledge(s.state,key,masks)) return;
        var chunk=s.level.getChunkSource().getChunkNow(ChunkPos.getX(key),ChunkPos.getZ(key));
        if(chunk==null) throw new IllegalStateException("Immediate update chunk vanished");
        var plan=s.state.queue(key,masks);
        s.publishingMasks=Map.of(key,union(s.state.deliveredSections(key),masks));publishing=true;
        try {
            for (var entry : masks.entrySet()) for (int index = entry.getValue().nextRevealedIndex(0);
                    index >= 0; index = entry.getValue().nextRevealedIndex(index + 1)) {
                int x = index & 15, z = (index >> 4) & 15, y = index >> 8;
                if (s.state.delivered(key, entry.getKey()).isRevealed(x, y, z)) continue;
                var pos=new BlockPos(ChunkPos.getX(key)*16+x,entry.getKey()*16+y,ChunkPos.getZ(key)*16+z);
                s.player.connection.send(new ClientboundBlockUpdatePacket(pos,chunk.getBlockState(pos)));
                var be=chunk.getBlockEntities().get(pos);
                if(be!=null&&be.getUpdatePacket()!=null) s.player.connection.send(be.getUpdatePacket());
            }
            if(!s.player.connection.isAcceptingMessages()||!s.state.markDelivered(plan)) throw new IllegalStateException("Immediate publication failed");
        } finally {publishing=false;s.publishingMasks=Map.of();}
        queueChunk(s,key);
    }
    private void refreshSight(Session s) {
        var config=configuration.current();var settings=config.settings();
        long start=System.nanoTime();
        try {
            // Exterior sight can discover ores only; it cannot publish connected room geometry.
            boolean exteriorEyes = !s.policy.protects(s.level, BlockPos.containing(s.player.getEyePosition()));
            // A sub-two-block transition changes the candidate set even with stationary geometry.
            if (s.exteriorSight != exteriorEyes) {
                s.job = null;
                s.exteriorEmpty = false;
                s.dirty = true;
                s.exteriorSight = exteriorEyes;
            }
            if(exteriorEyes && s.policy.ores().targets().isEmpty()) {
                s.job=null;s.lastRefresh=tick;s.dirty=false;return;
            }
            var eyes=s.player.getEyePosition();
            if(exteriorEyes && s.exteriorEmpty && !s.dirty && s.jobOrigin.distanceToSqr(eyes)<4) return;
            if(exteriorEyes && (s.job==null || s.jobOrigin.distanceToSqr(eyes)>=4 || s.dirty) && !hasOreWithinView(s)) {
                s.job=null;s.jobOrigin=eyes;s.exteriorEmpty=true;s.lastRefresh=tick;s.dirty=false;return;
            }
            s.exteriorEmpty=false;
            if(tick-s.lastRefresh<settings.refreshIntervalTicks()&&!s.dirty) return;
            var view=new VisibilityEvaluator.Viewpoint(s.player.getEyePosition(),s.player.getBoundingBox(),null,true);
            if(s.job!=null&&(s.jobOrigin.distanceToSqr(view.eyes())>=4||s.jobBody.getXsize()!=view.body().getXsize()||s.jobBody.getYsize()!=view.body().getYsize())) s.job=null;
            if(s.job==null) {
                long buildStart=System.nanoTime();
                int bound=VisibilityEvaluator.snapshotBlockBound(settings.revealRangeBlocks());
                // Snapshot capture and candidate discovery cannot yield. A full range-16
                // capture costs about 2 ms on the benchmark host. Let smaller work use
                // the tail of the slice instead of starting another whole capture.
                long limit = workLimit();
                long reserve = Math.min(limit / 2, 55L * bound);
                if (workSpentNanos + packetWorkNanos + buildStart - start >= limit - reserve) {
                    s.dirty = true;
                    return;
                }
                if(bound>settings.budgets().maxSnapshotBlocksPerJob()) throw new IllegalStateException("Visibility snapshot exceeds configuration budget");
                var geometry=VisibilityEvaluator.capture(s.level,view,settings.revealRangeBlocks());
                Map<Long,Map<Integer,SectionVisibility>> known=new HashMap<>();
                int radius=settings.revealRangeBlocks()+1;
                int minX=(int)Math.floor(view.eyes().x-radius)>>4,maxX=(int)Math.floor(view.eyes().x+radius)>>4;
                int minZ=(int)Math.floor(view.eyes().z-radius)>>4,maxZ=(int)Math.floor(view.eyes().z+radius)>>4;
                for(int z=minZ;z<=maxZ;z++)for(int x=minX;x<=maxX;x++) {
                    long key=ChunkPos.pack(x,z);
                    known.put(key,s.state.deliveredSections(key));
                }
                s.job=exteriorEyes?VisibilityEvaluator.createJob(geometry,view,s.policy,settings.revealRangeBlocks(),known,pos->{
                    var chunk=s.level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
                    return chunk!=null && s.policy.ores().hides(chunk.getBlockState(pos),pos.getY());
                }):VisibilityEvaluator.createJob(geometry,view,s.policy,settings.revealRangeBlocks(),known);
                s.jobOrigin=view.eyes();s.jobBody=view.body();
                if(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) com.evanchubbuck.blindstone.diagnostics.WorkMetrics.sightBuildNanos+=System.nanoTime()-buildStart;
            }
            int remaining=Math.min(rayWorkRemaining - reservedRayWork,settings.budgets().maxGeometryChecksPerTickPerViewer()-s.rayWorkUsed);
            if(remaining>0&&!s.job.done()) {
                long stepStart=System.nanoTime();
                var sight=s.job.stepRefresh(remaining,()->hasWorkBudget(start));
                if(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled) {
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.sightSteps++;
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.sightStepRays+=sight.rayWork();
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.maxSightStepRays=Math.max(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.maxSightStepRays,sight.rayWork());
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.sightStepNanos+=System.nanoTime()-stepStart;
                }
                rayWorkRemaining-=sight.rayWork();s.rayWorkUsed+=sight.rayWork();
                if(!sight.chunks().isEmpty()) {
                    recordEvidence(s,s.job.reach());
                    sight.chunks().forEach((key,masks)->{
                    if(s.state.phase(key)!=ViewerState.Phase.UNTRACKED) {
                        var allowed = privateMasks(s, key, masks, exteriorEyes);
                        if(allowed.isEmpty())return;
                        desire(s, key, allowed);
                        // Traced against this tick's geometry, so it is valid to send right now.
                        if(overdue(s,key)&&s.clientChunks.contains(key)) publishImmediate(s,key,allowed);
                        if(addsKnowledge(s.state,key,allowed)) queueChunk(s,key);
                    }
                    });
                }
            }
            s.lastRefresh=tick;s.dirty=!s.job.done();
        } finally {long cost=System.nanoTime()-start;workSpentNanos+=cost;diagnostics.timing(BlindstoneDiagnostics.Timing.GEOMETRY,cost);}
    }
    /** Unsent sight stays valid until an edit touches a cell its rays could visit. */
    private static void recordEvidence(Session s,GeometrySnapshot.Reach reach) {
        if(s.desired.entrySet().stream().noneMatch(e->addsKnowledge(s.state,e.getKey(),e.getValue()))) {
            s.sightEvidence.clear();s.unprovenSight=false;
        }
        // Past the bound, treat every nearby edit as relevant until the queue drains.
        if(s.sightEvidence.contains(reach)) return;
        if(s.sightEvidence.size()<8) s.sightEvidence.add(reach);
        else s.unprovenSight=true;
    }
    private boolean hasOreWithinView(Session s) {
        int range=configuration.current().settings().revealRangeBlocks();
        var eye=BlockPos.containing(s.player.getEyePosition());
        for(int z=(eye.getZ()-range)>>4;z<=(eye.getZ()+range)>>4;z++) for(int x=(eye.getX()-range)>>4;x<=(eye.getX()+range)>>4;x++) {
            var chunk=s.level.getChunkSource().getChunkNow(x,z);
            if(chunk==null) continue;
            int low=Math.max(chunk.getMinSectionY(),(eye.getY()-range)>>4);
            int high=Math.min(chunk.getMinSectionY()+chunk.getSections().length-1,(eye.getY()+range)>>4);
            for(int y=low;y<=high;y++) if(s.policy.ores().mayHide(chunk.getSections()[y-chunk.getMinSectionY()],y*16)) return true;
        }
        return false;
    }

    /** Public exterior is already present on the client. Remembering it privately
     * would authorize unrelated future ore placements at the same coordinates. */
    private Map<Integer,SectionVisibility> privateMasks(Session s,long key,Map<Integer,SectionVisibility> masks,boolean oreOnly) {
        var chunk = s.level.getChunkSource().getChunkNow(ChunkPos.getX(key),ChunkPos.getZ(key));
        if(chunk == null) return Map.of();
        var result = new HashMap<Integer,SectionVisibility>();
        masks.forEach((sectionY, mask) -> {
            if(!oreOnly && s.policy.terrainEnabled() && sectionY*16+15 < s.policy.exteriorMinY()) {
                result.put(sectionY,mask);
                return;
            }
            var bits = new java.util.BitSet();
            var section = chunk.getSection(chunk.getSectionIndex(sectionY * 16));
            for(int index=mask.nextRevealedIndex(0); index>=0; index=mask.nextRevealedIndex(index+1)) {
                int x=index&15,z=(index>>4)&15,y=index>>8;
                if(oreOnly ? s.policy.ores().hides(section.getBlockState(x,y,z),sectionY*16+y)
                        : s.policy.protects(chunk,x,sectionY*16+y,z)) bits.set(index);
            }
            if(!bits.isEmpty()) result.put(sectionY,SectionVisibility.from(bits));
        });
        return result;
    }
    public boolean awaitingArrival(ServerPlayer player) {
        var s = viewers.get(player.getUUID());
        return s != null && s.player == player && s.level == player.level() && s.arrival != null
                && s.arrival.equals(player.chunkPosition()) && enabled && !failed && !publishing;
    }

    // Confirmations can make a destination sendable before the level tick.
    // Run only after queued player input, including concurrent mining actions.
    public void sendReadyArrivals() {
        checkThread();
        if (!enabled || failed || publishing || !hasWorkBudget()) return;
        List<Session> ready = null;
        for (var s : viewers.values()) {
            if (s.arrival == null || !awaitingArrival(s.player)) continue;
            if (ready == null) ready = new ArrayList<>();
            ready.add(s);
        }
        if (ready == null) return;
        int first = Math.floorMod(tick, ready.size());
        for (int i = 0; i < ready.size() && hasWorkBudget(); i++) {
            var s = ready.get((first + i) % ready.size());
            if (!s.batches.isEmpty()) prepareArrival(s.player);
            if (s.arrival != null && s.batches.isEmpty() && hasWorkBudget()) sendTrackedArrival(s);
        }
    }

    // Use the player's normal sender turn before routine world work when
    // confirmation has already made the destination tracked and sendable.
    private void sendTrackedArrival(Session s) {
        var player = s.player;
        if (s.earlySenderTick == tick || s.openBatch != null || !awaitingArrival(player)
                || !player.connection.isAcceptingMessages() || !player.getChunkTrackingView().contains(s.arrival))
            return;
        var sender = player.connection.chunkSender;
        long key = s.arrival.pack();
        if (!sender.isPending(key) || s.level.getChunkSource().chunkMap.getChunkToSend(key) == null) return;
        sender.sendNextChunks(player);
        s.earlySenderTick = tick;
    }

    public boolean usedSenderTurn(ServerPlayer player) {
        var s = viewers.get(player.getUUID());
        return s != null && s.player == player && s.earlySenderTick == tick;
    }

    public boolean holdForArrival(ServerPlayer player) {
        return awaitingArrival(player) && tick - viewers.get(player.getUUID()).arrivalTick < 4;
    }

    /** Spend only unused work time after vanilla closes the destination batch.
     * If capture or packing cannot finish here, the normal refresh resumes it. */
    public void prepareArrival(ServerPlayer player) {
        checkThread();
        if (!awaitingArrival(player) || !hasWorkBudget()) return;
        var s = viewers.get(player.getUUID());
        var batch = s.batches.peek();
        if (batch == null || batch.group == null || !batch.originalBatch || s.openBatch != null || !player.connection.isAcceptingMessages()) return;
        long key = s.arrival.pack();
        try {
            long start = System.nanoTime();
            if (batch.chunkCount != 1 || !batch.keys().contains(key)) {
                // Once vanilla has forgotten every member, finish the cancelled
                // batch via the normal callback and quota path before new sends.
                if (batch.keys().stream().allMatch(k -> s.state.phase(k) == ViewerState.Phase.UNTRACKED)
                        && connection(player).isConnected()) {
                    sendBatch(s, batch);
                    published(s, batch);
                }
                workSpentNanos += System.nanoTime() - start;
                return;
            }
            boolean safe = collectSafety(s, false);
            workSpentNanos += System.nanoTime() - start;
            var pending = s.pending.get(key);
            if (!safe || pending == null || !covers(pending.masks, s.bodySafety.getOrDefault(key, Map.of()))) return;
            if (hasWorkBudget() && pending.prepared == null) prepareLighting(s, pending);
            if (hasWorkBudget() && pending.prepared != null && connection(player).isConnected()) {
                start = System.nanoTime();
                sendBatch(s, batch);
                published(s, batch);
                workSpentNanos += System.nanoTime() - start;
            }
        } catch (RuntimeException error) {
            deliveryFailed(s, error);
        }
    }

    private void prepareLighting(Session s) {
        prepareLighting(s, null);
    }

    private void prepareLighting(Session s, Pending arrival) {
        long start=System.nanoTime();
        List<Pending> priorities = arrival == null ? new ArrayList<>(s.pending.values()) : List.of(arrival);
        // A vanilla batch waits for its last member. Prefer that batch over resends,
        // but keep overdue refreshes eligible and preserve proximity within each group.
        var batch = s.batches.peek();
        var playerChunk = s.player.chunkPosition();
        for (var p : priorities) {
            p.urgent = batch != null && (batch.keys().contains(p.key) || tick - p.queuedTick >= 10);
            long dx = (long)ChunkPos.getX(p.key) - playerChunk.x();
            long dz = (long)ChunkPos.getZ(p.key) - playerChunk.z();
            p.distance = dx * dx + dz * dz;
        }
        if (arrival == null) priorities.sort(Comparator.comparingInt((Pending p) -> p.urgent ? 0 : 1).thenComparingLong(p -> p.distance));
        int requested=0;
        for(var pending:priorities) {
            if(pending.prepared!=null || pending.preservedLight!=null) continue;
            if (s.engineLight) break;
            if(!hasWorkBudget(start)) break;
            var context=frozen(s,pending);
            if(!s.lights.request(ChunkPos.unpack(pending.key),context,pending.generation)) break;
            if(++requested>=16) break;
        }
        long left = workLimit() - workSpentNanos - packetWorkNanos - (System.nanoTime() - start);
        if (left > 0 && s.lights.pendingCount() != 0) s.lights.step(2_000_000, Math.min(left, 5_000_000));
        for(var pending:priorities) {
            if (s.pending.get(pending.key) != pending || pending.prepared != null) continue;
            if (!hasWorkBudget(start)) break;
            var light=s.engineLight ? engineLight(s, ChunkPos.unpack(pending.key))
                    : pending.preservedLight!=null?pending.preservedLight:s.lights.getReady(ChunkPos.unpack(pending.key),pending.generation);
            if(light==null) continue;
            var chunk=s.level.getChunkSource().getChunkNow(ChunkPos.getX(pending.key),ChunkPos.getZ(pending.key));
            if(chunk==null) {forget(s,pending.key);continue;}
            frozen(s,pending);
            var masks=union(pending.masks,s.state.deliveredSections(pending.key));
            pending.prepared=new ClientboundLevelChunkWithLightPacket(ChunkPos.getX(pending.key),ChunkPos.getZ(pending.key),
                    snapshot(chunk, s.policy, masks),light);
            pending.publishedMasks=masks;
            pending.preparedTick=tick;
        }
        workSpentNanos+=System.nanoTime()-start;
    }
    private ClientboundLevelChunkPacketData snapshot(net.minecraft.world.level.chunk.LevelChunk chunk,
            ConcealmentPolicy policy, Map<Integer, SectionVisibility> masks) {
        long started = System.nanoTime();
        try {
            return ChunkFilter.snapshotCached(chunk, policy, masks);
        } finally {
            diagnostics.timing(BlindstoneDiagnostics.Timing.CHUNK_SNAPSHOT, System.nanoTime() - started);
        }
    }
    private static ClientboundLightUpdatePacketData engineLight(Session s, ChunkPos chunk) {
        if (!s.engineLight) throw new IllegalStateException("Engine light requires optically identical replacements");
        return new ClientboundLightUpdatePacketData(chunk, s.level.getLightEngine(), null, null);
    }
    private PacketFilter.Context frozen(Session s,Pending pending) {
        if(pending.context!=null) return pending.context;
        Map<Long,Map<Integer,SectionVisibility>> masks=new HashMap<>();
        var center=ChunkPos.unpack(pending.key);
        boolean irrevocable=overdue(s,pending.key);
        for(int z=center.z()-1;z<=center.z()+1;z++) for(int x=center.x()-1;x<=center.x()+1;x++) {
            long key=ChunkPos.pack(x,z);
            var sections = key == pending.key ? pending.masks : view(s,key,irrevocable);
            if (!sections.isEmpty()) masks.put(key, sections);
        }
        pending.context=new FrozenContext(s.level,s.policy,Map.copyOf(masks));
        return pending.context;
    }
    private void publishReady(Session s) {
        long started=System.nanoTime();
        try {
        while(!s.batches.isEmpty() && hasWorkBudget(started)) {
            var batch=s.batches.peek();
            if (!ready(s,batch) || !connection(s.player).isConnected()) break;
            sendBatch(s,batch);published(s,batch);
        }
        if (s.pending.isEmpty() || !hasWorkBudget(started) || !connection(s.player).isConnected()) return;
        // Coalesced resends update heightmaps, blocks, block entities and light in one vanilla packet.
        var held = s.reserved;
        for(var p:List.copyOf(s.pending.values())) if(hasWorkBudget(started)&&s.pending.get(p.key)==p&&p.prepared!=null&&!held.contains(p.key)&&s.clientChunks.contains(p.key)) {
            // Only unsolicited refreshes can be redundant. Vanilla batches and
            // explicit chunk requests always go through sendBatch with callbacks.
            var previous = s.publicChunks.get(p.key);
            if (previous == null || !publicChunk(s, p) || !previous.matches(p.prepared))
                sendPreparedChunk(s,p,null,true);
            finishChunk(s,p);
        }
        } finally {workSpentNanos+=System.nanoTime()-started;}
    }
    private boolean ready(Session s, Batch batch) {
        if (batch.group == null || batch.group.isEmpty() && !batch.keys().isEmpty()) return false;
        for (long key : batch.group) {
            var p = s.pending.get(key);
            if (p == null) { queueChunk(s, key); return false; }
            if (p.prepared == null) return false;
        }
        return true;
    }

    private void sendBatch(Session s, Batch batch) {
        var outputs = new ArrayList<Frame>();
        var committed = new LinkedHashMap<Long, Pending>();
        int count = batch.sentChunks;
        int ready = batch.preparedFrameCount();
        var frames = List.copyOf(batch.frames.subList(0, ready));
        for(var frame:frames) {
            if(frame.packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
                long key = ChunkPos.pack(chunk.x(),chunk.z());
                var p = batch.keys().contains(key) ? s.pending.get(key) : null;
                if(p!=null) prepareBodySuperset(s,p);
                outputs.add(new Frame(p==null?null:p.prepared,frame.callback,frame.flush));
                if(p!=null) {committed.put(p.key,p);count++;}
            } else if(frame.packet instanceof ClientboundChunkBatchFinishedPacket) outputs.add(new Frame(new ClientboundChunkBatchFinishedPacket(count),frame.callback,frame.flush));
            else if(frame.packet instanceof ClientboundBundlePacket) {
                var safe=prepareBundle(s,batch,frame.packet,committed);
                outputs.add(new Frame(safe,frame.callback,frame.flush));
            } else outputs.add(frame);
        }
        // Transfer callback ownership only after the complete group was filtered.
        batch.frames.subList(0, ready).clear();
        batch.sentChunks = count;
        if(batch.originalBatch&&count==0) {
            if(frames.stream().anyMatch(Frame::flush)) connection(s.player).flushChannel();
            outputs.forEach(frame->complete(s,frame.callback,null));
            s.player.connection.chunkSender.onChunkBatchReceivedByClient(9);
            return;
        }
        s.publishingMasks=new HashMap<>();committed.forEach((key,p)->s.publishingMasks.put(key,p.publishedMasks));publishing=true;
        int dispatched=0;
        try {
            for(;dispatched<outputs.size();dispatched++) {
                var frame=outputs.get(dispatched);
                if(frame.packet!=null) sendTrusted(s,frame.packet,frame.callback,frame.flush);
                else {
                    if(frame.flush) connection(s.player).flushChannel();
                    complete(s,frame.callback,null);
                }
            }
        } catch(RuntimeException failure) {
            // Netty owns callbacks for dispatched frames. Fail the suffix detached from the batch.
            for(;dispatched<outputs.size();dispatched++) complete(s,outputs.get(dispatched).callback,failure);
            throw failure;
        } finally {publishing=false;s.publishingMasks=Map.of();}
        if(!s.player.connection.isAcceptingMessages()) throw new IllegalStateException("Deferred chunk connection closed");
        connection(s.player).flushChannel();
        // Follow-up light work competes as a refresh, outside the published reservation.
        s.reserved.removeAll(committed.keySet());
        committed.values().forEach(p->finishChunk(s,p));
    }
    @SuppressWarnings("unchecked")
    private Packet<?> prepareBundle(Session s,Batch batch,Packet<?> packet,Map<Long,Pending> committed) {
        if(packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
            long key = ChunkPos.pack(chunk.x(),chunk.z());
            if (!batch.keys().contains(key)) return null;
            var p=s.pending.get(key);if(p==null)return null;
            prepareBodySuperset(s,p);committed.put(p.key,p);return p.prepared;
        }
        if(packet instanceof ClientboundBundlePacket bundle) {
            var children=new ArrayList<Packet<? super ClientGamePacketListener>>();
            for(var child:bundle.subPackets()) {
                var safe=prepareBundle(s,batch,child,committed);
                if(safe instanceof ClientboundBundlePacket nested) nested.subPackets().forEach(children::add);
                else if(safe!=null) children.add((Packet<? super ClientGamePacketListener>)safe);
            }
            diagnostics.observed(BlindstoneDiagnostics.PacketPath.BUNDLES, true);
            diagnostics.enforcement(BlindstoneDiagnostics.PacketPath.BUNDLES, true);
            return children.isEmpty()?null:new ClientboundBundlePacket(children);
        }
        if(packet instanceof ClientboundLightUpdatePacket) return null;
        return PacketFilter.filter(packet,new Context(s,committed));
    }
    private void prepareBodySuperset(Session s,Pending p) {
        var sent = s.state.deliveredSections(p.key);
        if (!covers(p.publishedMasks, sent)) {
            var masks = union(p.publishedMasks, sent);
            var chunk=s.level.getChunkSource().getChunkNow(ChunkPos.getX(p.key),ChunkPos.getZ(p.key));
            if(chunk==null) throw new IllegalStateException("Prepared chunk disappeared");
            p.prepared=new ClientboundLevelChunkWithLightPacket(ChunkPos.getX(p.key),ChunkPos.getZ(p.key),
                    snapshot(chunk, s.policy, masks),p.prepared.lightData());p.publishedMasks=masks;
        }
    }
    private void sendPreparedChunk(Session s,Pending p,ChannelFutureListener cb,boolean flush) {
        prepareBodySuperset(s,p);s.publishingMasks=Map.of(p.key,p.publishedMasks);publishing=true;
        try {sendTrusted(s,p.prepared,cb,flush);} finally {publishing=false;s.publishingMasks=Map.of();}
    }
    private void sendTrusted(Session s,Packet<?> safe,ChannelFutureListener cb,boolean flush) {
        if(!connection(s.player).isConnected()) throw new IllegalStateException("Protected connection closed before publication");
        s.trustedPacket=safe;
        try {connection(s.player).send(safe,cb,flush);}
        finally {s.trustedPacket=null;}
    }
    private boolean publicChunk(Session s, Pending p) {
        if (s.maskReservations.contains(p.key) || !p.publishedMasks.isEmpty()
                || !(p.context instanceof FrozenContext frozen)
                || !frozen.views().isEmpty()) return false;
        var chunk = s.level.getChunkSource().getChunkNow(ChunkPos.getX(p.key), ChunkPos.getZ(p.key));
        return chunk != null && chunk.getBlockEntities().isEmpty();
    }

    private void finishChunk(Session s,Pending p) {
        if (s.arrival != null && s.arrival.pack() == p.key) s.arrival = null;
        if (publicChunk(s, p)) s.publicChunks.put(p.key, new DeliveredPublicChunk(p.prepared));
        else s.publicChunks.remove(p.key);
        boolean knowledge=addsKnowledge(s.state,p.key,p.publishedMasks);
        var plan=s.state.queue(p.key,p.publishedMasks);
        if(!s.state.markDelivered(plan)) throw new IllegalStateException("Chunk publication was invalidated");
        s.lights.delivered(p.key, p.generation);
        s.clientChunks.add(p.key);s.interruptedSince.remove(p.key);s.pending.remove(p.key,p);s.lightContexts.put(p.key,p.context);
        diagnostics.hookLoaded(BlindstoneDiagnostics.PacketPath.CHUNK_DATA);diagnostics.observed(BlindstoneDiagnostics.PacketPath.CHUNK_DATA,true);
        diagnostics.enforcement(BlindstoneDiagnostics.PacketPath.CHUNK_DATA,true);diagnostics.observed(BlindstoneDiagnostics.PacketPath.LIGHTING,true);
        diagnostics.enforcement(BlindstoneDiagnostics.PacketPath.LIGHTING,true);
        // Cells sent as block updates are already known here, but neighbors may not have their light.
        boolean relight=p.relight;
        if(knowledge||!s.engineLight&&!p.publishedMasks.isEmpty()) for(int z=ChunkPos.getZ(p.key)-1;z<=ChunkPos.getZ(p.key)+1;z++) for(int x=ChunkPos.getX(p.key)-1;x<=ChunkPos.getX(p.key)+1;x++) {
            long key=ChunkPos.pack(x,z);if(key==p.key||!s.clientChunks.contains(key))continue;
            // A neighbor may also have gained cells after this chunk froze its own view.
            if(!s.engineLight&&!covers(p.context.masks(new ChunkPos(x,z)),s.state.deliveredSections(key))) relight=true;
            var q=s.pending.get(key);
            var previous=q!=null?q.context:s.lightContexts.get(key);
            var included=previous==null?Map.<Integer,SectionVisibility>of():previous.masks(ChunkPos.unpack(p.key));
            if(covers(included,p.publishedMasks)) continue;
            s.pending.remove(key);s.lights.forget(new ChunkPos(x,z));queueChunk(s,key);
        }
        // Cells delivered while this light ran are in the packet but not in its light. Relight once.
        if(relight||!covers(p.masks,p.publishedMasks)
                ||addsKnowledge(s.state,p.key,s.desired.getOrDefault(p.key,Map.of()))) queueChunk(s,p.key);
    }
    private void complete(Session s,ChannelFutureListener cb,Throwable error) {
        if(cb==null)return;
        ((PacketCompletion)connection(s.player)).blindstone$complete(cb,error);
    }
    private void invalidateLight(Session s,ChunkPos changed) {
        s.lights.invalidateShared(changed);
        invalidateViewerLight(s, changed);
    }
    private void invalidateViewerLight(Session s, ChunkPos changed) {
        s.lights.invalidateLocal(changed);
        for(int z=changed.z()-2;z<=changed.z()+2;z++)for(int x=changed.x()-2;x<=changed.x()+2;x++) {
            long key=ChunkPos.pack(x,z);if(s.state.phase(key)==ViewerState.Phase.UNTRACKED)continue;
            // Always replace the generation, including work for retained chunks
            // after a teleport. Reusing a queue slot needs no new capacity check.
            if (s.pending.containsKey(key)) enqueueGeneration(s, key);
            else queueChunk(s, key);
        }
    }
    /** Engine light changed above every concealed section. Terrain and authorization are untouched. */
    private void refreshLight(Session s,ChunkPos changed) {
        s.lights.revise(changed);
        for(int z=changed.z()-2;z<=changed.z()+2;z++)for(int x=changed.x()-2;x<=changed.x()+2;x++) {
            long key=ChunkPos.pack(x,z);if(s.state.phase(key)==ViewerState.Phase.UNTRACKED)continue;
            var pending=s.pending.get(key);
            // Restart only captured light. Uncaptured work was not interrupted and reads the new state.
            if(pending==null) {s.lights.forget(ChunkPos.unpack(key));queueChunk(s,key);}
            else if(pending.context==null) continue;
            else if(overdue(s,key)) pending.relight=true;
            else restart(s,key);
        }
    }
    /** Without the previous state, assume sight, light and concealment all changed. */
    public void geometryChanged(ServerLevel level,BlockPos pos) { geometryChanged(level,pos,null); }

    public void geometryChanged(ServerLevel level,BlockPos pos,net.minecraft.world.level.block.state.BlockState before) {
        checkThread();
        if(!supportedWorld(level))return;
        long start=System.nanoTime();
        try {
            boolean watched=viewers.values().stream().anyMatch(s->s.level==level && affectedByEdit(s,pos));
            LightScheduler.changed(lightMemory,level,pos,watched);
            if(watched) updateGeometry(level,pos,before);
        } finally {
            workSpentNanos+=System.nanoTime()-start;
        }
    }

    private static boolean affectedByEdit(Session s,BlockPos pos) {
        // A pending job can still refer to the previous accepted origin.
        if(s.job!=null && s.job.intersectsChanged(pos)) return true;
        // Rays, entity sight and swept safety can reach adjacent untracked chunks.
        if(Math.abs(pos.getX()-s.player.getX())<=32 && Math.abs(pos.getZ()-s.player.getZ())<=32) return true;
        // A terrain horizon spans a chunk and its filtered light can reach one more.
        return tracksLightNeighbor(s, ChunkPos.containing(pos));
    }

    private void updateGeometry(ServerLevel level,BlockPos pos,net.minecraft.world.level.block.state.BlockState before) {
        var newState=level.getBlockState(pos);
        // Fluid ticks and redstone power dominate block changes. Most alter neither what can be
        // seen past a block nor how light crosses it, so they must not restart queued work.
        boolean sameSight=before!=null&&GeometrySnapshot.sameSight(before,newState);
        // Heights come only from topmost anchors, so nothing below one can move the boundary.
        boolean sameTerrain=before!=null&&TerrainBoundary.isAnchor(before)==TerrainBoundary.isAnchor(newState)
                ||pos.getY()<TerrainBoundary.rawSurface(level.getChunkAt(pos),pos.getX(),pos.getZ());
        boolean sameLight=before!=null&&sameTerrain&&!net.minecraft.world.level.lighting.LightEngine.hasDifferentLightProperties(before,newState);
        for(var s:viewers.values()) if(s.level==level && affectedByEdit(s,pos)) {
            s.publicChunks.remove(ChunkPos.pack(pos));
            double entityRange=configuration.current().settings().revealRangeBlocks()+6;
            // Point-sight endpoints are horizontally within tracking range. Keep all heights:
            // tall entities can have a target well above their feet and the viewer's eyes.
            if(Math.abs(pos.getX()-s.player.getX())<=entityRange
                    &&Math.abs(pos.getZ()-s.player.getZ())<=entityRange) s.entityVisibility.clear();
            boolean sameOre=before!=null&&s.policy.ores().hides(before,pos.getY())==s.policy.ores().hides(newState,pos.getY());
            // Reclassify the current body's cached coordinates after a new roof or ore.
            if(!sameTerrain || !sameOre)
                reclassifyUnsent(s,ChunkPos.containing(pos),sameTerrain?0:1);
            boolean sightChanged=!sameSight||!sameOre;
            // Revocation below discards the views that prove a light result contains this cell.
            boolean lit=lightReveals(s,pos);
            if(sightChanged) revokeUndelivered(s,ChunkPos.containing(pos),pos);
            // Adding full opaque host rock cannot create a new sight path. Completed,
            // fully published discovery needs no recapture; incomplete work is still revoked.
            boolean settledOcclusion=before!=null && !GeometrySnapshot.canAnimateAcrossCells(before)
                    && s.job!=null && s.job.done() && !s.dirty && s.pending.isEmpty()
                    && (newState.is(net.minecraft.world.level.block.Blocks.STONE) || newState.is(net.minecraft.world.level.block.Blocks.DEEPSLATE))
                    && pos.getY()<TerrainBoundary.rawSurface(level.getChunkAt(pos),pos.getX(),pos.getZ());
            // Ore update radius schedules fresh sight, never grants authorization itself.
            int radius = (level.dimension().equals(Level.NETHER) ? configuration.current().settings().netherOre()
                    : configuration.current().settings().ore()).updateRadius();
            double reach = configuration.current().settings().revealRangeBlocks() + radius;
            // Rays of a current job cannot meet this cell, so repeating it would find nothing new.
            boolean irrelevant=s.job!=null&&!s.job.reach().influencedBy(pos);
            if (sightChanged && !irrelevant && !settledOcclusion && Math.abs(pos.getX()-s.player.getX()) <= reach && Math.abs(pos.getZ()-s.player.getZ()) <= reach
                    && Math.abs(pos.getY()-s.player.getEyePosition().y) <= reach && hasNearbyOre(level,pos,s.policy.ores(),radius)) {
                s.job=null;s.dirty=true;
            }
            if(sightChanged && !irrelevant && !settledOcclusion && s.job!=null&&s.job.intersectsChanged(pos)) {s.job=null;s.dirty=true;}
            s.state.geometryChanged(ChunkPos.pack(pos));
            boolean exposed=lit||authorized(s,pos)||publicTerrain(s,pos);
            // Prefer known openings over speculative ones when several edits compete.
            if (newState.isAir() && s.clientChunks.contains(ChunkPos.pack(pos))
                    && s.player.getEyePosition().distanceToSqr(Vec3.atCenterOf(pos)) <= 36
                    && (s.opening == null || s.retriedOpening || authorized(s,pos))) {
                s.opening = pos.immutable();
                s.retriedOpening = false;
            }
            if((exposed || pos.getY() >= 64 || !s.policy.terrainEnabled())&&s.lights!=null) {
                var unchanged=sameLight&&sameOre?null:unchangedDarkLight(s,pos);
                if(sameLight&&sameOre) {
                    // Vanilla's block update reaches a client that has the chunk. A chunk still
                    // waiting needs its contents copied again, with the same light.
                    var pending=s.pending.get(ChunkPos.pack(pos));
                    if(pending!=null) pending.prepared=null;
                } else if(unchanged!=null) {
                    var changed=ChunkPos.containing(pos);
                    s.lights.revise(changed);queueChunk(s,changed.pack());
                    var pending=s.pending.get(changed.pack());
                    // Keep the view this light was computed from. Later edits and deliveries compare
                    // against it. Without one, the queued chunk simply computes its light again.
                    var context=s.lightContexts.get(changed.pack());
                    if(pending!=null&&context!=null) {pending.preservedLight=unchanged;pending.context=context;}
                } else if(sameTerrain) relight(s,pos);
                else invalidateLight(s,ChunkPos.containing(pos));
            }
        }
    }

    /** Newly public cells must lose all unsent permissions, including swept
     * safety from before the first chunk. Delivered knowledge is unchanged. */
    private void reclassifyUnsent(Session s,ChunkPos changed,int radius) {
        s.lastCollectedSafety=null;
        for(int z=changed.z()-radius;z<=changed.z()+radius;z++) for(int x=changed.x()-radius;x<=changed.x()+radius;x++) {
            long key=ChunkPos.pack(x,z);
            var desired=s.desired.get(key);
            if(desired==null) continue;
            var allowed=privateMasks(s,key,desired,false);
            if (allowed.equals(desired)) continue;
            if(allowed.isEmpty()) s.desired.remove(key);
            else s.desired.put(key,allowed);
            if(s.bodySafety.containsKey(key)) {
                var body=privateMasks(s,key,s.bodySafety.get(key),false);
                if(body.isEmpty()) s.bodySafety.remove(key);
                else s.bodySafety.put(key,body);
            }
            // Retire all frozen dependencies before any reservation can be reused.
            if(radius==0) invalidateLight(s,ChunkPos.unpack(key));
            if(allowed.isEmpty() && s.state.deliveredSections(key).isEmpty()) s.maskReservations.remove(key);
        }
    }

    private static boolean reveals(Map<Integer,SectionVisibility> masks,BlockPos pos) {
        return masks.getOrDefault(pos.getY()>>4,SectionVisibility.none()).isRevealed(pos.getX()&15,pos.getY()&15,pos.getZ()&15);
    }
    /** True when any queued or delivered light view of this viewer contains the cell. */
    private static boolean lightReveals(Session s,BlockPos pos) {
        var chunk=ChunkPos.containing(pos);
        if(reveals(s.desired.getOrDefault(chunk.pack(),Map.of()),pos)) return true;
        for(int z=chunk.z()-1;z<=chunk.z()+1;z++) for(int x=chunk.x()-1;x<=chunk.x()+1;x++) {
            var delivered=s.lightContexts.get(ChunkPos.pack(x,z));
            var pending=s.pending.get(ChunkPos.pack(x,z));
            if(delivered!=null&&reveals(delivered.masks(chunk),pos)
                    ||pending!=null&&pending.context!=null&&reveals(pending.context.masks(chunk),pos)) return true;
        }
        return false;
    }
    /** Everyone receives light through these cells, even where an ore's identity is hidden. */
    private static boolean publicTerrain(Session s,BlockPos pos) {
        return !s.policy.terrainEnabled()||!s.policy.protects(pos.getY())||pos.getY()>=s.policy.exteriorMinY()
                &&pos.getY()>=TerrainBoundary.surface(s.level.getChunkAt(pos),pos.getX(),pos.getZ());
    }
    /** Terrain heights are unchanged, so only light within reach of the cell can differ, and for a
     * private cell only the views that contain it. */
    private void relight(Session s,BlockPos pos) {
        var chunk=ChunkPos.containing(pos);
        s.lights.revise(chunk);
        boolean shared=publicTerrain(s,pos);
        for(int z=chunk.z()-1;z<=chunk.z()+1;z++) for(int x=chunk.x()-1;x<=chunk.x()+1;x++) {
            long key=ChunkPos.pack(x,z);
            if(s.state.phase(key)==ViewerState.Phase.UNTRACKED) continue;
            var pending=s.pending.get(key);
            var context=pending!=null?pending.context:s.lightContexts.get(key);
            // Work that has not captured its view yet will read the new state anyway.
            if(pending!=null&&context==null) continue;
            if(!shared&&(context==null||!reveals(context.masks(chunk),pos))) continue;
            if(pending!=null&&overdue(s,key)) {
                // Its authorization still stands. Deliver now and correct the light next.
                pending.relight=true;
                if(key==chunk.pack()) pending.prepared=null;
            } else restart(s,key);
        }
    }

    /** Zero light cannot propagate through a non-emitting edit with six zero neighbors.
     * Only a fully settled published view can supply this incremental proof. */
    private ClientboundLightUpdatePacketData unchangedDarkLight(Session s,BlockPos pos) {
        if(!s.pending.isEmpty() || !s.deferred.isEmpty() || s.lights.pendingCount()!=0 || s.level.getBlockState(pos).getLightEmission()!=0) return null;
        var terrain=s.level.getChunkSource().getChunkNow(pos.getX()>>4,pos.getZ()>>4);
        if(terrain==null || s.policy.terrainEnabled() && pos.getY()>=TerrainBoundary.rawSurface(terrain,pos.getX(),pos.getZ())) return null;
        var center=s.lights.peekReady(ChunkPos.containing(pos));
        if(center==null) return null;
        for(int n=-1;n<6;n++) {
            var sample=n<0?pos:pos.relative(net.minecraft.core.Direction.values()[n]);
            if(sample.getY()<s.level.getMinY() || sample.getY()>s.level.getMaxY()) return null;
            var data=s.lights.peekReady(ChunkPos.containing(sample));
            if(data==null || packetLight(data,true,s.level,sample)!=0 || packetLight(data,false,s.level,sample)!=0) return null;
        }
        return center;
    }
    private static int packetLight(ClientboundLightUpdatePacketData data,boolean sky,ServerLevel level,BlockPos pos) {
        int section=(pos.getY()>>4)-level.getMinSectionY()+1;
        var mask=sky?data.skyYMask():data.blockYMask();
        if(!mask.get(section)) return 0;
        int update=mask.get(0,section).cardinality();
        var bytes=(sky?data.skyUpdates():data.blockUpdates()).get(update);
        int nibble=((pos.getY()&15)<<8)|((pos.getZ()&15)<<4)|(pos.getX()&15);
        return bytes[nibble>>1]>>((nibble&1)*4)&15;
    }
    private boolean hasNearbyOre(ServerLevel level,BlockPos center,com.evanchubbuck.blindstone.OrePolicy ore,int radius) {
        if(ore.targets().isEmpty()) return false;
        var cursor=new BlockPos.MutableBlockPos();
        for(int dz=-radius;dz<=radius;dz++) for(int dx=-radius;dx<=radius;dx++) for(int dy=-radius;dy<=radius;dy++) {
            int y=center.getY()+dy;
            if(y<level.getMinY() || y>level.getMaxY()) continue;
            cursor.set(center.getX()+dx,y,center.getZ()+dz);
            var chunk=level.getChunkSource().getChunkNow(cursor.getX()>>4,cursor.getZ()>>4);
            if(chunk!=null && ore.hides(chunk.getBlockState(cursor),y)) return true;
        }
        return false;
    }
    /** Unsent sight is revoked when a nearby occluder can change; sent knowledge is retained.
     * Body safety depends only on position and chunk availability, never on block contents.
     * Revoking it for buried fluid ticks would restart initial lighting indefinitely. */
    private void revokeUndelivered(Session s,ChunkPos changed,BlockPos edit) {
        if(edit!=null&&!s.unprovenSight&&!s.sightEvidence.isEmpty()&&s.sightEvidence.stream().noneMatch(reach->reach.influencedBy(edit))) return;
        var safety=s.bodySafety;
        // An occluder lies between a camera and its target, so it is within this distance of the target.
        int reach=configuration.current().settings().revealRangeBlocks()+6;
        var affected=s.desired.entrySet().stream().filter(e->
                Math.abs((long)ChunkPos.getX(e.getKey())-changed.x())<=2
                &&Math.abs((long)ChunkPos.getZ(e.getKey())-changed.z())<=2
                &&addsKnowledge(s.state,e.getKey(),e.getValue(),safety.getOrDefault(e.getKey(),Map.of()))
                &&(edit==null||withinReach(e.getKey(),e.getValue(),edit,reach))).map(Map.Entry::getKey).toList();
        if(affected.isEmpty()) return;
        for(long key:affected) {
            var body=safety.get(key);
            if(body==null) s.desired.remove(key);
            else s.desired.put(key,body);
            // Reject queued work only where its own or neighboring masks contain a revoked cell.
            var allowed=union(s.state.deliveredSections(key),body==null?Map.of():body);
            for(int z=ChunkPos.getZ(key)-1;z<=ChunkPos.getZ(key)+1;z++)for(int x=ChunkPos.getX(key)-1;x<=ChunkPos.getX(key)+1;x++) {
                long neighbor=ChunkPos.pack(x,z);
                var pending=s.pending.get(neighbor);
                if(pending==null) continue;
                if(neighbor==key&&!covers(allowed,pending.masks)
                        ||pending.context!=null&&!covers(allowed,pending.context.masks(ChunkPos.unpack(key)))) restart(s,neighbor);
            }
        }
        s.job=null;s.dirty=true;s.lastCollectedSafety=null;
    }
    private static boolean withinReach(long key,Map<Integer,SectionVisibility> masks,BlockPos edit,int reach) {
        int x=ChunkPos.getX(key)*16,z=ChunkPos.getZ(key)*16;
        if(edit.getX()<x-reach||edit.getX()>x+15+reach||edit.getZ()<z-reach||edit.getZ()>z+15+reach) return false;
        return masks.keySet().stream().anyMatch(y->edit.getY()>=y*16-reach&&edit.getY()<=y*16+15+reach);
    }
    private void requeueTracked(Session s, Set<Long> refresh) {
        // Preserve initial vanilla batches before using remaining capacity for retained client chunks.
        for(var b:s.batches)b.keys().forEach(key->queueChunk(s,key));
        if(s.openBatch!=null)for(var f:s.openBatch.frames)collectChunkKeys(f.packet).forEach(key->queueChunk(s,key));
        if (refresh.isEmpty()) return;
        var center = s.player.chunkPosition();
        var ordered = new ArrayList<>(refresh);
        ordered.sort(Comparator.comparingInt(key -> ChunkPos.unpack(key).distanceSquared(center)));
        for (long key : ordered) queueChunk(s, key);
    }
    public void biomesChanged(ServerLevel level, ChunkPos pos) {
        checkThread();
        for (var s : viewers.values()) if (s.level == level) {
            var pending = s.pending.get(pos.pack());
            if (pending != null) pending.prepared = null;
            s.publicChunks.remove(pos.pack());
        }
    }

    public void chunksChanged(ServerLevel level,ChunkPos chunk) {
        checkThread();if(!supportedWorld(level))return;
        TerrainBoundary.invalidateNeighborhood(level,chunk);
        LightScheduler.invalidateShared(lightMemory, level, chunk);
        for(var s:viewers.values()) if(s.level==level&&s.lights!=null) {
            if(s.job!=null&&s.job.intersectsChanged(chunk)) {s.job=null;s.dirty=true;}
            if(s.exteriorEmpty && Math.abs(chunk.x()-s.player.chunkPosition().x())<=2 && Math.abs(chunk.z()-s.player.chunkPosition().z())<=2) s.dirty=true;
            if(Math.abs((long)chunk.x()-s.player.chunkPosition().x())<=2
                    &&Math.abs((long)chunk.z()-s.player.chunkPosition().z())<=2) {
                s.safetyResult=null;s.lastCollectedSafety=null;s.entityVisibility.clear();
            }
            // Only tracked centers can own masks or light jobs. A teleport may leave
            // old chunks tracked, so check the actual set rather than player distance.
            if (!tracksLightNeighbor(s, chunk)) continue;
            reclassifyUnsent(s,chunk,1);
            revokeUndelivered(s,chunk,null);
            invalidateViewerLight(s,chunk);
        }
    }
    private static boolean tracksLightNeighbor(Session s, ChunkPos changed) {
        if (!s.state.mayTrackNear(changed.x(), changed.z(), 2)) return false;
        for (int z = changed.z() - 2; z <= changed.z() + 2; z++)
            for (int x = changed.x() - 2; x <= changed.x() + 2; x++)
                if (s.state.phase(ChunkPos.pack(x, z)) != ViewerState.Phase.UNTRACKED) return true;
        return false;
    }
    public boolean entityMayBeSeen(ServerPlayer player,Entity entity) {
        checkThread();if(entity instanceof Player||!protectedWorld(player))return true;
        if(entity.level()!=player.level())return false;
        var s=session(player);if(!s.clientChunks.contains(entity.chunkPosition().pack()))return false;
        var policy=s.policy;if(!policy.protects(s.level, entity.blockPosition()))return true;
        if(!authorized(s,entity.blockPosition()))return false;
        double range=configuration.current().settings().revealRangeBlocks()+4;
        if(player.distanceToSqr(entity)>range*range)return false;
        Vec3 eyes=player.getEyePosition();var box=entity.getBoundingBox();
        var sight = s.entityVisibility.get(entity.getId());
        if (sight == null || !sight.uuid.equals(entity.getUUID()) || !sight.eyes.equals(eyes) || !sight.box.equals(box)) {
            sight = new EntitySight(entity.getUUID(), eyes, box);
            if (s.entityVisibility.size() >= MAX_KNOWN_ENTITIES) s.entityVisibility.pollFirstEntry();
            s.entityVisibility.put(entity.getId(), sight);
        }
        if (sight.complete) return sight.visible;
        long started = System.nanoTime();
        try {
            while (sight.sample < 2) {
                int remaining = Math.min(512, Math.min(rayWorkRemaining - reservedRayWork,
                        configuration.current().settings().budgets().maxGeometryChecksPerTickPerViewer() - s.rayWorkUsed));
                if (remaining <= 0 || !hasWorkBudget()) return false;
                var target = sight.sample == 0 ? box.getCenter()
                        : new Vec3((box.minX+box.maxX)/2, box.maxY-0.01, (box.minZ+box.maxZ)/2);
                if (VisibilityEvaluator.sightSnapshotBlockBound(eyes, target) > 4096) return false;
                if (sight.ray == null) sight.ray = new VisibilityEvaluator.EntityRay(eyes, target);
                var result = sight.ray.advance(VisibilityEvaluator.captureSight(s.level, eyes, target, 4096), remaining);
                rayWorkRemaining -= result.rayWork();
                s.rayWorkUsed += result.rayWork();
                if (!result.complete()) {
                    if (sight.ray.unavailable()) s.entityVisibility.remove(entity.getId());
                    return false;
                }
                sight.ray = null;
                sight.sample++;
                if (result.clear()) {
                    sight.visible = true;
                    break;
                }
            }
            sight.complete = true;
            return sight.visible;
        } finally { workSpentNanos += System.nanoTime() - started; }
    }
    private boolean authorized(Session s,BlockPos pos) {
        return !s.policy.protects(s.level,pos) || delivered(s,pos);
    }
    private boolean delivered(Session s,BlockPos pos) {
        long key=ChunkPos.pack(pos);
        var mask=s.state.delivered(key,pos.getY()>>4);
        if (mask.isRevealed(pos.getX()&15,pos.getY()&15,pos.getZ()&15)) return true;
        return publishing && reveals(s.publishingMasks.getOrDefault(key, Map.of()), pos);
    }
    private boolean bodySafetyDelivered(Session s) {
        var safety=safetyResult(s,safetyInput(s));
        return safety.safetyComplete() && safety.chunks().entrySet().stream().allMatch(e->{
            if(s.state.phase(e.getKey())==ViewerState.Phase.UNTRACKED) return false;
            return !addsKnowledge(s.state,e.getKey(),privateMasks(s,e.getKey(),e.getValue(),false));
        });
    }
    public void reset(ServerPlayer player) {
        checkThread();var s=viewers.get(player.getUUID());if(s==null)return;
        reset(s, false);
    }

    // Vanilla has already resolved relative teleports and moved the player before
    // sending the correction. Use that server position, never client coordinates.
    private void requestArrival(ServerPlayer player) {
        if (arrivalCount >= 2 || player.isRemoved() || player.isSpectator()) return;
        var chunks = player.level().getChunkSource();
        var destination = player.chunkPosition();
        if (firstArrivalLevel == player.level() && firstArrivalChunk == destination.pack()) return;
        if (chunks.hasChunk(destination.x(), destination.z())) return;
        // The arrival chunk needs its immediate neighbors for ticking and sending.
        // Queue them together for vanilla's next distance update. No synchronous
        // getChunk, forced chunks, simulation ticket or manual future pumping.
        // Two independent groups can start together. Repeated travelers to
        // the same chunk do not consume the second slot.
        if (arrivalCount++ == 0) {
            firstArrivalLevel = player.level();
            firstArrivalChunk = destination.pack();
        } else {
            secondArrivalLevel = player.level();
        }
        chunks.addTicketWithRadius(net.minecraft.server.level.TicketType.PLAYER_SPAWN, destination, 1);
        // Begin the vanilla blending checks alongside the ticket. The 26.3
        // height blender checks seven chunks in each direction. Its cache
        // shares the in-flight future with world generation, without a join.
        if (chunks.chunkMap.chunkScanner() instanceof com.evanchubbuck.blindstone.mixin.BlenderCacheAccess cache) {
            for (int x = (destination.x() - 7) >> 5; x <= (destination.x() + 7) >> 5; x++)
                for (int z = (destination.z() - 7) >> 5; z <= (destination.z() + 7) >> 5; z++)
                    cache.blindstone$oldData(x, z);
        }
    }

    // Console teleports run after the world's chunk tick. Dispatch distance
    // updates once outside packet handling, even on a tick with no idle time.
    public void scheduleArrivals() {
        checkThread();
        reserveArrival = false;
        dispatchPendingArrivals();
    }

    public void dispatchPendingArrivals() {
        checkThread();
        if (!enabled || failed || dispatchedArrivals == arrivalCount) return;
        boolean first = dispatchedArrivals == 0;
        dispatchedArrivals = arrivalCount;
        if (first) scheduleLevel(firstArrivalLevel);
        if (secondArrivalLevel != null && (!first || secondArrivalLevel != firstArrivalLevel))
            scheduleLevel(secondArrivalLevel);
    }

    private static void scheduleLevel(ServerLevel level) {
        ((com.evanchubbuck.blindstone.mixin.ChunkCacheAccess) level.getChunkSource())
                .blindstone$runDistanceManagerUpdates();
    }

    private void reset(Session s, boolean retainPublic) {
        s.arrival = null;
        // Position corrections keep the vanilla client chunk cache. A settled chunk
        // is reusable only if neither its blocks nor its light halo had private data.
        // Keep the proof across consecutive corrections, even before a resend finishes.
        var retained = new HashMap<Long, PacketFilter.Context>();
        if (retainPublic) {
            s.lightContexts.forEach((key, context) -> {
                if (context instanceof FrozenContext frozen && s.clientChunks.contains(key)
                        && !s.pending.containsKey(key) && !s.deferred.contains(key)
                        && !s.maskReservations.contains(key) && s.state.deliveredSections(key).isEmpty()
                        && frozen.views().isEmpty()) {
                    retained.put(key, context);
                }
            });
        }
        var refresh = s.state.reconcealTracked();
        retained.keySet().forEach(refresh::remove);
        s.reprepareLighting();
        s.lightContexts.putAll(retained);
        s.entityVisibility.clear();
        s.desired.clear();
        s.maskReservations.clear();
        s.previousBody = null;
        s.previousVehicle = null;
        s.previousVehicleId = -1;
        s.job = null;
        s.dirty = true;
        s.lastSafeDelivery = tick;
        admitBatches();
        requeueTracked(s, refresh);
        updateCounts();
    }
    public void remove(ServerPlayer player) {
        checkThread();
        var s = viewers.get(player.getUUID());
        if (s != null && s.player == player && viewers.remove(player.getUUID(), s)) s.clearLighting();
        updateCounts();
    }
    public void failSystemically(BlindstoneDiagnostics.Subsystem subsystem,BlindstoneDiagnostics.Failure failure) {
        checkThread();failed=true;diagnostics.activation(BlindstoneDiagnostics.Activation.REFUSED);diagnostics.failed(subsystem,failure);
        for(var s:List.copyOf(viewers.values()))disconnect(s.player,"Blindstone protection is unavailable; server repair is required.");
    }
    public void tagsReloaded() {
        checkThread();
        TerrainBoundary.clear();
        ChunkFilter.clear();
        try {
            var config = configuration.refreshTags(server.overworld());
            // Release every old-generation light owner before any new capture.
            for (var s : viewers.values()) {
                s.policy = config.forLevel(s.level);
                s.engineLight = s.level.dimension().equals(Level.NETHER) && s.policy.preservesNetherLight();
                reset(s, false);
            }
        } catch (RuntimeException error) {
            org.slf4j.LoggerFactory.getLogger("blindstone").error("Could not apply reloaded block tags", error);
            failSystemically(BlindstoneDiagnostics.Subsystem.CONFIGURATION, BlindstoneDiagnostics.Failure.INVALID_CONFIGURATION);
        }
    }

    public void reload() throws IOException {
        checkThread();
        try {
            configuration.reload(server.overworld(),candidate->{
                if(!viewers.isEmpty() && (!candidate.policy().equals(configuration.current().policy())
                        || !java.util.Objects.equals(candidate.netherPolicy(),configuration.current().netherPolicy())))
                    throw new IllegalArgumentException("Changing concealment rules requires all viewers to disconnect first");
                if(viewers.values().stream().anyMatch(s->s.state.trackedCount()>candidate.settings().budgets().maxTrackedChunksPerViewer()))
                    throw new IllegalArgumentException("New tracking budget cannot contain active viewers");
                var limits = candidate.settings().budgets();
                int capacity = Math.min(limits.maxQueuedChunksPerViewer(), limits.maxGlobalQueuedChunks());
                for (var viewer : viewers.values()) {
                    // Existing streams may already span several groups. Preserve each
                    // accepted reservation and always require atomic bundles to fit.
                    int oldCapacity = batchLimit(viewer.player);
                    if (viewer.openBatch != null || viewer.batches.stream().anyMatch(batch ->
                            batch.keys().size() > capacity && (!batch.originalBatch || capacity < oldCapacity)))
                        throw new IllegalArgumentException("New queue limits cannot contain outstanding batches");
                }
                if (viewers.size() > limits.maxViewers() || reservedMaskBytes() > limits.maxMaskBytes()
                        || viewers.values().stream().mapToLong(s -> s.state.trackedCount()).sum() > limits.maxGlobalTrackedChunks())
                    throw new IllegalArgumentException("New global budgets cannot contain active viewers");
                for (var s : viewers.values()) {
                    s.state.setMaxTrackedChunks(limits.maxTrackedChunksPerViewer());
                    s.reprepareLighting();
                    s.desired.clear();
                    s.entityVisibility.clear();
                    s.job = null;
                    s.previousBody = null;
                    s.previousVehicle = null;
                    s.previousVehicleId = -1;
                    s.dirty = true;
                }
            });
            admitBatches();
            for(var s:viewers.values())requeueTracked(s, s.state.trackedChunks());
            diagnostics.increment(BlindstoneDiagnostics.Counter.CONFIG_RELOADS);
        }catch(IOException|RuntimeException error){diagnostics.failed(BlindstoneDiagnostics.Subsystem.CONFIGURATION,BlindstoneDiagnostics.Failure.RELOAD_REJECTED);throw error;}
    }
    public void disable() {
        checkThread();enabled=false;diagnostics.activation(BlindstoneDiagnostics.Activation.DISABLED_BY_CONSOLE);
        org.slf4j.LoggerFactory.getLogger("blindstone").warn("Blindstone manually DISABLED from console: real world information will resume on reconnect.");
        for(var s:List.copyOf(viewers.values()))disconnect(s.player,"Blindstone was disabled by the server console. Reconnect to receive the real world.");
    }
    public String inspect(ServerPlayer player) {
        var s=viewers.get(player.getUUID());return s==null?"Viewer untracked; bypass OFF.":"Tracked chunks="+s.state.trackedCount()+"; queued="+(s.pending.size()+s.deferred.size())
                +"; reserved mask bytes="+s.maskBytesPerChunk()*s.maskReservations.size()+"; delivered chunks="+s.clientChunks.size()+"; visibility candidates="+(s.job==null?"not scheduled":s.job.completedCandidates()+"/"+s.job.totalCandidates())
                +"; known entities="+s.announced.size()+"; light jobs="+(s.lights==null?0:s.lights.pendingCount())+"; bypass OFF.";
    }
    public void recordRejection() {
        diagnostics.failed(BlindstoneDiagnostics.Subsystem.PACKET_GATE, BlindstoneDiagnostics.Failure.UNSUPPORTED_PATH);
        diagnostics.increment(BlindstoneDiagnostics.Counter.DISCONNECTED_VIEWERS);
    }

    public void disconnect(ServerPlayer player,String reason) {
        remove(player);
        var c = connection(player);
        if (!((PacketCompletion)c).blindstone$markDisconnected()) return;
        diagnostics.increment(BlindstoneDiagnostics.Counter.DISCONNECTED_VIEWERS);
        var message = Component.literal(reason);
        c.send(new net.minecraft.network.protocol.common.ClientboundDisconnectPacket(message),future->c.disconnect(message));
    }
    private long workLimit() {
        long limit = configuration.current().settings().budgets().maxWorkNanosPerTick();
        // Reserve time for atomic packets and mandatory checks after this pass.
        // Concurrent vanilla chunk batches can arrive later in the same tick.
        // Unused streaming headroom goes back to discovery once the batches drain.
        long margin = Math.min(500_000L, limit / 10);
        limit -= Math.min(limit * 2 / 5, margin + streamingViewers * 200_000L);
        if (reserveArrival) limit -= Math.min(2_000_000L, limit / 2);
        return reserveOtherLevel ? limit / 2 : limit;
    }
    private boolean hasWorkBudget(long started){return workSpentNanos+packetWorkNanos+System.nanoTime()-started<workLimit();}
    private boolean hasWorkBudget(){return workSpentNanos+packetWorkNanos<workLimit();}
    /** Bound the complete pairing pass, including iteration and nested packet
     * filters. Only charge elapsed time that was not already accounted inside it. */
    public final class TrackingPass implements AutoCloseable {
        private final long started = System.nanoTime();
        private final long initial = workSpentNanos + packetWorkNanos;
        private final long allowance = Math.min(workLimit() - initial, workLimit() / 8);
        private boolean first = true;

        private TrackingPass() {}
        public boolean step() {
            if (!first && System.nanoTime() - started >= allowance) return false;
            first = false;
            return tryTrackingStep();
        }
        @Override public void close() {
            long elapsed = System.nanoTime() - started;
            workSpentNanos = Math.max(workSpentNanos, initial + elapsed - packetWorkNanos);
        }
    }

    public boolean trackFirst(ServerLevel level) {
        return tick % 4 == (level.dimension().equals(Level.NETHER) ? 2 : 0);
    }

    public TrackingPass beginTracking(ServerLevel level) {
        checkThread();
        if (firstLevel != null && firstLevel != level) {
            reservedRayWork = 0;
            reserveOtherLevel = false;
        }
        if (!enabled || failed || !supportedWorld(level) || !hasWorkBudget()) return null;
        return new TrackingPass();
    }

    public boolean tryTrackingStep(){checkThread();if(failed||!enabled||!hasWorkBudget()||rayWorkRemaining<=reservedRayWork||trackingSteps<=0)return false;trackingSteps--;return true;}
    public void recordTrackingWork(long nanos){checkThread();if(nanos<0)throw new IllegalArgumentException("Negative tracking work");workSpentNanos+=nanos;}
    private void updateCounts(){diagnostics.counts(viewers.size(),viewers.values().stream().mapToInt(s->s.state.trackedCount()).sum(),viewers.values().stream().mapToInt(s->s.pending.size()+s.deferred.size()).sum());}
    private static Map<Integer,SectionVisibility> union(Map<Integer,SectionVisibility> a,Map<Integer,SectionVisibility> b){
        if (a.isEmpty()) return Map.copyOf(b);
        if (b.isEmpty() || covers(a,b)) return Map.copyOf(a);
        if (covers(b,a)) return Map.copyOf(b);
        var out=new HashMap<>(a);b.forEach((y,m)->out.merge(y,m,SectionVisibility::union));return Map.copyOf(out);
    }
    private static boolean covers(Map<Integer,SectionVisibility> outer,Map<Integer,SectionVisibility> inner){
        if (inner == outer || inner.isEmpty()) return true;
        for (var entry : inner.entrySet())
            if (!outer.getOrDefault(entry.getKey(), SectionVisibility.none()).covers(entry.getValue())) return false;
        return true;
    }
    private static boolean addsKnowledge(ViewerState state,long key,Map<Integer,SectionVisibility> masks){
        return addsKnowledge(state,key,masks,Map.of());
    }
    private static boolean addsKnowledge(ViewerState state,long key,Map<Integer,SectionVisibility> masks,
            Map<Integer,SectionVisibility> justified){
        for (var entry : masks.entrySet()) {
            var known = state.delivered(key, entry.getKey());
            var extra = justified.get(entry.getKey());
            if (extra != null) known = known.union(extra);
            if (!known.covers(entry.getValue())) return true;
        }
        return false;
    }
    private static BlindstoneDiagnostics.PacketPath path(Packet<?> p){
        if(p instanceof ClientboundLevelChunkWithLightPacket)return BlindstoneDiagnostics.PacketPath.CHUNK_DATA;
        if(p instanceof ClientboundBlockUpdatePacket||p instanceof ClientboundSectionBlocksUpdatePacket)return BlindstoneDiagnostics.PacketPath.BLOCK_UPDATES;
        if(p instanceof ClientboundBlockEntityDataPacket)return BlindstoneDiagnostics.PacketPath.BLOCK_ENTITIES;
        if(p instanceof ClientboundBundlePacket)return BlindstoneDiagnostics.PacketPath.BUNDLES;
        if(p instanceof ClientboundLightUpdatePacket)return BlindstoneDiagnostics.PacketPath.LIGHTING;
        if(p instanceof ClientboundSoundPacket || p instanceof ClientboundSoundEntityPacket || p instanceof ClientboundStopSoundPacket)
            return BlindstoneDiagnostics.PacketPath.SOUNDS;
        if(p instanceof ClientboundExplodePacket) return BlindstoneDiagnostics.PacketPath.COMPOUND_PACKETS;
        if(p instanceof ClientboundBlockEventPacket || p instanceof ClientboundAddTransientBlockPacket
                || p instanceof ClientboundBlockDestructionPacket || p instanceof ClientboundLevelEventPacket
                || p instanceof ClientboundOpenSignEditorPacket || p instanceof ClientboundLevelParticlesPacket)
            return BlindstoneDiagnostics.PacketPath.SECONDARY_EVENTS;
        if(p instanceof ClientboundSetPassengersPacket || p instanceof ClientboundSetEntityLinkPacket
                || p instanceof ClientboundTakeItemEntityPacket || p instanceof ClientboundDamageEventPacket
                || p instanceof ClientboundSetEntityDataPacket) return BlindstoneDiagnostics.PacketPath.ENTITY_REFERENCES;
        if(p instanceof ClientboundAddEntityPacket || p instanceof ClientboundRemoveEntitiesPacket
                || p instanceof ClientboundMoveEntityPacket || p instanceof ClientboundTeleportEntityPacket
                || p instanceof ClientboundEntityPositionSyncPacket || p instanceof ClientboundMoveMinecartPacket
                || p instanceof ClientboundSetEquipmentPacket || p instanceof ClientboundSetEntityMotionPacket
                || p instanceof ClientboundUpdateMobEffectPacket || p instanceof ClientboundUpdateAttributesPacket
                || p instanceof ClientboundRotateHeadPacket || p instanceof ClientboundEntityEventPacket
                || p instanceof ClientboundAnimatePacket || p instanceof ClientboundHurtAnimationPacket
                || p instanceof ClientboundProjectilePowerPacket || p instanceof ClientboundRemoveMobEffectPacket
                || p instanceof ClientboundMountScreenOpenPacket || p instanceof ClientboundSwingAnimationPacket
                || p instanceof ClientboundSetCameraPacket || p instanceof ClientboundPlayerCombatKillPacket)
            return BlindstoneDiagnostics.PacketPath.ENTITY_TRACKING;
        return null;
    }
    private final class Context implements PacketFilter.Context {
        final Session s;
        // Only earlier chunks of this bundle are visible to later children.
        // These masks stay provisional until the whole frame is dispatched.
        final Map<Long,Pending> preceding;
        Context(Session s,Map<Long,Pending> preceding){this.s=s;this.preceding=preceding;}
        public boolean deferred(){return preceding!=null;}
        public ServerLevel level(){return s.level;}
        public ConcealmentPolicy policy(){return s.policy;}
        public boolean isAuthorized(BlockPos pos){return !s.policy.protects(s.level,pos) || discovered(pos);}
        public boolean discovered(BlockPos pos){
            var p=preceding==null?null:preceding.get(ChunkPos.pack(pos));
            return p!=null && reveals(p.publishedMasks,pos) || delivered(s,pos);
        }
        // Deferred children already applied their transitions once at acceptance.
        public boolean beforeFilter(Packet<?> packet) { return deferred() || transition(s, packet); }
        public boolean needsCorrection(BlockPos pos) {
            return s.player.isWithinBlockInteractionRange(pos, 1.0);
        }
        public void observed(Packet<?> packet, boolean filtered) {
            var category = path(packet);
            if (category != null) {
                diagnostics.observed(category, filtered);
                diagnostics.enforcement(category, true);
            }
        }
        public boolean isEntityVisible(int id){if(id==s.player.getId())return true;var e=s.level.getEntity(id);return e instanceof Player||s.announced.contains(id)&&e!=null&&entityMayBeSeen(s.player,e);}
        public boolean maySpawnEntity(int id){var e=s.level.getEntity(id);return e!=null&&entityMayBeSeen(s.player,e);}
        public boolean isEntityKnown(int id){return id==s.player.getId()||s.level.getEntity(id)instanceof Player||s.announced.contains(id);}
        public boolean isPlayerEntity(int id){return id==s.player.getId()||s.level.getEntity(id)instanceof Player;}
        public void entitySpawned(int id){if(s.announced.size()>=MAX_KNOWN_ENTITIES&&!s.announced.contains(id))throw new IllegalStateException("Entity memory budget exhausted");s.announced.add(id);}
        public void entityRemoved(int id){s.announced.remove(id);}
        public Map<Integer,SectionVisibility> masks(ChunkPos chunk){
            var p=preceding==null?null:preceding.get(chunk.pack());
            return p==null ? s.state.deliveredSections(chunk.pack()) : p.publishedMasks;
        }
        public Vec3 viewerPosition(){return s.player.position();}
        public ClientboundLightUpdatePacketData light(ChunkPos chunk){if(s.engineLight)return engineLight(s,chunk);var p=s.pending.get(chunk.pack());var light=p==null?null:s.lights.getReady(chunk,p.generation);if(light==null)throw new IllegalStateException("Filtered lighting is not ready");return light;}
    }
    private record FrozenContext(ServerLevel level,ConcealmentPolicy policy,Map<Long,Map<Integer,SectionVisibility>> views) implements PacketFilter.Context {
        public boolean isAuthorized(BlockPos pos){return !policy.protects(level, pos)||masks(ChunkPos.containing(pos)).getOrDefault(pos.getY()>>4,SectionVisibility.none()).isRevealed(pos.getX()&15,pos.getY()&15,pos.getZ()&15);}
        public boolean isEntityVisible(int id){return false;}
        public Map<Integer,SectionVisibility> masks(ChunkPos chunk){return views.getOrDefault(chunk.pack(),Map.of());}
    }
    private final class Session {
        final Set<Long> reserved = new HashSet<>();
        ServerPlayer player;
        final Connection transport;
        final net.minecraft.server.network.ServerGamePacketListenerImpl listener;
        final ServerLevel level;
        final ViewerState state;
        ConcealmentPolicy policy;
        final LinkedHashMap<Integer,EntitySight> entityVisibility=new LinkedHashMap<>();
        final Set<Integer> announced=new HashSet<>();final Set<Long> clientChunks=new HashSet<>();
        final Map<Long,Map<Integer,SectionVisibility>> desired=new HashMap<>();
        final Map<Long,PacketFilter.Context> lightContexts=new HashMap<>();
        final Map<Long,DeliveredPublicChunk> publicChunks = new HashMap<>();
        boolean engineLight;
        final Set<Long> maskReservations = new HashSet<>();
        final Map<Long,Long> interruptedSince = new HashMap<>();
        final LinkedHashSet<Long> deferred = new LinkedHashSet<>();
        long maskBytesPerChunk() { return (policy.maxY() - policy.minY()) / 16L * 1024; }
        final Map<Long,Pending> pending=new LinkedHashMap<>();final ArrayDeque<Batch>batches=new ArrayDeque<>();
        LightScheduler lights;Batch openBatch;Packet<?> trustedPacket;long generation;
        int previousVehicleId=-1;AABB previousBody,previousVehicle;VisibilityEvaluator.Job job;Vec3 jobOrigin;AABB jobBody;
        long lastRefresh=-100,lastSafeDelivery;int rayWorkUsed;boolean dirty=true,exteriorEmpty,exteriorSight;
        Map<Long,Map<Integer,SectionVisibility>> publishingMasks=Map.of();
        Session(ServerPlayer player, BlindstoneConfig.EffectiveConfig config) {
            this.player = player;
            listener = player.connection;
            transport = listener == null ? null : connection(player);
            level = player.level();
            policy = config.forLevel(level);
            engineLight = level.dimension().equals(Level.NETHER) && policy.preservesNetherLight();
            state = new ViewerState(config.settings().budgets().maxTrackedChunksPerViewer(), policy.minY() >> 4, policy.maxY() >> 4);
        }
        VisibilityEvaluator.SafetyInput cachedSafetyInput,lastCollectedSafety;
        VisibilityEvaluator.Result safetyResult;
        // Most recently accepted body cells. Recollected on movement and cleared on any reset.
        Map<Long,Map<Integer,SectionVisibility>> bodySafety=Map.of();
        // Cells reachable by the sight jobs behind any unsent mask.
        final List<GeometrySnapshot.Reach> sightEvidence=new ArrayList<>();
        boolean unprovenSight;
        ChunkPos arrival;
        long arrivalTick;
        long earlySenderTick = -1;
        BlockPos opening;
        boolean retriedOpening;
        long lastExpeditedBreak = -1;
        BlockPos publishedBreak;
        boolean safetyPublished;
        void reprepareLighting(){
            reserved.clear();
            batches.forEach(waiting::remove);
            for (var batch : batches) {
                batch.group = null;
                waiting.put(batch, this);
            }
            publicChunks.clear();
            sightEvidence.clear();
            unprovenSight = false;
            opening = null;
            publishedBreak = null;
            safetyResult = null;
            lastCollectedSafety = null;
            bodySafety = Map.of();
            if (lights != null) lights.reset();
            pending.clear();
            deferred.clear();
            interruptedSince.clear();
            lightContexts.clear();
            publishingMasks = Map.of();
        }
        void clearLighting(){
            // The sender charges a credit before the start frame. A retained listener
            // cannot receive an acknowledgment for a finish that was never dispatched.
            for(var batch:batches) if(batch.originalBatch && !batch.frames.isEmpty())
                listener.chunkSender.onChunkBatchReceivedByClient(9);
            if(openBatch!=null) listener.chunkSender.onChunkBatchReceivedByClient(9);
            var failure=new IllegalStateException("Blindstone delivery session ended before publication");
            for(var batch:batches) for(var frame:batch.frames) if(frame.callback!=null)
                ((PacketCompletion)transport).blindstone$complete(frame.callback,failure);
            if(openBatch!=null) for(var frame:openBatch.frames) if(frame.callback!=null)
                ((PacketCompletion)transport).blindstone$complete(frame.callback,failure);
            reprepareLighting();batches.forEach(waiting::remove);batches.clear();openBatch=null;
        }
    }
    private static final class Pending {
        final long key,generation,queuedTick;final Map<Integer,SectionVisibility>masks;
        ClientboundLightUpdatePacketData preservedLight;
        // Overdue work kept its light through an edit and needs a fresh one next.
        boolean relight;
        boolean urgent;
        long distance;
        PacketFilter.Context context;ClientboundLevelChunkWithLightPacket prepared;Map<Integer,SectionVisibility>publishedMasks=Map.of();long preparedTick;
        Pending(long key,Map<Integer,SectionVisibility>masks,long generation,long tick){this.key=key;this.masks=masks;this.generation=generation;queuedTick=tick;}
    }
    private static final class Batch {
        final boolean originalBatch;
        final long tick;
        final List<Frame> frames = new ArrayList<>();
        int chunkCount, sentChunks;
        Set<Long> group; // Null until all slots for the next group are reserved.
        Batch(boolean originalBatch,long tick){this.originalBatch=originalBatch;this.tick=tick;}
        // The sender normally honors batchLimit. A direct vanilla stream may
        // exceed it, but a bundle must always be prepared as a single frame.
        Set<Long> nextGroup(int capacity) {
            if (keys().size() <= capacity) return keys();
            if (!originalBatch) throw new IllegalStateException("Atomic chunk bundle exceeds preparation capacity");
            var prefix = new LinkedHashSet<Long>();
            for (long key : keys()) {
                prefix.add(key);
                if (prefix.size() == capacity) break;
            }
            return prefix;
        }

        void forget(long key) {
            keys().remove(key);
            if (group != null) group.remove(key);
        }

        boolean hasSuffix() { return group.size() < keys().size(); }

        int preparedFrameCount() {
            if (!hasSuffix()) return frames.size();
            for (int i = 0; i < frames.size(); i++) {
                if (frames.get(i).packet instanceof ClientboundLevelChunkWithLightPacket chunk) {
                    long key = ChunkPos.pack(chunk.x(), chunk.z());
                    if (keys.contains(key) && !group.contains(key)) return i;
                }
            }
            throw new IllegalStateException("Missing chunk in reserved batch");
        }

        void advance() {
            // Repeated coordinates may occur again in the unsent suffix.
            // Keep cancellation across a forget followed by a re-track.
            var live = keys;
            group = keys = null;
            keys().retainAll(live);
        }

        // Only query after the batch has closed. An open batch can still gain frames.
        private Set<Long> keys;
        Set<Long> keys() {
            if (keys == null) {
                keys = new LinkedHashSet<>();
                for (var frame : frames) {
                    if (frame.packet instanceof ClientboundLevelChunkWithLightPacket chunk)
                        keys.add(ChunkPos.pack(chunk.x(), chunk.z()));
                    else if (frame.packet instanceof ClientboundBundlePacket)
                        keys.addAll(collectChunkKeys(frame.packet));
                }
            }
            return keys;
        }
    }
    private static final class EntitySight {
        final UUID uuid;
        final Vec3 eyes;
        final AABB box;
        int sample;
        boolean visible, complete;
        VisibilityEvaluator.EntityRay ray;
        EntitySight(UUID uuid, Vec3 eyes, AABB box) {
            this.uuid = uuid;
            this.eyes = eyes;
            this.box = box;
        }
    }
    private record Frame(Packet<?> packet,ChannelFutureListener callback,boolean flush){}
}
