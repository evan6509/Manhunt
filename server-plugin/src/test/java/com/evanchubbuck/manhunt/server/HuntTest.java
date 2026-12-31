package com.evanchubbuck.manhunt.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import org.bukkit.*;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.*;
import org.bukkit.event.entity.*;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.CompassMeta;
import org.bukkit.persistence.*;
import org.bukkit.plugin.Plugin;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class HuntTest {
    @TempDir Path directory;
    Plugin plugin;
    Server server;
    Player runner;
    UUID id;
    World overworld;
    AtomicBoolean locator;
    HuntStore store;
    HuntService service;
    HuntEvents events;

    @BeforeEach
    void setup() throws IOException {
        plugin = mock(Plugin.class, invocation -> switch (invocation.getMethod().getName()) {
            case "getName", "namespace" -> "manhunt";
            case "getLogger" -> Logger.getAnonymousLogger();
            default -> RETURNS_DEFAULTS.answer(invocation);
        });
        server = mock(Server.class);
        when(plugin.getServer()).thenReturn(server);
        locator = new AtomicBoolean(true);
        overworld = world("overworld", locator);
        when(server.getWorlds()).thenReturn(List.of(overworld));
        runner = mock(Player.class);
        id = UUID.randomUUID();
        when(runner.getName()).thenReturn("Alex");
        when(runner.getUniqueId()).thenReturn(id);
        when(runner.isOnline()).thenReturn(true);
        when(runner.getLocation()).thenReturn(new Location(overworld, -0.25, 72, 13));
        when(server.getPlayerExact("Alex")).thenReturn(runner);
        when(server.getPlayer(id)).thenReturn(runner);
        store = new HuntStore(directory.resolve("hunt.properties"));
        reload();
    }

    private void reload() throws IOException {
        var tasks = Tasks.create(plugin);
        service = new HuntService(tasks, store, null);
        events = new HuntEvents(tasks, service);
        service.reconcileRules();
    }

    private World world(String name, AtomicBoolean value) {
        World world = mock(World.class);
        when(world.getUID()).thenReturn(UUID.randomUUID());
        when(world.getKey()).thenReturn(NamespacedKey.minecraft(name));
        when(world.getGameRuleValue((GameRule<Boolean>) null)).thenAnswer(i -> value.get());
        when(world.setGameRule(isNull(), anyBoolean())).thenAnswer(i -> {
            value.set(i.getArgument(1));
            return true;
        });
        return world;
    }

    private void start() {
        service.start("Alex", message -> assertEquals("Manhunt started.", message));
        assertNotNull(service.current());
        assertFalse(locator.get());
    }

    private void advance(int ticks) {
        for (int tick = 0; tick < ticks; tick++) service.tick();
    }

    @Test
    void snapshotCadenceOfflineDimensionAndRestart() throws IOException {
        start();
        Hunt first = service.current();
        assertEquals(-1, first.x());
        var netherLocator = new AtomicBoolean(false);
        World nether = world("the_nether", netherLocator);
        when(server.getWorlds()).thenReturn(List.of(overworld, nether));
        when(runner.getLocation()).thenReturn(new Location(nether, 90, 55, -1.1));
        locator.set(true);
        advance(1199);
        assertFalse(locator.get());
        assertEquals(first, service.current());
        assertTrue(service.status().contains("1 second"));
        advance(1);
        Hunt updated = service.current();
        assertEquals(nether.getUID(), updated.world());
        assertEquals("minecraft:the_nether", updated.dimension());
        assertEquals(-2, updated.z());
        assertTrue(first.sameRun(updated));
        advance(57);
        reload();
        assertEquals(updated, service.current());
        assertTrue(service.status().contains("60 seconds"));
        when(server.getPlayer(id)).thenReturn(null);
        advance(1200);
        assertTrue(service.status().contains("offline"));
        assertEquals(updated, service.current());
        when(server.getPlayer(id)).thenReturn(runner);
        when(runner.isDead()).thenReturn(true);
        when(runner.getLocation()).thenReturn(new Location(overworld, 56, 80, 88));
        advance(1200);
        assertEquals(updated, service.current());
        when(runner.isDead()).thenReturn(false);
        advance(1200);
        assertEquals(56, service.current().x());
        when(server.getWorlds()).thenReturn(List.of(nether));
        service.stop(ignored -> {});
        assertFalse(netherLocator.get());
        assertFalse(locator.get());
        when(server.getWorlds()).thenReturn(List.of(overworld, nether));
        reload();
        assertTrue(locator.get());
        assertNull(service.current());
        assertTrue(store.load().previous().isEmpty());
    }

    @Test
    void commandPermissionsAndDeaths() {
        var sender = mock(CommandSender.class);
        var args = new String[]{"start", "Alex"};
        events.onCommand(sender, null, "", args);
        assertNull(service.current());
        assertEquals(List.of(), events.onTabComplete(sender, null, "", new String[]{""}));
        when(sender.hasPermission("manhunt.manage")).thenReturn(true);
        events.onCommand(sender, null, "", args);
        Hunt first = service.current();
        assertNotNull(first);
        events.onCommand(sender, null, "", args);
        assertEquals(first, service.current());
        service.compass(runner);
        verify(runner).sendMessage("The runner cannot request a hunting compass.");
        var event = mock(EntityDeathEvent.class);
        Player hunter = mock(Player.class);
        when(event.getEntity()).thenReturn(hunter);
        events.death(event);
        assertEquals(first, service.current());
        when(event.getEntity()).thenReturn(runner);
        events.death(event);
        assertNull(service.current());
        assertTrue(locator.get());
        start();
        service.victory(first);
        assertNotNull(service.current());
    }

    @Test
    void dragonCreditAndDelayedDeathAreRunSpecific() throws IOException {
        start();
        var dragon = mock(EnderDragon.class);
        var data = mock(PersistentDataContainer.class);
        when(dragon.getPersistentDataContainer()).thenReturn(data);
        var phase = mock(EnderDragonChangePhaseEvent.class);
        when(phase.getEntity()).thenReturn(dragon);
        when(phase.getNewPhase()).thenReturn(EnderDragon.Phase.DYING);
        var death = mock(EntityDeathEvent.class);
        when(death.getEntity()).thenReturn(dragon);
        var key = new NamespacedKey(plugin, "dragon_defeat");
        var old = service.current().run().toString();
        when(dragon.getKiller()).thenReturn(mock(Player.class));
        events.phase(phase);
        verify(data).set(key, PersistentDataType.STRING, old);
        assertNotNull(service.current());
        service.stop(ignored -> {});
        start();
        reload();
        when(data.get(key, PersistentDataType.STRING)).thenReturn(old);
        when(dragon.getKiller()).thenReturn(runner);
        events.death(death);
        assertNotNull(service.current());
        events.phase(phase); // reloading the same dragon cannot associate it with this hunt
        assertNotNull(service.current());
        when(data.get(key, PersistentDataType.STRING)).thenReturn(null);
        events.phase(phase);
        assertNull(service.current());
        start();
        when(data.get(key, PersistentDataType.STRING)).thenReturn(null);
        when(dragon.getPhase()).thenReturn(EnderDragon.Phase.DYING);
        events.death(death);
        assertNotNull(service.current());
        when(dragon.getPhase()).thenReturn(EnderDragon.Phase.LAND_ON_PORTAL);
        events.death(death);
        assertNull(service.current());
    }

    @Test
    void delayedStartCanRetireOrBeCancelledAndOldSamplesCannotResurrectAHunt() throws IOException {
        class Delayed extends Tasks {
            Runnable queued;
            Runnable retired;

            Delayed(Plugin owner) { super(owner); }

            @Override
            void player(Player player, Runnable task, Runnable rejected) {
                queued = task;
                retired = rejected;
            }
        }
        Delayed delayed = new Delayed(plugin);
        service = new HuntService(delayed, store, null);
        service.start("Alex", message -> assertTrue(message.contains("online")));
        delayed.retired.run();
        assertNull(service.current());
        service.start("Alex", message -> fail("Cancelled start committed"));
        service.stop(ignored -> {});
        delayed.queued.run();
        assertNull(service.current());
        service.start("Alex", ignored -> {});
        delayed.queued.run();
        assertNotNull(service.current());
        advance(1200);
        var oldSample = delayed.queued;
        service.stop(ignored -> {});
        oldSample.run();
        assertNull(service.current());
        assertNull(store.load().hunt());
        assertTrue(locator.get());
    }

    @Test
    void joinRespawnAndDimensionChangesReuseTheStoredSnapshot() {
        start();
        Hunt first = service.current();
        when(runner.getLocation()).thenReturn(new Location(overworld, 400, 64, 12));
        Player hunter = mock(Player.class);
        var inventory = mock(PlayerInventory.class);
        var view = mock(InventoryView.class);
        var chest = mock(Inventory.class);
        var compass = mock(ItemStack.class);
        var meta = mock(CompassMeta.class);
        var data = mock(PersistentDataContainer.class);
        when(hunter.getInventory()).thenReturn(inventory);
        when(hunter.getEnderChest()).thenReturn(chest);
        when(hunter.getOpenInventory()).thenReturn(view);
        when(view.getTopInventory()).thenReturn(chest);
        when(view.getCursor()).thenReturn(compass);
        when(compass.getType()).thenReturn(Material.COMPASS);
        when(compass.hasItemMeta()).thenReturn(true);
        when(compass.getItemMeta()).thenReturn(meta);
        when(meta.getPersistentDataContainer()).thenReturn(data);
        when(data.get(any(), eq(PersistentDataType.BYTE))).thenReturn((byte) 1);
        when(server.getWorld(first.world())).thenReturn(overworld);
        var joined = mock(PlayerJoinEvent.class);
        when(joined.getPlayer()).thenReturn(hunter);
        var respawned = mock(PlayerRespawnEvent.class);
        when(respawned.getPlayer()).thenReturn(hunter);
        var changed = mock(PlayerChangedWorldEvent.class);
        when(changed.getPlayer()).thenReturn(hunter);
        var immediate = new Tasks(plugin) {
            @Override void nextTick(Player player, Runnable task) { task.run(); }
        };
        events = new HuntEvents(immediate, service);
        events.joined(joined);
        events.respawned(respawned);
        events.changed(changed);
        verify(meta, times(3)).setLodestone(new Location(overworld, -1, 72, 13));
        verify(hunter, times(2)).sendMessage(startsWith("You are a hunter"));
        verify(inventory, never()).firstEmpty();
        assertEquals(first, service.current());
    }

    @Test
    void trackersCannotPayForRecipesOrTrades() {
        var tracker = mock(ItemStack.class);
        var meta = mock(CompassMeta.class);
        var data = mock(PersistentDataContainer.class);
        when(tracker.getType()).thenReturn(Material.COMPASS);
        when(tracker.hasItemMeta()).thenReturn(true);
        when(tracker.getItemMeta()).thenReturn(meta);
        when(meta.getPersistentDataContainer()).thenReturn(data);
        when(data.get(any(), eq(PersistentDataType.BYTE))).thenReturn((byte) 1);
        var craft = mock(org.bukkit.event.inventory.PrepareItemCraftEvent.class);
        var grid = mock(CraftingInventory.class);
        when(craft.getInventory()).thenReturn(grid);
        when(grid.getMatrix()).thenReturn(new ItemStack[]{null, tracker});
        events.prepare(craft);
        verify(grid).setResult(null);
        var trade = mock(org.bukkit.event.inventory.InventoryClickEvent.class);
        var merchant = mock(MerchantInventory.class);
        when(trade.getInventory()).thenReturn(merchant);
        when(trade.getRawSlot()).thenReturn(2);
        when(merchant.getItem(1)).thenReturn(tracker);
        events.trade(trade);
        verify(trade).setCancelled(true);
    }

    @Test
    void legacyReceiptSuppressesOnlyItsOwnRun() throws IOException {
        start();
        Files.writeString(directory.resolve("hunt.properties.finished"), service.current().run().toString());
        reload();
        assertNull(service.current());
        assertTrue(locator.get());
        start();
        var next = service.current();
        reload();
        assertEquals(next, service.current());
    }

    @Test
    void failedCompletionBlocksNewRunAndShutdownRetries() throws IOException {
        start();
        Path backup = directory.resolve("active");
        Files.move(store.file(), backup);
        Files.createDirectory(store.file());
        service.stop(reply -> assertTrue(reply.contains("pending")));
        service.start("Alex", reply -> assertTrue(reply.contains("pending")));
        Files.delete(store.file());
        Files.move(backup, store.file());
        assertNull(store.load().hunt(), "terminal record overrides old active file");
        service.shutdown();
        assertTrue(Files.readString(store.file()).contains("active=false"));
        reload();
        assertTrue(locator.get());
    }

    @Test
    void enforceDurableRulesDuringSnapshotOutage() throws IOException {
        start();
        Files.delete(store.file());
        Files.createDirectory(store.file());
        when(runner.getLocation()).thenReturn(new Location(overworld, 55, 63, 8));
        advance(1200);
        locator.set(true);
        advance(1);
        assertFalse(locator.get());
    }

    @Test
    void restoredRuleSurvivesReloadFromLastActiveWorldSave() throws IOException {
        var data = mock(PersistentDataContainer.class);
        when(overworld.getPersistentDataContainer()).thenReturn(data);
        start();
        var marker = new NamespacedKey(plugin, "locator_original");
        verify(data).set(marker, PersistentDataType.BYTE, (byte) 1);
        service.stop(ignored -> {});
        verify(data).remove(marker);
        assertTrue(store.load().previous().isEmpty());
        locator.set(false);
        when(data.get(marker, PersistentDataType.BYTE)).thenReturn((byte) 1);
        reload();
        assertTrue(locator.get());
    }

    @Test
    void failedStopCannotBeAcknowledgedOrReplacedAndRetriesAfterStorageRecovers() throws IOException {
        start();
        var original = service.current();
        var previous = Files.move(store.file(), directory.resolve("previous"));
        Files.createDirectory(store.file());
        service.stop(message -> assertTrue(message.contains("Retrying")));
        assertEquals(original, service.current());
        assertFalse(locator.get());
        service.start("Alex", message -> assertTrue(message.contains("already running")));
        advance(20);
        Files.delete(store.file());
        Files.move(previous, store.file());
        // Even before the next retry, recovery sees the durable receipt for this run.
        assertNull(store.load().hunt());
        advance(20);
        assertNull(service.current());
        assertTrue(locator.get());
        reload();
        assertNull(service.current());
        start();
        var next = service.current();
        reload();
        assertEquals(next, service.current(), "An earlier completion cannot cancel a different run");
    }

    @Test
    void failedWinRetainsThePendingResultWhenAllWritesAreUnavailable() throws IOException {
        store = new HuntStore(directory.resolve("volume/hunt.properties"));
        reload();
        start();
        Path volume = store.file().getParent();
        Path detached = Files.move(volume, directory.resolve("detached"));
        Files.createFile(volume);
        service.death(runner);
        assertTrue(service.status().contains("Retrying"));
        assertFalse(locator.get());
        Files.delete(volume);
        Files.move(detached, volume);
        advance(20);
        reload();
        assertNull(service.current());
        assertTrue(locator.get());
    }

    @Test
    void malformedStoreIsNeverSilentlyOverwritten() throws IOException {
        Files.writeString(store.file(), "active=true\nrun=broken");
        assertThrows(IOException.class, store::load);
        assertEquals("active=true\nrun=broken", Files.readString(store.file()));
    }
}
