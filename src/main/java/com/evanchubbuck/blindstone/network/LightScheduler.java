package com.evanchubbuck.blindstone.network;

import it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap;
import java.util.Map;
import net.minecraft.network.protocol.game.ClientboundLightUpdatePacketData;
import net.minecraft.world.level.ChunkPos;
import org.jspecify.annotations.Nullable;

/** Per-viewer jobs and generation-keyed cache sharing one explicit global memory cap.
 * World capture, scheduling, invalidation and publication stay on the server thread. Between capture
 * and packet assembly, a job owns all its data, so a memory budget with workers may run it there. */
public final class LightScheduler {
    /** Pass the same instance to every viewer scheduler to enforce a global rather than per-viewer cap. */
    public static final class MemoryBudget {
        private final long maxBytes;
        private long usedBytes;
        private final Map<SharedKey, Shared> shared = new java.util.HashMap<>();
        private final java.util.LinkedHashMap<SharedKey,Shared> idle=new java.util.LinkedHashMap<>();
        private long idleBytes;
        private int schedulers;
        private final java.util.LinkedHashSet<Delivered> delivered = new java.util.LinkedHashSet<>();

        private boolean evictDelivered() {
            if (delivered.isEmpty()) return false;
            var victim = delivered.removeFirst();
            victim.owner().remove(victim.key());
            return true;
        }
        private boolean evictIdle() {
            var iterator=idle.entrySet().iterator();
            if(!iterator.hasNext()) return false;
            var value=iterator.next().getValue();iterator.remove();shared.remove(value.key,value);
            idleBytes-=value.bytes;usedBytes-=value.bytes;return true;
        }
        private void retain(Shared value) {
            idle.put(value.key,value);idleBytes+=value.bytes;
            while(idle.size()>64 || idleBytes>16L*1024*1024) evictIdle();
        }
        private void activate(Shared value) {
            if(idle.remove(value.key)!=null) idleBytes-=value.bytes;
        }
        private final Map<net.minecraft.world.level.chunk.LevelChunk, Object> revisions = new java.util.WeakHashMap<>();
        private Object token(net.minecraft.world.level.chunk.LevelChunk source) {
            return source == null ? null : revisions.computeIfAbsent(source, ignored -> new Object());
        }
        private final java.util.concurrent.Executor workers;
        // Cancelled jobs keep their reservation until their worker stops touching the arrays.
        private final java.util.ArrayList<Shared> abandoned = new java.util.ArrayList<>();
        /** Every phase runs cooperatively inside step. */
        public MemoryBudget(long maxBytes) { this(maxBytes, null); }
        public MemoryBudget(long maxBytes, java.util.concurrent.Executor workers) {
            this.workers = workers;
            if (maxBytes < 262144 || maxBytes > 1_073_741_824L) throw new IllegalArgumentException("Invalid global light memory budget");
            this.maxBytes = maxBytes;
        }
        public synchronized long usedBytes() { reap(); return usedBytes; }
        private void reap() {
            if (abandoned.isEmpty()) return;
            abandoned.removeIf(shared -> {
                if (!shared.compute.finished) return false;
                release(shared.bytes);
                return true;
            });
        }
        public long maxBytes() { return maxBytes; }
        private synchronized boolean reserve(long bytes) {
            if(bytes<0) return false;
            reap();
            while(bytes>maxBytes-usedBytes) if(!evictIdle() && !evictDelivered()) return false;
            usedBytes += bytes;
            return true;
        }
        private synchronized void release(long bytes) {
            usedBytes -= bytes;
            if (usedBytes < 0) throw new IllegalStateException("Invalid light memory accounting");
        }
    }

