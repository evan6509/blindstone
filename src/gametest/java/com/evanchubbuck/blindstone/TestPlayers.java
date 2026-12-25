package com.evanchubbuck.blindstone;

import java.util.Map;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;

/** Cleanup for players that a test constructs without logging them in. */
final class TestPlayers {
    private TestPlayers() { }

    /**
     * Constructing a ServerPlayer registers advancement listeners and statistics that only
     * PlayerList.remove releases. Without the same cleanup every simulated player stays reachable
     * for the whole run, and later timing tests pay for it in garbage collection.
     */
    static void discard(ServerPlayer player) {
        player.discard();
        player.getAdvancements().clearTriggers();
        try {
            for (String name : new String[] {"stats", "advancements"}) {
                var field = PlayerList.class.getDeclaredField(name);
                field.setAccessible(true);
                ((Map<?, ?>) field.get(player.level().getServer().getPlayerList())).remove(player.getUUID());
            }
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot release a simulated player", failure);
        }
    }
}
