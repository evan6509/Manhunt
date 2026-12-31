package com.evanchubbuck.manhunt.server;

import java.util.List;
import java.util.UUID;
import org.bukkit.*;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.*;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class CompassTest {
    private final Server server = mock(Server.class);
    private final World world = mock(World.class);
    private final Player player = mock(Player.class);
    private final PlayerInventory inventory = mock(PlayerInventory.class);
    private final Inventory ender = mock(Inventory.class);
    private final Inventory chest = mock(Inventory.class);
    private final InventoryView view = mock(InventoryView.class);
    private final CompassMeta meta = mock(CompassMeta.class);
    private final PersistentDataContainer data = mock(PersistentDataContainer.class);
    private final Hunt hunt = new Hunt(UUID.randomUUID(), UUID.randomUUID(), "Alex",
            UUID.randomUUID(), "minecraft:the_end", -20, 50, 19);
    private final NamespacedKey key = new NamespacedKey("manhunt", "manhunt_compass");
    private Compasses compasses;

    @BeforeEach
    void setup() {
        Plugin plugin = mock(Plugin.class, call -> switch (call.getMethod().getName()) {
            case "namespace", "getName" -> "manhunt";
            default -> RETURNS_DEFAULTS.answer(call);
        });
        when(plugin.getServer()).thenReturn(server);
        when(server.getWorld(hunt.world())).thenReturn(world);
        when(player.getUniqueId()).thenReturn(UUID.randomUUID());
        when(player.getInventory()).thenReturn(inventory);
        when(inventory.getSize()).thenReturn(41);
        when(player.getEnderChest()).thenReturn(ender);
        when(ender.getSize()).thenReturn(1);
        when(player.getOpenInventory()).thenReturn(view);
        when(view.getTopInventory()).thenReturn(chest);
        when(chest.getSize()).thenReturn(1);
        when(meta.getPersistentDataContainer()).thenReturn(data);
        compasses = new Compasses(new Tasks(plugin), () -> hunt);
    }

    private ItemStack tracker() {
        ItemStack stack = mock(ItemStack.class);
        when(stack.getType()).thenReturn(Material.COMPASS);
        when(stack.hasItemMeta()).thenReturn(true);
        when(stack.getItemMeta()).thenReturn(meta);
        when(data.get(key, PersistentDataType.BYTE)).thenReturn((byte) 1);
        return stack;
    }

    @Test
    void ordinaryCompassesUntouchedAndCarriedTrackerPreventsDuplicates() {
        var compass = tracker();
        when(data.get(key, PersistentDataType.BYTE)).thenReturn(null);
        when(inventory.getItem(40)).thenReturn(compass);
        compasses.refresh(player, false);
        verify(meta, never()).setLodestone(any());
        verify(compass, never()).setItemMeta(any());
        when(data.get(key, PersistentDataType.BYTE)).thenReturn((byte) 1);
        compasses.refresh(player, true);
        when(inventory.getItem(40)).thenReturn(null);
        when(view.getCursor()).thenReturn(compass);
        compasses.refresh(player, true);
        verify(inventory, never()).firstEmpty();
        verify(meta, times(2)).setLodestone(new Location(world, -20, 50, 19));
        verify(meta, times(2)).setLodestoneTracked(false);
        verify(meta, times(2)).setLore(List.of("§eRunner: Alex", "§7Last known: minecraft:the_end",
                "§7X: -20  Y: 50  Z: 19", "§8Updates every 60 seconds"));
    }

    @Test
    void runnerRetiresPrivateCompassesButLeavesSharedChestAlone() {
        var compass = tracker();
        when(inventory.getItem(1)).thenReturn(compass);
        when(ender.getItem(0)).thenReturn(compass);
        when(chest.getItem(0)).thenReturn(compass);
        when(player.getUniqueId()).thenReturn(hunt.runner());
        compasses.refresh(player, true);
        verify(chest, never()).getItem(0);
        verify(compass, times(2)).setAmount(0);
        verify(inventory).setItem(1, null);
        verify(ender).setItem(0, null);
        verify(inventory, never()).firstEmpty();
    }

    @Test
    void fullHunterInventoryDropsAnOwnedTrackerWithoutOverwritingSlots() {
        var location = new Location(world, 3, 90, 8);
        var drop = mock(Item.class);
        when(player.getLocation()).thenReturn(location);
        when(player.getWorld()).thenReturn(world);
        when(world.dropItem(eq(location), any(ItemStack.class))).thenReturn(drop);
        when(inventory.firstEmpty()).thenReturn(-1);
        var original = mock(CompassMeta.class);
        try (var created = mockConstruction(ItemStack.class, (stack, context) -> {
            assertEquals(Material.COMPASS, context.arguments().getFirst());
            when(stack.getItemMeta()).thenReturn(meta, original);
            when(stack.setItemMeta(meta)).thenReturn(true);
        })) {
            compasses.refresh(player, true);
            var owner = player.getUniqueId();
            when(drop.getOwner()).thenReturn(owner);
            var outstanding = tracker();
            when(drop.getItemStack()).thenReturn(outstanding);
            when(player.getNearbyEntities(3, 3, 3)).thenReturn(List.of(drop));
            compasses.refresh(player, true);
            assertEquals(1, created.constructed().size());
            verify(data).set(key, PersistentDataType.BYTE, (byte) 1);
            verify(created.constructed().getFirst()).setItemMeta(meta);
            verify(world).dropItem(location, created.constructed().getFirst());
        }
        verify(drop).setOwner(player.getUniqueId());
        verify(drop).setPickupDelay(0);
        verify(inventory, never()).setItem(anyInt(), any());
    }
}
