package com.evanchubbuck.manhunt.server;

import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.Plugin;

/** Bukkit runs all mutations on the main thread. Only Folia loads the separate scheduler adapter. */
class Tasks {
    final Plugin plugin;

    Tasks(Plugin plugin) {
        this.plugin = plugin;
    }

    static Tasks create(Plugin plugin) {
        try {
            Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
        } catch (ClassNotFoundException ordinaryServer) {
            return new Tasks(plugin);
        }
        try {
            return Class.forName(Tasks.class.getPackageName() + ".FoliaTasks")
                    .asSubclass(Tasks.class).getDeclaredConstructor(Plugin.class).newInstance(plugin);
        } catch (ReflectiveOperationException failure) {
            throw new IllegalStateException("Cannot initialize Folia scheduling", failure);
        }
    }

    void clock(Runnable tick) {
        plugin.getServer().getScheduler().runTaskTimer(plugin, tick, 1, 1);
    }

    void global(Runnable task) {
        task.run();
    }

    void player(Player player, Runnable task, Runnable retired) {
        if (player.isOnline()) task.run();
        else retired.run();
    }

    void nextTick(Player player, Runnable task) {
        plugin.getServer().getScheduler().runTask(plugin, () -> player(player, task, () -> {}));
    }

    boolean ownsItem(org.bukkit.entity.Item item) { return true; }

    void container(Player viewer, Inventory inventory, Runnable task) {
        task.run();
    }
}
