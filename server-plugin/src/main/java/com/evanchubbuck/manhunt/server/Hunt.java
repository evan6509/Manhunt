package com.evanchubbuck.manhunt.server;

import java.util.UUID;
import org.bukkit.entity.Player;

/** Immutable, safe to hand to another region. No live entity or world references. */
record Hunt(UUID run, UUID runner, String name, UUID world, String dimension, int x, int y, int z) {
    static final int INTERVAL = 20 * 60;

    static Hunt capture(UUID run, Player player) {
        var location = player.getLocation();
        var world = location.getWorld();
        return new Hunt(run, player.getUniqueId(), player.getName(), world.getUID(), world.getKey().toString(),
                location.getBlockX(), location.getBlockY(), location.getBlockZ());
    }

    boolean sameRun(Hunt other) {
        return other != null && run.equals(other.run);
    }
}