    private record SharedKey(net.minecraft.server.level.ServerLevel level,
            com.evanchubbuck.blindstone.ConcealmentPolicy policy, ChunkPos center,
            java.util.List<Object> terrain,
            Map<Long,Map<Integer,com.evanchubbuck.blindstone.SectionVisibility>> masks) { }
    private static final class Shared {
        final SharedKey key;
        FilteredLight.Job job;
        long bytes;
        int owners;
        ClientboundLightUpdatePacketData light;
        Compute compute;
        Shared(SharedKey key, FilteredLight.Job job, long bytes) { this.key=key;this.job=job;this.bytes=bytes; }
    }
    /** Volatile completion publishes every array write to the server thread. */
    private static final class Compute implements Runnable {
        private final FilteredLight.Job job;
        private volatile boolean cancelled;
        private volatile boolean finished;
        private Throwable failure;
        Compute(FilteredLight.Job job) { this.job = job; }
        @Override public void run() {
            try { job.compute(() -> cancelled); }
            catch (Throwable error) { failure = error; }
            finally { finished = true; }
        }
    }
    private static final java.util.concurrent.ThreadPoolExecutor WORKERS = createWorkers();
    private static java.util.concurrent.ThreadPoolExecutor createWorkers() {
        // Leave cores for the server thread, network threads and vanilla's own workers.
        int count = Math.clamp((Runtime.getRuntime().availableProcessors() - 1) / 2, 1, 4);
        var ids = new java.util.concurrent.atomic.AtomicInteger();
        // The memory budget bounds submitted jobs, so the queue needs no second limit.
        var pool = new java.util.concurrent.ThreadPoolExecutor(count, count, 30, java.util.concurrent.TimeUnit.SECONDS,
                new java.util.concurrent.LinkedBlockingQueue<>(), task -> {
            var thread = new Thread(task, "blindstone-light-" + ids.incrementAndGet());
            thread.setDaemon(true);
            thread.setPriority(Thread.NORM_PRIORITY - 1);
            return thread;
        });
        pool.allowCoreThreadTimeOut(true);
        return pool;
    }
    public static java.util.concurrent.Executor workers() { return WORKERS; }
    /** Lets a test fixture model the time between server ticks without guessing a sleep. */
    public static boolean workersIdle() { return WORKERS.getQueue().isEmpty() && WORKERS.getActiveCount() == 0; }

    private record Pending(ChunkPos chunk, long generation, Shared shared) { }
    private record Delivered(LightScheduler owner, long key) { }
    private record Ready(long generation, Shared shared) { }

    private SharedKey sharedKey(ChunkPos center, PacketFilter.Context context) {
        var terrain=new java.util.ArrayList<Object>(25);
        Map<Long,Map<Integer,com.evanchubbuck.blindstone.SectionVisibility>> masks=new java.util.HashMap<>();
        for(int z=center.z()-1;z<=center.z()+1;z++) for(int x=center.x()-1;x<=center.x()+1;x++) {
            long key=ChunkPos.pack(x,z);
            var source=context.level().getChunkSource().getChunkNow(x,z);
            terrain.add(memory.token(source));
            // The center fixes the halo coordinates. Omit empty masks from
            // the key and retain all private cells, including neighbor masks.
            var sections = context.masks(new ChunkPos(x,z));
            if (sections.isEmpty()) continue;
            var nonempty=new java.util.HashMap<Integer,com.evanchubbuck.blindstone.SectionVisibility>();
            sections.forEach((y,m)->{if(m.count()!=0)nonempty.put(y,m);});
            if (!nonempty.isEmpty()) masks.put(key,Map.copyOf(nonempty));
        }
        // Terrain horizons depend on one further chunk outside the light halo.
        for(int z=center.z()-2;z<=center.z()+2;z++) for(int x=center.x()-2;x<=center.x()+2;x++) {
            if(Math.abs(z-center.z())<2 && Math.abs(x-center.x())<2) continue;
            var source=context.level().getChunkSource().getChunkNow(x,z);
            terrain.add(memory.token(source));
        }
        return new SharedKey(context.level(),context.policy(),center,java.util.Collections.unmodifiableList(terrain),Map.copyOf(masks));
    }
    private void release(Shared shared) {
        if(--shared.owners==0) {
            if(shared.light!=null) memory.retain(shared);
            else {
                memory.shared.remove(shared.key,shared);
                if (shared.compute != null && !shared.compute.finished) {
                    shared.compute.cancelled = true;
                    memory.abandoned.add(shared);
                } else memory.release(shared.bytes);
            }
        }
    }
    private net.minecraft.server.level.ServerLevel level;
    private boolean registered;
    private final int maxJobs;
    private final int maxReady;
    private final MemoryBudget memory;
    private final Long2ObjectLinkedOpenHashMap<Pending> jobs = new Long2ObjectLinkedOpenHashMap<>();
    private final Long2ObjectLinkedOpenHashMap<Ready> ready = new Long2ObjectLinkedOpenHashMap<>();
    private long completedJobs;
    private long completedOperations;
    private long completedNanos;
    private int lastCompletedCells;

