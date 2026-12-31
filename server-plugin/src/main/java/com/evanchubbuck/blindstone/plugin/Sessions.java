package com.evanchubbuck.blindstone.plugin;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import org.bukkit.Location;
import org.bukkit.entity.Player;

/** Session identity, not just UUID, fences callbacks from a previous connection. */
final class Sessions {
    private final Platform platform;
    private final ConcurrentHashMap<UUID, Session> active = new ConcurrentHashMap<>();
    private final AtomicLong generation = new AtomicLong();
    private volatile boolean stopped;

    Sessions(Platform platform) { this.platform = platform; }

    void reset() { generation.incrementAndGet(); }

    void join(Player player) {
        if (stopped) return;
        var session = new Session(player);
        var old = active.put(session.id, session);
        if (old != null) old.close();
        try {
            try {
                session.schedule();
            } catch (RuntimeException failure) {
                if (!session.current() || !platform.owns(player) || !player.isOnline()) throw failure;
                platform.plugin.getLogger().log(Level.WARNING, "Retrying entity scan registration once", failure);
                session.schedule();
            }
        } catch (RuntimeException failure) {
            session.retire();
            platform.plugin.getLogger().log(Level.WARNING, "Could not schedule entity scans", failure);
            return;
        }
        if (!session.current()) {
            session.retire();
            session.cancel.run();
        }
    }

    void quit(Player player) {
        var session = active.get(player.getUniqueId());
        if (session != null && session.player == player && active.remove(session.id, session)) session.close();
    }

    void moving(Player player, Location destination) {
        var session = active.get(player.getUniqueId());
        if (session == null || session.player != player || !platform.owns(player)) return;
        session.view.forget();
        // Release locally while we still own the origin of a long teleport.
        if (destination != null && (destination.getWorld() != player.getWorld()
                || destination.distanceSquared(player.getLocation()) > 4 * View.RANGE * View.RANGE)) {
            session.view.releaseAll();
        }
    }

    void stop() {
        stopped = true;
        for (var session : active.values()) {
            if (active.remove(session.id, session)) session.close();
        }
    }

    private final class Session {
        final Player player;
        final UUID id;
        final View view;
        volatile Runnable cancel = () -> {};
        long seenGeneration;
        boolean warned;

        Session(Player player) {
            this.player = player;
            id = player.getUniqueId();
            view = new View(platform, player, this::current);
        }

        void schedule() {
            var task = platform.repeat(player, this::scan, this::retire);
            if (task == null) retire();
            else cancel = task;
        }

        boolean current() { return !stopped && active.get(id) == this; }

        // May run in Folia's retirement context. Never access Bukkit here.
        void retire() { active.remove(id, this); }

        void close() {
            cancel.run();
            if (platform.owns(player)) view.releaseAll();
        }

        void scan() {
            if (!current() || !platform.owns(player)) return;
            if (!player.isOnline()) {
                quit(player);
                return;
            }
            try {
                long reset = generation.get();
                if (reset != seenGeneration) {
                    seenGeneration = reset;
                    view.forget();
                }
                view.scan();
                warned = false;
            } catch (RuntimeException failure) {
                // A repeating Bukkit task must survive temporary API failures.
                if (!warned) platform.plugin.getLogger().log(Level.WARNING, "Entity scan failed, retrying", failure);
                warned = true;
            }
        }
    }
}
