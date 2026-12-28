package com.evanchubbuck.blindstone.plugin;

import ca.spottedleaf.moonrise.common.util.TickThread;
import io.papermc.paper.threadedregions.EntityScheduler.EntitySchedulerTickList;
import io.papermc.paper.threadedregions.scheduler.FoliaEntityScheduler;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import org.bukkit.Location;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.craftbukkit.entity.CraftEntity;
import org.bukkit.entity.Mob;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** Run the development bundle's entity scheduler against simulated region owners. */
class FoliaTest {
    private final CraftEntity craft = new CraftEntity();
    private final Player player = mock(Player.class);
    private final Plugin plugin = mock(Plugin.class);
    private final Server server = mock(Server.class);
    private final Mob target = mock(Mob.class);
    private final World world = mock(World.class);
    private final AtomicBoolean areaOwned = new AtomicBoolean();
    private final AtomicBoolean targetOwned = new AtomicBoolean();
    private Sessions sessions;

    @BeforeEach void setup() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(plugin.getLogger()).thenReturn(Logger.getAnonymousLogger());
        when(player.getScheduler()).thenReturn(new FoliaEntityScheduler(craft));
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(server.isOwnedByCurrentRegion(player)).thenAnswer(call -> TickThread.isTickThreadFor(craft.getHandleRaw()));
        when(server.isOwnedByCurrentRegion(target)).thenAnswer(call -> targetOwned.get() && TickThread.isTickThreadFor(craft.getHandleRaw()));
        when(server.isOwnedByCurrentRegion(world, -3, -3, 2, 2)).thenAnswer(call -> areaOwned.get());
        when(player.isOnline()).thenAnswer(call -> {
            TickThread.ensureTickThread(craft.getHandleRaw(), "wrong player thread");
            return true;
        });
        when(player.isValid()).thenReturn(true);
        when(player.getLocation()).thenReturn(new Location(world, -1, 80, 0));
        when(player.getNearbyEntities(32, 32, 32)).thenReturn(List.of(target));
        when(world.getEnvironment()).thenReturn(World.Environment.NORMAL);
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        when(target.isValid()).thenReturn(true);
        when(target.isVisibleByDefault()).thenReturn(true);
        when(target.isEmpty()).thenReturn(true);
        when(target.getWorld()).thenReturn(world);
        when(target.getUniqueId()).thenReturn(UUID.randomUUID());
        when(target.getLocation()).thenReturn(new Location(world, 11, 80, 2));
        when(player.canSee(target)).thenReturn(true);
        when(player.hasLineOfSight(target)).thenReturn(false, true);
        sessions = new Sessions(assertInstanceOf(RegionPlatform.class, Platform.create(plugin)));
    }

    private void scan() {
        for (int i = 0; i < Platform.PERIOD; i++) craft.taskScheduler.executeTick();
    }

    @Test void migrateWhileHiddenAndRediscoverOnlyAfterBothAreOwned() throws Exception {
        var west = new EntitySchedulerTickList();
        var east = new EntitySchedulerTickList();
        try (var first = Executors.newSingleThreadExecutor(); var next = Executors.newSingleThreadExecutor()) {
            first.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(west);
            }).get();
            sessions.join(player);
            assertEquals(1, west.getAllSchedulers().length);
            assertThrows(IllegalStateException.class, craft.taskScheduler::executeTick);
            first.submit(this::scan).get();
            verify(player, never()).getNearbyEntities(anyDouble(), anyDouble(), anyDouble());
            areaOwned.set(true);
            first.submit(this::scan).get();
            verifyNoInteractions(target);
            targetOwned.set(true);
            first.submit(this::scan).get();
            verify(player).hideEntity(plugin, target);
            clearInvocations(target);
            targetOwned.set(false);
            next.submit(() -> {
                craft.getHandleRaw().owner = Thread.currentThread();
                craft.taskScheduler.registerTo(east);
                scan();
            }).get();
            assertEquals(0, west.getAllSchedulers().length);
            assertEquals(1, east.getAllSchedulers().length);
            verifyNoInteractions(target);
            verify(player, never()).showEntity(plugin, target);
            targetOwned.set(true);
            next.submit(this::scan).get();
            verify(player).showEntity(plugin, target);
            next.submit(() -> {
                craft.getHandleRaw().owner = null;
                craft.taskScheduler.retire();
            }).get();
            assertEquals(0, east.getAllSchedulers().length);
            clearInvocations(server);
            sessions.stop();
            verifyNoInteractions(server);
            verify(player, times(5)).isOnline();
        }
    }

    @Test void alreadyRetiredAndShutdownOutsideOwner() {
        craft.taskScheduler.retire();
        sessions.join(player);
        clearInvocations(server);
        sessions.stop();
        verifyNoInteractions(server);
        verify(player, never()).isOnline();

        var fresh = new CraftEntity();
        fresh.getHandleRaw().owner = Thread.currentThread();
        when(player.getScheduler()).thenReturn(new FoliaEntityScheduler(fresh));
        when(server.isOwnedByCurrentRegion(player)).thenReturn(true, false);
        when(server.isOwnedByCurrentRegion(target)).thenReturn(true);
        doReturn(true).when(player).isOnline();
        areaOwned.set(true);
        sessions = new Sessions(Platform.create(plugin));
        sessions.join(player);
        fresh.taskScheduler.executeTick();
        verify(player).hideEntity(plugin, target);
        sessions.stop();
        verify(player, never()).showEntity(plugin, target);
        for (int i = 0; i < 10; i++) fresh.taskScheduler.executeTick();
        verify(player, times(1)).isOnline();
    }
}