    public LightScheduler(int maxJobs, int maxReady, MemoryBudget memory) {
        if (maxJobs < 1 || maxJobs > 64 || maxReady < 1 || maxReady > 4096 || memory == null)
            throw new IllegalArgumentException("Invalid light scheduler bounds");
        this.maxJobs = maxJobs;
        this.maxReady = maxReady;
        this.memory = memory;
    }

    /** Bind the level early so edits before the first request already advance revisions. */
    public LightScheduler(int maxJobs, int maxReady, MemoryBudget memory, net.minecraft.server.level.ServerLevel level) {
        this(maxJobs, maxReady, memory);
        this.level = level;
    }

    /** False means bounded capacity is full; caller should keep delivery queued and retry. */
    public boolean request(ChunkPos chunk, PacketFilter.Context frozenContext, long generation) {
        if (!frozenContext.level().getServer().isSameThread()) throw new IllegalStateException("Light requests require the owning server thread");
        if(level!=null && level!=frozenContext.level()) throw new IllegalArgumentException("Scheduler cannot cross worlds");
        level=frozenContext.level();
        if(!registered) {registered=true;memory.schedulers++;}
        long key = chunk.pack();
        var cached = ready.getAndMoveToLast(key);
        if (cached != null && cached.generation() == generation) return true;
        var pending = jobs.get(key);
        if (pending != null && pending.generation() == generation) return true;
        remove(key);
        if (jobs.size() >= maxJobs) return false;
        var sharedKey=sharedKey(chunk,frozenContext);
        var shared=memory.shared.get(sharedKey);
        if(shared==null) {
            var layout = FilteredLight.layout(chunk, frozenContext);
            long bytes = layout.bytes();
            while(!memory.reserve(bytes)) if(!evictReady()) return false;
            try {
                shared=new Shared(sharedKey,new FilteredLight.Job(chunk, frozenContext, layout),bytes);
                memory.shared.put(sharedKey,shared);
                if(com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled)
                    com.evanchubbuck.blindstone.diagnostics.WorkMetrics.lightJobs++;
            } catch(RuntimeException|Error failure) {memory.release(bytes);throw failure;}
        }
        memory.activate(shared);
        shared.owners++;
        if (shared.light != null) {
            completedJobs++;
            cache(key, generation, shared);
        } else jobs.put(key,new Pending(chunk,generation,shared));
        return true;
    }

