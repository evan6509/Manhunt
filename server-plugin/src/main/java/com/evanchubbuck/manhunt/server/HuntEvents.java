package com.evanchubbuck.manhunt.server;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.EnderDragon;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EnderDragonChangePhaseEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.world.WorldLoadEvent;
import org.bukkit.persistence.PersistentDataType;

final class HuntEvents implements Listener, TabExecutor {
    private final Tasks tasks;
    private final HuntService service;
    private final NamespacedKey dragonRun;

    HuntEvents(Tasks tasks, HuntService service) {
        this.tasks = tasks;
        this.service = service;
        dragonRun = new NamespacedKey(tasks.plugin, "dragon_defeat");
    }

    @EventHandler
    public void loaded(WorldLoadEvent event) {
        var world = event.getWorld();
        tasks.global(() -> {
            service.recoverWorld(world);
            service.reconcileRules();
        });
    }

    @EventHandler
    public void joined(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        tasks.nextTick(player, () -> service.ready(player));
    }

    @EventHandler
    public void respawned(PlayerRespawnEvent event) {
        Player player = event.getPlayer();
        tasks.nextTick(player, () -> service.ready(player));
    }

    @EventHandler
    public void changed(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        tasks.nextTick(player, () -> service.changedWorld(player));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void phase(EnderDragonChangePhaseEvent event) {
        if (event.getNewPhase() != EnderDragon.Phase.DYING) return;
        var dragon = event.getEntity();
        Hunt active = service.current();
        // The phase can precede death by hundreds of ticks. Persist the run on the
        // dragon itself so a later death/reload cannot credit a newly started hunt.
        var data = dragon.getPersistentDataContainer();
        if (data.get(dragonRun, PersistentDataType.STRING) != null) return;
        data.set(dragonRun, PersistentDataType.STRING,
                active == null ? "inactive" : active.run().toString());
        dragonVictory(dragon, active);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void death(EntityDeathEvent event) {
        if (event.getEntity() instanceof Player player) {
            service.death(player);
        } else if (event.getEntity() instanceof EnderDragon dragon) {
            var active = service.current();
            if (active == null) return;
            var run = dragon.getPersistentDataContainer().get(dragonRun, PersistentDataType.STRING);
            // A perched dragon can die without a DYING flight. An unmarked dragon
            // already in flight predates this plugin and must not count.
            if (run == null ? dragon.getPhase() != EnderDragon.Phase.DYING : run.equals(active.run().toString())) {
                dragonVictory(dragon, active);
            }
        }
    }

    private void dragonVictory(EnderDragon dragon, Hunt active) {
        if (active == null) return;
        var killer = dragon.getKiller();
        if (killer != null && active.runner().equals(killer.getUniqueId())) service.victory(active);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void prepare(org.bukkit.event.inventory.PrepareItemCraftEvent event) {
        var grid = event.getInventory();
        if (java.util.Arrays.stream(grid.getMatrix()).anyMatch(service::marked)) grid.setResult(null);
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void automate(org.bukkit.event.block.CrafterCraftEvent event) {
        if (event.getBlock().getState() instanceof org.bukkit.block.Crafter crafter
                && java.util.Arrays.stream(crafter.getInventory().getContents()).anyMatch(service::marked)) {
            event.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void trade(org.bukkit.event.inventory.InventoryClickEvent event) {
        if (event.getRawSlot() == 2 && event.getInventory() instanceof org.bukkit.inventory.MerchantInventory trade
                && (service.marked(trade.getItem(0)) || service.marked(trade.getItem(1)))) event.setCancelled(true);
    }

    private static String permission(String action) {
        return switch (action) {
            case "start", "stop" -> "manhunt.manage";
            case "status", "compass" -> "manhunt." + action;
            default -> null;
        };
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String action = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        String node = permission(action);
        if (node == null || args.length > (action.equals("start") ? 2 : 1)) return false;
        if (!sender.hasPermission(node)) {
            sender.sendMessage("You do not have permission to do that.");
            return true;
        }
        Consumer<String> reply = message -> {
            if (sender instanceof Player player) tasks.player(player, () -> player.sendMessage(message), () -> {});
            else sender.sendMessage(message);
        };
        switch (action) {
            case "status" -> tasks.global(() -> reply.accept(service.status()));
            case "start" -> {
                if (args.length != 2) return false;
                tasks.global(() -> service.start(args[1], reply));
            }
            case "stop" -> tasks.global(() -> service.stop(reply));
            case "compass" -> {
                if (sender instanceof Player player) tasks.player(player, () -> service.compass(player), () -> {});
                else sender.sendMessage("Only a player can request a hunting compass.");
            }
        }
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            return List.of("start", "stop", "status", "compass").stream()
                    .filter(action -> sender.hasPermission(permission(action)))
                    .filter(action -> action.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        }
        if (args.length == 2 && args[0].equalsIgnoreCase("start") && sender.hasPermission("manhunt.manage")) {
            return tasks.plugin.getServer().getOnlinePlayers().stream()
                    .filter(player -> !(sender instanceof Player viewer) || viewer.canSee(player))
                    .map(Player::getName).filter(name -> name.regionMatches(true, 0, args[1], 0, args[1].length())).toList();
        }
        return List.of();
    }
}
