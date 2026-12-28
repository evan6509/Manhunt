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
    private final Supplier<Hunt> current;

    Compasses(Tasks tasks, Supplier<Hunt> current) {
        this.tasks = tasks;
        server = tasks.plugin.getServer();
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
            if (apply(cursor, target)) view.setCursor(cursor);
        }
        if (!runner) {
            Inventory top = view.getTopInventory();
            tasks.container(player, top, () -> {
                // Region work can outlive the view's hunt. Never overwrite a newer snapshot.
                if (current.get() == hunt) visit(top, hunt);
            });
        }
        if (!give || carried || target == null || !target.sameRun(current.get())) return;
        ItemStack compass = new ItemStack(Material.COMPASS);
        apply(compass, target);
        int slot = inventory.firstEmpty();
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
            if (apply(stack, target)) inventory.setItem(slot, stack);
        }
        return found;
    }

    boolean marked(ItemStack stack) {
        return stack != null && stack.getType() == Material.COMPASS && stack.hasItemMeta()
                && Byte.valueOf((byte) 1).equals(stack.getItemMeta().getPersistentDataContainer()
                .get(marker, PersistentDataType.BYTE));
    }

    boolean apply(ItemStack stack, Hunt target) {
        var meta = (CompassMeta) stack.getItemMeta();
        if (target == null) {
            meta.getPersistentDataContainer().remove(marker);
            meta.setDisplayName(null);
            meta.setLore(null);
            // Strip the compass-specific component completely. On Paper setLodestone(null)
            // alone leaves an empty lodestone tracker and a spinning, enchanted compass.
            var common = server.getItemFactory().asMetaFor(meta, Material.STONE);
            return stack.setItemMeta(server.getItemFactory().asMetaFor(common, Material.COMPASS));
        }

        var world = server.getWorld(target.world());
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
