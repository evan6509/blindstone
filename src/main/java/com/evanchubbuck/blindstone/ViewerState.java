package com.evanchubbuck.blindstone;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;

/** Server-thread-owned, bounded prototype state. No distance or client request grants visibility. */
public final class ViewerState {
    public enum Phase { UNTRACKED, CONCEALED, REVEAL_QUEUED, REVEALED }

    private int maxChunks;
    private final int minSection;
    private final int maxSection;
    private final it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<TrackedChunk> chunks = new it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap<>();

    public ViewerState(int maxChunks, int minSection, int maxSection) {
        if (maxChunks < 1 || maxChunks > 4096 || minSection >= maxSection
                || (long) maxSection - minSection > 64) {
            throw new IllegalArgumentException("Invalid chunk or vertical memory budget");
        }
        this.maxChunks = maxChunks;
        this.minSection = minSection;
        this.maxSection = maxSection;
    }

    /** Called on the owning thread after every session has passed reload validation. */
    public void setMaxTrackedChunks(int limit) {
        if (limit < 1 || limit > 4096 || limit < trackedCount()) throw new IllegalArgumentException("Invalid active viewer limit");
        maxChunks = limit;
    }

    // Conservative bounds over actual tracking, including old chunks after a teleport.
    // Removing an edge can leave a wider box, never an incorrect exclusion.
    private int minX, maxX, minZ, maxZ;

    public boolean mayTrackNear(int x, int z, int radius) {
        return !chunks.isEmpty() && (long)x + radius >= minX && (long)x - radius <= maxX
                && (long)z + radius >= minZ && (long)z - radius <= maxZ;
    }

    /** Saturation refuses tracking; callers must defer safely or disconnect, never send real data. */
    public boolean track(long chunk) {
        if (chunks.containsKey(chunk)) return true;
        if (chunks.size() >= maxChunks) return false;
        int x = net.minecraft.world.level.ChunkPos.getX(chunk), z = net.minecraft.world.level.ChunkPos.getZ(chunk);
        if (chunks.isEmpty()) {
            minX = maxX = x;
            minZ = maxZ = z;
        } else {
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
        }
        chunks.put(chunk, new TrackedChunk());
        return true;
    }

    public Phase phase(long chunk) {
        TrackedChunk tracked = chunks.get(chunk);
        if (tracked == null) return Phase.UNTRACKED;
        if (tracked.pending != null) return Phase.REVEAL_QUEUED;
        return tracked.sent.isEmpty() ? Phase.CONCEALED : Phase.REVEALED;
    }

    public SectionVisibility delivered(long chunk, int sectionY) {
        TrackedChunk tracked = chunks.get(chunk);
        return tracked == null ? SectionVisibility.none()
                : tracked.sent.getOrDefault(sectionY, SectionVisibility.none());
    }

    /** Only a future validated geometry evaluator may supply these masks. One pending plan per chunk. */
    public RevealPlan queue(long chunk, Map<Integer, SectionVisibility> authorized) {
        TrackedChunk tracked = chunks.get(chunk);
        if (tracked == null) throw new IllegalStateException("Chunk is untracked");
        Map<Integer, SectionVisibility> snapshot = Map.copyOf(authorized);
        if (snapshot.keySet().stream().anyMatch(y -> y < minSection || y >= maxSection)) {
            throw new IllegalArgumentException("Authorization outside vertical bounds");
        }
        RevealPlan plan = new RevealPlan(chunk, tracked, tracked.revision, snapshot);
        tracked.pending = plan;
        return plan;
    }

    public boolean isCurrent(RevealPlan plan) {
        return chunks.get(plan.chunk) == plan.owner && plan.owner.revision == plan.revision
                && plan.owner.pending == plan;
    }

    /** Call only after successful coherent delivery; queuing does not authorize normal updates. */
    public boolean markDelivered(RevealPlan plan) {
        if (!isCurrent(plan)) return false;
        if (!plan.sections.isEmpty()) {
            var updated = new HashMap<>(plan.owner.sent);
            plan.sections.forEach((y, mask) -> {
                if (mask.count() != 0) updated.merge(y, mask, SectionVisibility::union);
            });
            plan.owner.sent = Map.copyOf(updated);
        }
        plan.owner.pending = null;
        return true;
    }

    /** Retain previously delivered knowledge; reject geometry work started before this change. */
    public void geometryChanged(long chunk) {
        TrackedChunk tracked = chunks.get(chunk);
        if (tracked != null) {
            tracked.revision++;
            tracked.pending = null;
        }
    }

    public void untrack(long chunk) { chunks.remove(chunk); }

    /** Disconnect, dimension change, teleport, respawn, and accepted config changes invalidate all work. */
    public void reset() { chunks.clear(); }

    /** Revoke every authorization on a position correction without rebuilding
     * the tracking table. The caller may prune this independent resend set. */
    public Set<Long> reconcealTracked() {
        var refresh = new it.unimi.dsi.fastutil.longs.LongOpenHashSet(chunks.size());
        minX = minZ = Integer.MAX_VALUE;
        maxX = maxZ = Integer.MIN_VALUE;
        var entries = chunks.long2ObjectEntrySet().fastIterator();
        while (entries.hasNext()) {
            var entry = entries.next();
            long key = entry.getLongKey();
            int x = net.minecraft.world.level.ChunkPos.getX(key), z = net.minecraft.world.level.ChunkPos.getZ(key);
            minX = Math.min(minX, x);
            maxX = Math.max(maxX, x);
            minZ = Math.min(minZ, z);
            maxZ = Math.max(maxZ, z);
            var tracked = entry.getValue();
            tracked.revision++;
            tracked.pending = null;
            tracked.sent = Map.of();
            refresh.add(key);
        }
        return refresh;
    }

    public int trackedCount() { return chunks.size(); }

    public Set<Long> trackedChunks() { return Set.copyOf(chunks.keySet()); }

    public Map<Integer, SectionVisibility> deliveredSections(long chunk) {
        TrackedChunk tracked = chunks.get(chunk);
        return tracked == null ? Map.of() : tracked.sent;
    }

    public long pendingCount() { return chunks.values().stream().filter(c -> c.pending != null).count(); }

    public static final class RevealPlan {
        private final long chunk;
        private final TrackedChunk owner;
        private final long revision;
        private final Map<Integer, SectionVisibility> sections;

        private RevealPlan(long chunk, TrackedChunk owner, long revision,
                           Map<Integer, SectionVisibility> sections) {
            this.chunk = chunk;
            this.owner = owner;
            this.revision = revision;
            this.sections = sections;
        }

        public Map<Integer, SectionVisibility> sections() { return sections; }
    }

    private static final class TrackedChunk {
        private long revision;
        private RevealPlan pending;
        private Map<Integer, SectionVisibility> sent = Map.of();
    }
}
