package com.evanchubbuck.blindstone.plugin;

import java.lang.ref.WeakReference;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.logging.Level;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.ArmorStand;
import org.bukkit.entity.Boat;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Minecart;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;

/** Only the viewer owner accesses these maps. Never retain a remote chunk or mob. */
final class View {
    static final int RANGE = 32;
    static final int CANDIDATES = 32, REVIEWS = 16, LIMIT = 128;
    private final Platform platform;
    private final Player viewer;
    private final BooleanSupplier current;
    private final LinkedHashMap<UUID, WeakReference<Entity>> hidden = new LinkedHashMap<>();
    private final LinkedHashMap<UUID, Long> sightings = new LinkedHashMap<>();
    private int cursor;
    private long pass;
    private long revision;
    private World world;

    View(Platform platform, Player viewer, BooleanSupplier current) {
        this.platform = platform;
        this.viewer = viewer;
        this.current = current;
    }

    void forget() {
        revision++;
        sightings.clear();
        cursor = 0;
    }

    void scan() {
        if (!viewer.isValid() || viewer.isDead()) return;
        var origin = viewer.getLocation();
        if (world != origin.getWorld()) {
            forget();
            world = origin.getWorld();
        }
        pass++;
        // hideEntity/showEntity can synchronously fire events. A listener may
        // teleport or disconnect the viewer and invalidate this scan's origin.
        long started = revision;
        // Pad the query for the player's box and nearby section lookups.
        int range = world.getEnvironment() == World.Environment.NORMAL ? RANGE : 0;
        while (range >= 8 && !platform.ownsArea(origin, range + 4)) range /= 2;
        if (range < 8) range = 0;

        // Reserve part of the budget for rediscovery, even if the local list is crowded.
        // Finish the bounded pass before reporting a target failure to the session's
        // rate-limited logger. A failed release retains ownership for the next pass.
        RuntimeException firstFailure = null;
        int reviews = Math.min(REVIEWS, hidden.size());
        for (int i = 0; i < reviews && !hidden.isEmpty(); i++) {
            if (revision != started || !current.getAsBoolean()) return;
            var entry = hidden.firstEntry();
            var entity = entry.getValue().get();
            if (entity == null) {
                hidden.pollFirstEntry();
                continue;
            }
            hidden.putLast(entry.getKey(), entry.getValue());
            try {
                if (platform.owns(entity)) evaluate(entity, entry.getKey(), origin, range);
            } catch (RuntimeException failure) {
                if (firstFailure == null) firstFailure = failure;
            }
        }
        if (revision != started || !current.getAsBoolean()) return;
        if (range == 0) {
            if (firstFailure != null) throw firstFailure;
            return;
        }
        List<Entity> nearby = viewer.getNearbyEntities(range, range, range);
        int count = Math.min(CANDIDATES, nearby.size());
        for (int i = 0; i < count; i++) {
            if (revision != started || !current.getAsBoolean()) return;
            if (cursor >= nearby.size()) cursor = 0;
            var entity = nearby.get(cursor++);
            try {
                if (!candidate(entity) || !platform.owns(entity)) continue;
                UUID id = entity.getUniqueId();
                var previous = hidden.get(id);
                if (previous != null && previous.get() == entity) continue;
                evaluate(entity, id, origin, range);
            } catch (RuntimeException failure) {
                if (firstFailure == null) firstFailure = failure;
            }
        }
        if (firstFailure != null) throw firstFailure;
    }

    private static boolean candidate(Entity target) {
        return !(target instanceof Player) && (target instanceof Mob || target instanceof ArmorStand
                || target instanceof ItemFrame || target instanceof Boat || target instanceof Minecart);
    }

    private void evaluate(Entity target, UUID id, Location origin, int range) {
        if (!target.isValid() || !target.isVisibleByDefault()) {
            // showEntity on a default-hidden entity would grant visibility.
            hidden.remove(id);
            sightings.remove(id);
            return;
        }
        if (range == 0 || target.getWorld() != world || target.isInsideVehicle() || !target.isEmpty()) {
            release(id, target);
            return;
        }
        Location position = target.getLocation();
        double distance = origin.distanceSquared(position);
        if (distance <= 16 || distance > range * range) {
            release(id, target);
            return;
        }
        // Never adopt someone else's hide. Bukkit also reference-counts later hides by plugin.
        var previous = hidden.get(id);
        boolean shown = viewer.canSee(target);
        if (previous == null && !shown) return;
        if (!loaded(origin, position)) return;
        if (viewer.hasLineOfSight(target)) {
            sightings.putLast(id, pass + 2);
            if (sightings.size() > LIMIT) sightings.pollFirstEntry();
            release(id, target);
        } else if (pass > sightings.getOrDefault(id, 0L) && (previous != null || hidden.size() < LIMIT)) {
            if (!shown) return;
            // Make ownership visible to reentrant teleport/quit handlers during hideEntity.
            var claim = new WeakReference<>(target);
            hidden.put(id, claim);
            try {
                viewer.hideEntity(platform.plugin, target);
            } catch (RuntimeException failure) {
                if (previous == null) hidden.remove(id, claim);
                else hidden.replace(id, claim, previous);
                throw failure;
            }
        }
    }

    private boolean loaded(Location a, Location b) {
        int minX = (Math.min(a.getBlockX(), b.getBlockX()) - 1) >> 4;
        int maxX = (Math.max(a.getBlockX(), b.getBlockX()) + 1) >> 4;
        int minZ = (Math.min(a.getBlockZ(), b.getBlockZ()) - 1) >> 4;
        int maxZ = (Math.max(a.getBlockZ(), b.getBlockZ()) + 1) >> 4;
        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x, z)) return false;
            }
        }
        return true;
    }

    private void release(UUID id, Entity target) {
        var ref = hidden.remove(id);
        if (ref == null) return;
        try {
            viewer.showEntity(platform.plugin, target);
        } catch (RuntimeException failure) {
            hidden.putIfAbsent(id, ref);
            throw failure;
        }
    }

    void releaseAll() {
        for (var id : List.copyOf(hidden.keySet())) {
            if (!platform.owns(viewer)) return;
            var ref = hidden.get(id);
            var target = ref == null ? null : ref.get();
            if (target == null || !platform.owns(target)) continue;
            try {
                if (target.isValid() && target.isVisibleByDefault()) release(id, target);
                else hidden.remove(id);
            } catch (RuntimeException failure) {
                platform.plugin.getLogger().log(Level.WARNING, "Could not release entity visibility", failure);
            }
        }
    }
}
