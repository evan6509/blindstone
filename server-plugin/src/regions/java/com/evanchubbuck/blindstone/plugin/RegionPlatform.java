package com.evanchubbuck.blindstone.plugin;

import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

final class RegionPlatform extends Platform {
    RegionPlatform(Plugin plugin) { super(plugin); }

    @Override Runnable repeat(Player player, Runnable scan, Runnable retired) {
        var task = player.getScheduler().runAtFixedRate(plugin, ignored -> scan.run(), retired, 1, PERIOD);
        if (task == null) {
            retired.run();
            return () -> {};
        }
        return task::cancel;
    }

    @Override boolean owns(Entity entity) {
        return plugin.getServer().isOwnedByCurrentRegion(entity);
    }

    @Override boolean ownsArea(Location origin, int radius) {
        int x = origin.getBlockX(), z = origin.getBlockZ();
        return plugin.getServer().isOwnedByCurrentRegion(origin.getWorld(),
                (x - radius) >> 4, (z - radius) >> 4, (x + radius) >> 4, (z + radius) >> 4);
    }
}
