package com.evanchubbuck.manhunt.server;

import java.util.List;
import java.util.function.Supplier;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.PersistentDataType;

final class Compasses {
    private final Tasks tasks;
    private final Server server;
    private final NamespacedKey marker;
    private final NamespacedKey stamp;
    private final Supplier<Hunt> current;
    private record Snapshot(Hunt hunt, boolean loaded, String value) {}
    private volatile Snapshot cached;

    private String stamp(Hunt hunt, boolean loaded) {
        var snapshot = cached;
        if (snapshot == null || snapshot.hunt != hunt || snapshot.loaded != loaded) {
            snapshot = new Snapshot(hunt, loaded, hunt.toString() + (loaded ? "/loaded" : "/offline"));
            cached = snapshot;
        }
        return snapshot.value;
    }

    Compasses(Tasks tasks, Supplier<Hunt> current) {
        this.tasks = tasks;
        server = tasks.plugin.getServer();
        stamp = new NamespacedKey(tasks.plugin, "snapshot");
        marker = new NamespacedKey(tasks.plugin, "manhunt_compass");
        this.current = current;
    }

    /** Called only by the player's owning thread. Storage does not count as carrying a compass. */
    void refresh(Player player, boolean give) {
        Hunt hunt = current.get();
        boolean runner = hunt != null && hunt.runner().equals(player.getUniqueId());
        Hunt target = runner ? null : hunt;
        var inventory = player.getInventory();
        boolean carried = visit(inventory, target);
        visit(player.getEnderChest(), target);
        var view = player.getOpenInventory();
        var cursor = view.getCursor();
        if (marked(cursor)) {
            carried = true;
            if (apply(cursor, target)) view.setCursor(target == null ? null : cursor);
        }
        if (!runner) {
            Inventory top = view.getTopInventory();
            tasks.container(player, top, () -> {
                // Region work can outlive the view's hunt. Never overwrite a newer snapshot.
                if (current.get() == hunt) visit(top, hunt);
            });
        }
        if (!give || carried || target == null || !target.sameRun(current.get())) return;
        int slot = inventory.firstEmpty();
        if (slot < 0) {
            for (var nearby : player.getNearbyEntities(3, 3, 3)) {
                if (nearby instanceof org.bukkit.entity.Item item && tasks.ownsItem(item)
                        && player.getUniqueId().equals(item.getOwner()) && marked(item.getItemStack())) return;
            }
        }
        ItemStack compass = new ItemStack(Material.COMPASS);
        apply(compass, target);
        if (slot >= 0) {
            inventory.setItem(slot, compass);
        } else {
            var item = player.getWorld().dropItem(player.getLocation(), compass);
            item.setOwner(player.getUniqueId());
            item.setPickupDelay(0);
        }
    }

    private boolean visit(Inventory inventory, Hunt target) {
        boolean found = false;
        for (int slot = 0; slot < inventory.getSize(); slot++) {
            var stack = inventory.getItem(slot);
            if (!marked(stack)) continue;
            found = true;
            if (apply(stack, target)) inventory.setItem(slot, target == null ? null : stack);
        }
        return found;
    }

    boolean marked(ItemStack stack) {
        return stack != null && stack.getType() == Material.COMPASS && stack.hasItemMeta()
                && Byte.valueOf((byte) 1).equals(stack.getItemMeta().getPersistentDataContainer()
                .get(marker, PersistentDataType.BYTE));
    }

    boolean apply(ItemStack stack, Hunt target) {
        if (target == null) {
            stack.setAmount(0);
            return true;
        }
        var meta = (CompassMeta) stack.getItemMeta();
        var world = server.getWorld(target.world());
        var snapshot = stamp(target, world != null);
        if (snapshot.equals(meta.getPersistentDataContainer().get(stamp, PersistentDataType.STRING))) return false;
        meta.getPersistentDataContainer().set(stamp, PersistentDataType.STRING, snapshot);
        var location = world == null ? null : new Location(world, target.x(), target.y(), target.z());
        meta.getPersistentDataContainer().set(marker, PersistentDataType.BYTE, (byte) 1);
        meta.setLodestone(location);
        meta.setLodestoneTracked(false);
        meta.setDisplayName("§6Manhunt Compass");
        meta.setLore(List.of("§eRunner: " + target.name(), "§7Last known: " + target.dimension(),
                "§7X: " + target.x() + "  Y: " + target.y() + "  Z: " + target.z(),
                "§8Updates every 60 seconds"));
        return !meta.equals(stack.getItemMeta()) && stack.setItemMeta(meta);
    }
}