    /** Fair round-robin slices; time and work budgets cover capture, propagation and packet assembly. */
    public int step(int maxOperations, long maxNanos) {
        if (maxOperations < 1 || maxNanos < 1) throw new IllegalArgumentException("Positive light scheduler slice required");
        long start = System.nanoTime();
        int consumed = 0;
        int waiting = 0;
        while (waiting < jobs.size() && consumed < maxOperations) {
            long remaining = maxNanos - (System.nanoTime() - start);
            if (remaining <= 0) break;
            long key = jobs.firstLongKey();
            var pending = jobs.removeFirst();
            boolean released = false;
            try {
                var shared=pending.shared();
                if (shared.light == null) {
                    // Read this volatile before any other job state the worker may have written.
                    if (shared.compute != null && !shared.compute.finished) {
                        jobs.put(key, pending);
                        waiting++;
                        continue;
                    }
                    if (shared.compute != null) {
                        if (shared.compute.failure != null)
                            throw new IllegalStateException("Filtered light worker failed", shared.compute.failure);
                        shared.compute = null;
                    }
                    consumed += shared.job.step(Math.min(4096, maxOperations - consumed), remaining, memory.workers != null);
                }
                waiting = 0;
                if (shared.light!=null || shared.job.isDone()) {
                    completedJobs++;
                    if(shared.light==null) {
                        completedOperations += shared.job.totalOperations();
                        completedNanos += shared.job.totalNanos();
                        lastCompletedCells = shared.job.cellCount();
                        shared.light=shared.job.result();
                        shared.job=null;
                        long bytes=8192L+(long)(shared.light.skyUpdates().size()+shared.light.blockUpdates().size())*2048;
                        for(var masks:shared.key.masks().values()) bytes+=masks.size()*600L;
                        memory.release(shared.bytes);
                        shared.bytes=0;
                        while(!memory.reserve(bytes)) if(!evictReady()) throw new FilteredLight.BudgetExceededException("Global light cache memory exhausted");
                        shared.bytes=bytes;
                    }
                    released = true;
                    cache(key, pending.generation(), shared);
                } else {
                    // Submit as soon as capture finishes, even at the end of this
                    // slice. The next viewer may not get a turn for several ticks.
                    if (memory.workers != null && shared.job.detached()) {
                        var compute = new Compute(shared.job);
                        memory.workers.execute(compute);
                        shared.compute = compute;
                    }
                    jobs.put(key, pending);
                }
            } catch (RuntimeException | Error failure) {
                if (!released) release(pending.shared());
                throw failure;
            }
        }
        if (com.evanchubbuck.blindstone.diagnostics.WorkMetrics.enabled)
            com.evanchubbuck.blindstone.diagnostics.WorkMetrics.lightOperations += consumed;
        return consumed;
    }

    public @Nullable ClientboundLightUpdatePacketData getReady(ChunkPos chunk, long generation) {
        // A different viewer may have completed this exact job since our last slice.
        long key = chunk.pack();
        var value = ready.getAndMoveToLast(key);
        if (value == null) {
            var pending = jobs.get(key);
            if (pending == null || pending.generation() != generation || pending.shared().light == null) return null;
            jobs.remove(key);
            completedJobs++;
            cache(key, generation, pending.shared());
            return pending.shared().light;
        }
        return value != null && value.generation() == generation ? value.shared().light : null;
    }

    public @Nullable ClientboundLightUpdatePacketData peekReady(ChunkPos chunk) {
        var value=ready.getAndMoveToLast(chunk.pack());return value==null?null:value.shared().light;
    }

    public void revise(ChunkPos changed) {
        revise(memory, level, changed);
    }

    private static void revise(MemoryBudget memory, net.minecraft.server.level.ServerLevel level, ChunkPos changed) {
        if (level == null) return;
        var source = level.getChunkSource().getChunkNow(changed.x(), changed.z());
        if (source != null) memory.revisions.remove(source);
    }

    /** Drop unowned results that reveal a changed cell. Nobody was watching, so no viewer
     * advanced the chunk revision, and a returning viewer could otherwise match old light.
     * Without any viewer in the level nobody tracks its public cells either. */
    public static void changed(MemoryBudget memory, net.minecraft.server.level.ServerLevel level, net.minecraft.core.BlockPos pos,
            boolean watched) {
        if (memory.idle.isEmpty()) return;
        long chunk = ChunkPos.pack(pos);
        var iterator = memory.idle.values().iterator();
        while (iterator.hasNext()) {
            var shared = iterator.next();
            if (shared.key.level() != level) continue;
            var sections = shared.key.masks().get(chunk);
            var mask = sections == null ? null : sections.get(pos.getY() >> 4);
            boolean revealed = mask != null && mask.isRevealed(pos.getX() & 15, pos.getY() & 15, pos.getZ() & 15);
            boolean unwatched = !watched && Math.abs(shared.key.center().x() - (pos.getX() >> 4)) <= 2
                    && Math.abs(shared.key.center().z() - (pos.getZ() >> 4)) <= 2;
            if (!revealed && !unwatched) continue;
            iterator.remove();
            memory.shared.remove(shared.key, shared);
            memory.idleBytes -= shared.bytes;
            memory.release(shared.bytes);
        }
    }

