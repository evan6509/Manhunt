package com.evanchubbuck.manhunt.server;

import java.io.IOException;
import java.util.logging.Level;
import org.bukkit.GameRule;
import org.bukkit.event.Listener;
import org.bukkit.plugin.java.JavaPlugin;

public final class ManhuntPlugin extends JavaPlugin {
    private HuntService service;

    @Override
    public void onDisable() {
        if (service != null) service.shutdown();
    }

    @Override
    public void onEnable() {
        Tasks tasks = Tasks.create(this);
        var worldId = getServer().getWorlds().getFirst().getUID();
        try {
            var store = new HuntStore(getDataFolder().toPath().resolve(worldId + ".properties"));
            service = new HuntService(tasks, store, GameRule.LOCATOR_BAR);
        } catch (IOException failure) {
            getLogger().log(Level.SEVERE, "Cannot recover Manhunt. Preserving the save file.", failure);
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        var events = new HuntEvents(tasks, service);
        getServer().getPluginManager().registerEvents(events, this);
        if (tasks instanceof Listener listener) getServer().getPluginManager().registerEvents(listener, this);
        getCommand("manhunt").setExecutor(events);
        tasks.global(service::reconcileRules);
        tasks.clock(service::tick);
        for (var player : getServer().getOnlinePlayers()) tasks.nextTick(player, () -> service.ready(player));
    }
}
