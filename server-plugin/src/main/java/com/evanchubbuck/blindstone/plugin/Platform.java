package com.evanchubbuck.blindstone.plugin;

import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

/** The common JAR must load with only the Spigot API present. */
class Platform {
    static final long PERIOD = 5;
    final Plugin plugin;

    Platform(Plugin plugin) {
        this.plugin = plugin;
    }

    static Platform create(Plugin plugin) {
        try {
            Server.class.getMethod("isOwnedByCurrentRegion", Entity.class);
        } catch (NoSuchMethodException spigot) {
            return new Platform(plugin);
        }
        try {
            return (Platform) Class.forName(Platform.class.getPackageName() + ".RegionPlatform")
                    .getDeclaredConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot initialize the region scheduler", failure);
        }
    }

    Runnable repeat(Player player, Runnable scan, Runnable retired) {
        return plugin.getServer().getScheduler().runTaskTimer(plugin, scan, 1, PERIOD)::cancel;
    }

    boolean owns(Entity entity) { return true; }
    boolean ownsArea(Location origin, int radius) { return true; }
}