    /** Every center whose 15-block halo touches this changed chunk is invalidated. */
    public void invalidate(ChunkPos changed) {
        invalidateShared(changed);
        invalidateLocal(changed);
    }

    /** All schedulers for this level share the revision and idle cache. */
    public void invalidateShared(ChunkPos changed) {
        invalidateShared(memory, level, changed);
    }

    public static void invalidateShared(MemoryBudget memory, net.minecraft.server.level.ServerLevel level, ChunkPos changed) {
        revise(memory, level, changed);
        var idleIterator=memory.idle.entrySet().iterator();
        while(idleIterator.hasNext()) {
            var shared=idleIterator.next().getValue();
            if (shared.key.level() != level) continue;
            if(Math.abs(shared.key.center().x()-changed.x())<=2 && Math.abs(shared.key.center().z()-changed.z())<=2) {
                idleIterator.remove();memory.shared.remove(shared.key,shared);memory.idleBytes-=shared.bytes;memory.release(shared.bytes);
            }
        }
    }

    /** Drop this viewer's jobs and ready results after the shared invalidation. */
    public void invalidateLocal(ChunkPos changed) {
        for (int z = changed.z() - 2; z <= changed.z() + 2; z++)
            for (int x = changed.x() - 2; x <= changed.x() + 2; x++) {
                long key=ChunkPos.pack(x,z);
                var old=ready.getAndMoveToLast(key);
                remove(key);
                if(old!=null && old.shared().owners==0 && memory.idle.remove(old.shared().key)!=null) {
                    var shared=old.shared();memory.idleBytes-=shared.bytes;memory.shared.remove(shared.key,shared);memory.release(shared.bytes);
                }
            }
    }

    /** Only published generations may be displaced by a different viewer. */
    public void delivered(long key, long generation) {
        var value = ready.get(key);
        if (value != null && value.generation() == generation)
            memory.delivered.add(new Delivered(this, key));
    }

    public void forget(ChunkPos chunk) { remove(chunk.pack()); }
    public void reset() {
        jobs.values().forEach(job -> release(job.shared()));
        while (evictReady()) { }
        jobs.clear();
        ready.clear();
        if(registered) {
            registered=false;
            if(--memory.schedulers==0) while(memory.evictIdle()) { }
        }
    }
    public int pendingCount() { return jobs.size(); }
    public int readyCount() { return ready.size(); }
    public long completedJobs() { return completedJobs; }
    public long completedOperations() { return completedOperations; }
    public long completedNanos() { return completedNanos; }
    public int lastCompletedCells() { return lastCompletedCells; }

    private void cache(long key, long generation, Shared shared) {
        while(ready.size()>=maxReady) evictReady();
        ready.put(key,new Ready(generation,shared));
    }
    private boolean evictReady() {
        if (ready.isEmpty()) return false;
        remove(ready.firstLongKey());
        return true;
    }
    private void remove(long key) {
        var pending = jobs.remove(key);
        if (pending != null) release(pending.shared());
        var cached = ready.remove(key);
        if (cached != null) {
            memory.delivered.remove(new Delivered(this, key));
            release(cached.shared());
        }
    }
    private static boolean near(ChunkPos a, ChunkPos b) {
        return Math.abs((long) a.x() - b.x()) <= 1 && Math.abs((long) a.z() - b.z()) <= 1;
    }
}
