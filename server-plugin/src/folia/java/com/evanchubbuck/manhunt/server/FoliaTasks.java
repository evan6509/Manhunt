package com.evanchubbuck.manhunt.server;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.bukkit.Location;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.DoubleChestInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.Plugin;

final class FoliaTasks extends Tasks implements Listener {
    private record MovingView(Inventory inventory, Entity holder) {}
    private final Map<UUID, MovingView> moving = new ConcurrentHashMap<>();

    // Resolving even a non-snapshot block holder can read the world. Identify moving
    // holders during the open event, while the server is interacting with the container.
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void opened(InventoryOpenEvent event) {
        var inventory = event.getInventory();
        var id = event.getPlayer().getUniqueId();
        if (inventory.getHolder(false) instanceof Entity holder) {
            moving.put(id, new MovingView(inventory, holder));
        } else {
            moving.remove(id);
        }
    }

    @EventHandler
    public void closed(InventoryCloseEvent event) {
        moving.remove(event.getPlayer().getUniqueId());
    }

    @EventHandler
    public void left(PlayerQuitEvent event) {
        moving.remove(event.getPlayer().getUniqueId());
    }

    FoliaTasks(Plugin plugin) {
        super(plugin);
    }

    @Override
    void clock(Runnable tick) {
        plugin.getServer().getGlobalRegionScheduler().runAtFixedRate(plugin, ignored -> tick.run(), 1, 1);
    }

    @Override
    void global(Runnable task) {
        var server = plugin.getServer();
        if (server.isGlobalTickThread()) task.run();
        else server.getGlobalRegionScheduler().execute(plugin, task);
    }

    @Override
    void player(Player player, Runnable task, Runnable retired) {
        // execute(false) means even the retirement callback will never be invoked.
        boolean queued = player.getScheduler().execute(plugin, () -> {
            if (player.isOnline()) task.run();
            else retired.run();
        }, retired, 1);
        if (!queued) retired.run();
    }

    @Override
    void nextTick(Player player, Runnable task) {
        player(player, task, () -> {});
    }

    @Override
    boolean ownsItem(org.bukkit.entity.Item item) {
        return plugin.getServer().isOwnedByCurrentRegion(item);
    }

    @Override
    void container(Player viewer, Inventory inventory, Runnable task) {
        var server = plugin.getServer();
        // Moving inventories follow their holder. Never query a remote entity's location.
        var view = moving.get(viewer.getUniqueId());
        if (view != null && view.inventory() == inventory) {
            Entity holder = view.holder();
            if (server.isOwnedByCurrentRegion(holder)) task.run();
            else holder.getScheduler().execute(plugin, () -> {
                if (server.isOwnedByCurrentRegion(holder) && inventory.getViewers().contains(viewer)) task.run();
            }, null, 1);
            return;
        }
        Location block = inventory.getLocation();
        if (block == null || owns(inventory, block)) {
            task.run();
        } else {
            server.getRegionScheduler().execute(plugin, block, () -> {
                if (plugin.isEnabled() && owns(inventory, block) && inventory.getViewers().contains(viewer)) task.run();
            });
        }
    }

    private boolean owns(Inventory inventory, Location block) {
        var server = plugin.getServer();
        if (inventory instanceof DoubleChestInventory chest) {
            return server.isOwnedByCurrentRegion(chest.getLeftSide().getLocation())
                    && server.isOwnedByCurrentRegion(chest.getRightSide().getLocation());
        }
        return server.isOwnedByCurrentRegion(block);
    }
}
