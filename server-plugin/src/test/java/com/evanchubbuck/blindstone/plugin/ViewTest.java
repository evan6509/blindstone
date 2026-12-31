package com.evanchubbuck.blindstone.plugin;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.*;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ViewTest {
    private final Plugin plugin = mock(Plugin.class);
    private final World world = mock(World.class);
    private final Player player = mock(Player.class);
    private final List<Entity> nearby = new ArrayList<>();
    private final Set<Entity> ours = new HashSet<>(), theirs = new HashSet<>(), visible = new HashSet<>();
    private final Platform platform = new Platform(plugin);
    private final View view = new View(platform, player, () -> true);
    private Mob mob;

    @BeforeEach void setup() {
        when(world.getEnvironment()).thenReturn(World.Environment.NORMAL);
        when(world.isChunkLoaded(anyInt(), anyInt())).thenReturn(true);
        viewer(player);
        when(player.canSee(any(Entity.class))).thenAnswer(call ->
                !ours.contains(call.getArgument(0)) && !theirs.contains(call.getArgument(0)));
        when(player.hasLineOfSight(any(Entity.class))).thenAnswer(call -> visible.contains(call.getArgument(0)));
        doAnswer(call -> { assertTrue(ours.add(call.getArgument(1))); return null; })
                .when(player).hideEntity(eq(plugin), any());
        doAnswer(call -> { assertTrue(ours.remove(call.getArgument(1))); return null; })
                .when(player).showEntity(eq(plugin), any());
        mob = add(Mob.class, 12);
    }

    private void viewer(Player p) {
        when(p.getUniqueId()).thenReturn(UUID.randomUUID());
        when(p.isOnline()).thenReturn(true);
        when(p.isValid()).thenReturn(true);
        when(p.getWorld()).thenReturn(world);
        when(p.getLocation()).thenReturn(new Location(world, -1, 64, 0));
        when(p.getNearbyEntities(32, 32, 32)).thenReturn(nearby);
    }

    private <T extends Entity> T add(Class<T> type, int x) {
        T target = mock(type);
        when(target.getUniqueId()).thenReturn(UUID.randomUUID());
        when(target.getWorld()).thenReturn(world);
        when(target.getLocation()).thenReturn(new Location(world, x, 64, 0));
        when(target.isValid()).thenReturn(true);
        when(target.isVisibleByDefault()).thenReturn(true);
        when(target.isEmpty()).thenReturn(true);
        nearby.add(target);
        return target;
    }

    @Test void perViewerDiscoveryReconcealmentAndReset() {
        Player second = mock(Player.class);
        viewer(second);
        when(second.canSee(mob)).thenReturn(true);
        when(second.hasLineOfSight(mob)).thenReturn(true);
        new View(platform, second, () -> true).scan();
        view.scan();
        assertEquals(Set.of(mob), ours);
        verify(second, never()).hideEntity(any(), any());
        visible.add(mob);
        view.scan();
        assertTrue(ours.isEmpty());
        visible.clear();
        view.scan();
        view.scan();
        assertTrue(ours.isEmpty());
        view.scan();
        assertEquals(Set.of(mob), ours);
        visible.add(mob);
        view.scan();
        visible.clear();
        view.forget();
        view.scan();
        assertEquals(Set.of(mob), ours);
        view.forget();
        view.scan();
        verify(player, times(2)).showEntity(plugin, mob);
    }

    @Test void onlyReleaseOurOwnHideAndNeverGrantDefaultHiddenVisibility() {
        theirs.add(mob);
        view.scan();
        view.releaseAll();
        verify(player, never()).showEntity(any(), any());
        theirs.clear();
        view.scan();
        theirs.add(mob);
        visible.add(mob);
        view.scan();
        assertTrue(ours.isEmpty());
        assertFalse(player.canSee(mob));
        theirs.clear();
        visible.clear();
        view.forget();
        view.scan();
        when(mob.isVisibleByDefault()).thenReturn(false);
        view.scan();
        view.releaseAll();
        verify(player, times(1)).showEntity(plugin, mob);
    }

    @Test void rangeRidersSafetyAndWorldExclusions() {
        var frame = add(ItemFrame.class, 8);
        var cart = add(Minecart.class, 10);
        var boat = add(Boat.class, 13);
        var stand = add(ArmorStand.class, 19);
        add(Player.class, 14);
        add(Item.class, 12);
        add(Mob.class, 32);
        add(Mob.class, 3);
        view.scan();
        assertEquals(Set.of(mob, frame, cart, boat, stand), ours);
        when(mob.isInsideVehicle()).thenReturn(true);
        when(cart.isEmpty()).thenReturn(false);
        when(stand.getLocation()).thenReturn(new Location(world, -4, 64, 0));
        when(boat.getLocation()).thenReturn(new Location(world, 90, 64, 0));
        nearby.clear();
        view.scan();
        assertEquals(Set.of(frame), ours);
        when(world.getEnvironment()).thenReturn(World.Environment.NETHER);
        view.scan();
        assertTrue(ours.isEmpty());
    }

    @Test void noRayAcrossUnloadedChunks() {
        when(world.isChunkLoaded(-1, 0)).thenReturn(false);
        view.scan();
        verify(player, never()).hasLineOfSight(any(Entity.class));
        verify(world, never()).getChunkAt(anyInt(), anyInt());
        assertTrue(ours.isEmpty());
    }

    @Test void teleportDuringHideAbortsTheOldSearch() {
        var other = add(Mob.class, 9);
        doAnswer(call -> { view.forget(); return null; }).when(player).hideEntity(plugin, mob);
        view.scan();
        verify(player).hideEntity(plugin, mob);
        verify(player, never()).hasLineOfSight(other);
    }

    @Test void persistentFailureDoesNotBlockHealthyTargets() {
        view.scan();
        visible.add(mob);
        doThrow(new IllegalStateException()).when(player).showEntity(plugin, mob);
        var other = add(Mob.class, 8);
        assertThrows(IllegalStateException.class, view::scan);
        assertEquals(Set.of(mob, other), ours);
        when(other.getLocation()).thenReturn(new Location(world, 80, 64, 0));
        assertThrows(IllegalStateException.class, view::scan);
        assertEquals(Set.of(mob), ours);
        verify(player, times(2)).showEntity(plugin, mob);
    }

    @Test void failedHideDoesNotClaimOwnership() {
        doThrow(new IllegalStateException()).when(player).hideEntity(plugin, mob);
        assertThrows(IllegalStateException.class, view::scan);
        view.releaseAll();
        verify(player, never()).showEntity(any(), any());
    }

    @Test void failedSchedulingAndRetirementFenceStaleScans() {
        when(plugin.getLogger()).thenReturn(java.util.logging.Logger.getAnonymousLogger());
        var scans = new ArrayList<Runnable>();
        var sessions = new Sessions(new Platform(plugin) {
            @Override Runnable repeat(Player p, Runnable scan, Runnable retire) {
                scans.add(scan);
                if (scans.size() <= 2) throw new IllegalStateException();
                return null;
            }
        });
        sessions.join(player);
        assertEquals(2, scans.size());
        scans.forEach(Runnable::run);
        sessions.join(player);
        assertEquals(3, scans.size());
        scans.getLast().run();
        verify(player, never()).getNearbyEntities(anyDouble(), anyDouble(), anyDouble());
    }

    @Test void aFailedReleaseCanBeRetried() {
        view.scan();
        visible.add(mob);
        doThrow(new IllegalStateException("temporary failure")).doNothing().when(player).showEntity(plugin, mob);
        assertThrows(IllegalStateException.class, view::scan);
        view.scan();
        verify(player, times(2)).showEntity(plugin, mob);
    }

    @Test void permanentReleaseFailureDoesNotStarveOtherTargets() {
        view.scan();
        visible.add(mob);
        doThrow(new IllegalStateException("permanent")).when(player).showEntity(plugin, mob);
        var other = add(Mob.class, 10);
        for (int i = 0; i < 20; i++) assertThrows(IllegalStateException.class, view::scan);
        verify(player, times(20)).showEntity(plugin, mob);
        verify(player, times(1)).hideEntity(plugin, other);
        assertEquals(Set.of(mob, other), ours);
    }

    @Test void boundedRotationAndRediscoveryEvenOutsideCandidateBatch() {
        for (int i = 0; i < View.LIMIT; i++) add(Mob.class, 12);
        view.scan();
        verify(player, times(View.CANDIDATES)).hasLineOfSight(any(Entity.class));
        for (int i = 0; i < 5; i++) view.scan();
        assertEquals(View.LIMIT, ours.size());
        visible.addAll(ours);
        nearby.clear();
        view.scan();
        assertEquals(View.LIMIT - View.REVIEWS, ours.size());
        for (int i = 1; i < View.LIMIT / View.REVIEWS; i++) view.scan();
        assertTrue(ours.isEmpty());
    }

    @Test void resetAndFreshSessionFenceStaleCallbacks() {
        var scans = new ArrayList<Runnable>();
        var retired = new ArrayList<Runnable>();
        var sessions = new Sessions(new Platform(plugin) {
            @Override Runnable repeat(Player p, Runnable scan, Runnable retire) {
                scans.add(scan);
                retired.add(retire);
                return () -> {};
            }
        });
        sessions.join(player);
        visible.add(mob);
        scans.getFirst().run();
        visible.clear();
        sessions.reset();
        scans.getFirst().run();
        assertEquals(Set.of(mob), ours);
        sessions.moving(player, new Location(world, -200, 70, 0));
        assertTrue(ours.isEmpty());
        sessions.quit(player);
        var replacement = mock(Player.class);
        viewer(replacement);
        UUID id = player.getUniqueId();
        when(replacement.getUniqueId()).thenReturn(id);
        when(replacement.canSee(mob)).thenReturn(true);
        sessions.join(replacement);
        retired.getFirst().run();
        sessions.quit(player);
        scans.getFirst().run();
        assertTrue(ours.isEmpty());
        scans.getLast().run();
        verify(replacement).hideEntity(plugin, mob);
        sessions.stop();
        scans.getLast().run();
        verify(replacement).showEntity(plugin, mob);
        verify(replacement, times(1)).getNearbyEntities(32, 32, 32);
    }
}
