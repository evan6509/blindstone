package com.evanchubbuck.blindstone.plugin;

import java.util.List;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class BlindstonePlugin extends JavaPlugin implements Listener {
    private Sessions sessions;

    @Override public void onEnable() {
        sessions = new Sessions(Platform.create(this));
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getOnlinePlayers().forEach(sessions::join);
    }

    @Override public void onDisable() {
        if (sessions != null) sessions.stop();
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) { sessions.join(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) { sessions.quit(event.getPlayer()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        sessions.moving(event.getPlayer(), event.getTo());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        sessions.moving(event.getPlayer(), event.getRespawnLocation());
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (!sender.hasPermission("blindstone.admin")) {
            sender.sendMessage("You need blindstone.admin.");
        } else if (args.length == 0 || args.length == 1 && args[0].equalsIgnoreCase("status")) {
            sender.sendMessage("Blindstone filters nearby Overworld entities by line of sight. Terrain is unchanged.");
        } else if (args.length == 1 && args[0].equalsIgnoreCase("reset")) {
            sessions.reset();
            sender.sendMessage("Recent sightings will be forgotten on each viewer's next scan.");
        } else {
            return false;
        }
        return true;
    }

    @Override public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length != 1 || !sender.hasPermission("blindstone.admin")) return List.of();
        return List.of("status", "reset").stream().filter(s -> s.startsWith(args[0])).toList();
    }
}
