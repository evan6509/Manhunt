package com.evanchubbuck.manhunt.server;

import io.papermc.paper.threadedregions.scheduler.*;
import java.util.List;
import java.util.function.Consumer;
import org.bukkit.*;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import static org.mockito.Mockito.*;

class FoliaTasksTest {
    private final Plugin plugin = mock(Plugin.class);
    private final Server server = mock(Server.class);
    private final Player player = mock(Player.class);
    private final Runnable action = mock(Runnable.class);
    private final FoliaTasks tasks = new FoliaTasks(plugin);

    FoliaTasksTest() {
        when(plugin.getServer()).thenReturn(server);
        when(plugin.isEnabled()).thenReturn(true);
        when(player.getUniqueId()).thenReturn(java.util.UUID.randomUUID());
    }

    @Test
    void onlyGlobalThreadTicksOrUpdatesRules() {
        var scheduler = mock(GlobalRegionScheduler.class);
        when(server.getGlobalRegionScheduler()).thenReturn(scheduler);
        tasks.clock(action);
        tasks.global(action);
        verifyNoInteractions(action);
        ArgumentCaptor<Consumer<ScheduledTask>> timer = ArgumentCaptor.captor();
        verify(scheduler).runAtFixedRate(eq(plugin), timer.capture(), eq(1L), eq(1L));
        verify(scheduler).execute(plugin, action);
        timer.getValue().accept(mock(ScheduledTask.class));
        when(server.isGlobalTickThread()).thenReturn(true);
        tasks.global(action);
        verify(action, times(2)).run();
        verify(server, never()).getScheduler();
    }

    @Test
    void rejectionRetirementAndDisconnectReleasePendingWorkExactlyOnce() {
        var scheduler = mock(EntityScheduler.class);
        when(player.getScheduler()).thenReturn(scheduler);
        Runnable retired = mock(Runnable.class);
        tasks.player(player, action, retired); // execute returns false
        verify(retired).run();
        when(scheduler.execute(eq(plugin), any(), any(), eq(1L))).thenReturn(true);
        tasks.player(player, action, retired);
        tasks.player(player, action, retired);
        tasks.player(player, action, retired);
        verify(player, never()).isOnline();
        ArgumentCaptor<Runnable> runs = ArgumentCaptor.captor();
        ArgumentCaptor<Runnable> callbacks = ArgumentCaptor.captor();
        verify(scheduler, times(4)).execute(eq(plugin), runs.capture(), callbacks.capture(), eq(1L));
        callbacks.getAllValues().get(1).run();
        runs.getAllValues().get(2).run(); // disconnected before the region tick
        verify(retired, times(3)).run();
        verifyNoInteractions(action);
        when(player.isOnline()).thenReturn(true);
        runs.getAllValues().get(3).run();
        verify(action).run();
        verifyNoMoreInteractions(retired);
    }

    @Test
    void remoteChestRequiresOwnershipAndAnOpenView() {
        var region = mock(RegionScheduler.class);
        when(server.getRegionScheduler()).thenReturn(region);
        var chest = mock(Inventory.class);
        var location = new Location(mock(World.class), -17, 62, 50);
        when(chest.getLocation()).thenReturn(location);
        tasks.container(player, chest, action);
        ArgumentCaptor<Runnable> queued = ArgumentCaptor.captor();
        verify(region).execute(eq(plugin), eq(location), queued.capture());
        queued.getValue().run();
        verify(chest, never()).getViewers();
        verify(chest, never()).getHolder(anyBoolean());
        when(server.isOwnedByCurrentRegion(location)).thenReturn(true);
        queued.getValue().run();
        verifyNoInteractions(action);
        when(chest.getViewers()).thenReturn(List.of(player));
        queued.getValue().run();
        verify(action).run();
        tasks.container(player, chest, action);
        verify(action, times(2)).run();
    }

    @Test
    void movingContainerFollowsHolderWithoutReadingItsPosition() {
        var holder = mock(Player.class);
        var inventory = mock(Inventory.class);
        var scheduler = mock(EntityScheduler.class);
        when(inventory.getHolder(false)).thenReturn(holder);
        when(holder.getScheduler()).thenReturn(scheduler);
        var event = mock(InventoryOpenEvent.class);
        when(event.getPlayer()).thenReturn(player);
        when(event.getInventory()).thenReturn(inventory);
        tasks.opened(event);
        tasks.container(player, inventory, action);
        verify(inventory, never()).getLocation();
        verifyNoInteractions(action);
        ArgumentCaptor<Runnable> queued = ArgumentCaptor.captor();
        verify(scheduler).execute(eq(plugin), queued.capture(), isNull(), eq(1L));
        when(server.isOwnedByCurrentRegion(holder)).thenReturn(true);
        when(inventory.getViewers()).thenReturn(List.of(player));
        queued.getValue().run();
        verify(action).run();
    }
}
