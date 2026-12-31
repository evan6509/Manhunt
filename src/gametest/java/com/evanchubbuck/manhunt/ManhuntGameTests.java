package com.evanchubbuck.manhunt;

import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.serialization.JsonOps;
import com.mojang.authlib.GameProfile;
import io.netty.channel.embedded.EmbeddedChannel;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import com.evanchubbuck.manhunt.network.NetworkFiles;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.core.BlockPos;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.NbtOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.storage.LevelResource;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.nio.file.Path;
import java.nio.file.Files;
import java.io.IOException;

public final class ManhuntGameTests {
    @GameTest
    public void startCommandGivesEveryOtherPlayerSnapshot(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var first = f.player();
            var second = f.player();
            runner.snapTo(100, 70, -200);
            helper.assertTrue(f.command(runner, "manhunt start " + runner.getGameProfile().name(), true) == 1,
                    "Start command accepts an online player name");
            helper.assertTrue(!hasCompass(runner), "Runner receives no tracking compass");
            helper.assertTrue(hasCompass(first) && hasCompass(second), "Both other players are hunters");
            var target = GlobalPos.of(runner.level().dimension(), new BlockPos(100, 70, -200));
            helper.assertValueEqual(targetOf(compass(first)), target, "Immediate snapshot is exact");
            helper.assertValueEqual(targetOf(compass(second)), target, "Every hunter gets same snapshot");
            helper.assertFalse(compass(first).get(DataComponents.LODESTONE_TRACKER).tracked(),
                    "Vanilla must not require a lodestone block");
        }
        helper.succeed();
    }

    @GameTest
    public void locationChangesOnlyAtMinuteBoundary(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            GlobalPos original = targetOf(compass(hunter));
            runner.snapTo(123, 80, 456);
            for (int i = 0; i < ManhuntState.UPDATE_INTERVAL_TICKS - 1; i++) ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)), original, "No live movement leaks before 1,200 ticks");
            ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)),
                    GlobalPos.of(runner.level().dimension(), new BlockPos(123, 80, 456)), "Minute boundary updates position");
            runner.snapTo(-50, 65, 12);
            for (int i = 0; i < ManhuntState.UPDATE_INTERVAL_TICKS - 1; i++) ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)).pos(), new BlockPos(123, 80, 456),
                    "Second interval also waits a full minute");
            ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)).pos(), new BlockPos(-50, 65, 12), "Second snapshot updates");
        }
        helper.succeed();
    }

    @GameTest
    public void replacementAndLateJoinUseStoredLocation(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            GlobalPos original = targetOf(compass(hunter));
            runner.snapTo(900, 75, 900);
            hunter.getInventory().clearContent();
            helper.assertTrue(f.command(hunter, "manhunt compass", false) == 1, "Non-operator hunter gets replacement");
            helper.assertValueEqual(targetOf(compass(hunter)), original, "Replacement never samples live position");
            f.command(hunter, "manhunt compass", false);
            helper.assertValueEqual(compassCount(hunter), 1, "Repeated command reuses the carried compass");
            for (int i = 0; i < 3; i++) {
                hunter.getInventory().clearContent();
                helper.assertValueEqual(f.command(hunter, "manhunt compass", false), 1,
                        "Lost compasses can be replaced immediately without a cooldown");
                helper.assertValueEqual(targetOf(compass(hunter)), original, "Repeated replacements use the stored snapshot");
            }
            var newcomer = f.player(); // Actual Fabric connection join event provisions this player.
            helper.assertTrue(hasCompass(newcomer), "Late join automatically receives a compass");
            helper.assertValueEqual(targetOf(compass(newcomer)), original, "Late join sees only last snapshot");
            ManhuntService.tick(f.server);
            helper.assertValueEqual(f.state.ticksUntilUpdate(), ManhuntState.UPDATE_INTERVAL_TICKS - 1,
                    "Join and replacement do not reset the timer");
        }
        helper.succeed();
    }

    @GameTest
    public void offlineRunnerKeepsLastKnownLocation(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            GlobalPos original = targetOf(compass(hunter));
            f.server.getPlayerList().remove(runner);
            runner.snapTo(500, 90, 500);
            for (int i = 0; i < ManhuntState.UPDATE_INTERVAL_TICKS; i++) ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)), original, "Disconnect preserves snapshot");
            helper.assertTrue(f.state.hunt().isPresent(), "Disconnect does not end the hunt");
        }
        helper.succeed();
    }

    @GameTest
    public void respawnEventRestoresHuntersCompass(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            GlobalPos original = targetOf(compass(hunter));
            hunter.getInventory().clearContent();
            runner.snapTo(400, 80, 400);
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
            helper.assertTrue(hasCompass(hunter), "Respawn callback restores compass");
            helper.assertValueEqual(targetOf(compass(hunter)), original, "Respawn retains previous snapshot");
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(runner, runner, false);
            helper.assertFalse(hasCompass(runner), "Runner respawn does not receive a compass");
        }
        helper.succeed();
    }

    @GameTest
    public void stopPreservesOrdinaryCompassAndItems(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ItemStack ordinary = new ItemStack(Items.COMPASS);
            hunter.getInventory().setItem(5, ordinary);
            hunter.getInventory().setItem(6, new ItemStack(Items.DIAMOND, 7));
            ManhuntService.start(f.server, runner);
            ItemStack tracker = compass(hunter);
            hunter.getEnderChestInventory().setItem(0, tracker.copy());
            hunter.containerMenu.setCarried(tracker.copy());
            f.command(runner, "manhunt stop", true);
            helper.assertTrue(f.state.hunt().isEmpty(), "Stop ends hunt");
            helper.assertTrue(tracker.isEmpty(), "Issued tracker cannot become a resource");
            helper.assertTrue(!TrackingCompass.isTracking(tracker), "Tracking marker retired");
            helper.assertTrue(tracker.get(DataComponents.LODESTONE_TRACKER) == null, "Retired item has no target");
            helper.assertTrue(!TrackingCompass.isTracking(hunter.getEnderChestInventory().getItem(0)), "Ender chest retired");
            helper.assertTrue(!TrackingCompass.isTracking(hunter.containerMenu.getCarried()), "Cursor compass retired");
            helper.assertTrue(ordinary.get(DataComponents.CUSTOM_DATA) == null && ordinary.get(DataComponents.CUSTOM_NAME) == null,
                    "Ordinary compass never modified");
            helper.assertValueEqual(hunter.getInventory().getItem(6).getCount(), 7, "Existing diamonds preserved");
        }
        helper.succeed();
    }

    @GameTest
    public void permissionsAndInvalidStartsAreRejected(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            f.expectFailure(hunter, "manhunt start @s", false);
            helper.assertTrue(f.state.hunt().isEmpty(), "Non-operator cannot start hunt");
            f.expectFailure(runner, "manhunt start ThisPlayerIsNotOnline", true);
            helper.assertTrue(f.state.hunt().isEmpty(), "Unknown player does not start hunt");
            f.command(runner, "manhunt start @s", true);
            var original = f.state.hunt().orElseThrow();
            f.expectFailure(hunter, "manhunt start @s", true);
            helper.assertValueEqual(f.state.hunt().orElseThrow(), original, "Active hunt is not silently overwritten");
            f.expectFailure(hunter, "manhunt stop", false);
            f.expectFailure(runner, "manhunt compass", false);
            helper.assertTrue(!hasCompass(runner), "Runner cannot request tracking compass");
            helper.assertTrue(f.command(hunter, "manhunt status", false) == 1, "Everyone can view status");
        }
        helper.succeed();
    }

    @GameTest
    public void netherSnapshotHasDimensionAndCoordinates(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            var original = targetOf(compass(hunter));
            var nether = f.server.getLevel(Level.NETHER);
            helper.assertTrue(nether != null, "Nether exists");
            runner.setServerLevel(nether);
            runner.snapTo(30, 64, -40);
            for (int i = 0; i < ManhuntState.UPDATE_INTERVAL_TICKS - 1; i++) ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)), original, "Portal travel does not reveal position early");
            ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(compass(hunter)), GlobalPos.of(Level.NETHER, new BlockPos(30, 64, -40)),
                    "Snapshot follows runner's new dimension");
            var lore = compass(hunter).getOrDefault(DataComponents.LORE, ItemLore.EMPTY).lines().stream()
                    .map(component -> component.getString()).toList();
            helper.assertTrue(lore.stream().anyMatch(line -> line.contains("minecraft:the_nether")), "Tooltip identifies dimension");
            helper.assertTrue(lore.stream().anyMatch(line -> line.contains("X: 30") && line.contains("Z: -40")), "Tooltip identifies coordinates");
            runner.setServerLevel(helper.getLevel());
        }
        helper.succeed();
    }

    @GameTest
    public void savedStateRoundTripRetainsRunnerAndSnapshot(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            var savedHunt = f.state.hunt();
            for (int i = 0; i < 45; i++) ManhuntService.tick(f.server);
            var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
            var loaded = ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
            helper.assertValueEqual(loaded.hunt(), savedHunt, "Save/load retains UUID, name, dimension, and coordinates");
            helper.assertTrue(loaded.isRunner(runner) && !loaded.isRunner(hunter), "Restored UUID identifies runner");
            helper.assertValueEqual(loaded.ticksUntilUpdate(), ManhuntState.UPDATE_INTERVAL_TICKS, "Loaded timer starts a new minute");
            loaded.stop(f.server);
            encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, loaded).getOrThrow();
            helper.assertTrue(ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow().hunt().isEmpty(),
                    "Stopped state also survives save/load");
        }
        helper.succeed();
    }

    @GameTest
    public void startImmediatelyDisablesLocatorBarAndStopRestoresIt(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            f.command(runner, "manhunt start @s", true);
            helper.assertFalse(f.server.getGameRules().get(GameRules.LOCATOR_BAR),
                    "Start command immediately disables the locator bar before any further ticks");
            for (var level : f.server.getAllLevels()) {
                helper.assertFalse(level.getGameRules().get(GameRules.LOCATOR_BAR), "Locator bar is off in every dimension");
            }
            helper.assertFalse(ManhuntService.start(f.server, hunter), "A second start is rejected");
            ManhuntService.onServerStarted(f.server);
            ManhuntService.tick(f.server);
            f.command(runner, "manhunt stop", true);
            helper.assertTrue(f.server.getGameRules().get(GameRules.LOCATOR_BAR),
                    "Stop restores the original true setting even after another start attempt or startup hook");
        }
        helper.succeed();
    }

    @GameTest
    public void alreadyDisabledLocatorBarStaysDisabledAfterStop(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, false, f.server);
            ManhuntService.start(f.server, runner);
            ManhuntService.stop(f.server);
            helper.assertFalse(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Stop preserves a pre-existing disabled locator bar");
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            ManhuntService.onServerStarted(f.server);
            ManhuntService.tick(f.server);
            helper.assertTrue(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "No active hunt leaves the locator-bar setting alone");
        }
        helper.succeed();
    }

    @GameTest
    public void savedHuntRetainsPreviousLocatorBarSetting(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            for (boolean previous : new boolean[]{true, false}) {
                f.server.getGameRules().set(GameRules.LOCATOR_BAR, previous, f.server);
                ManhuntService.start(f.server, runner);
                var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
                var loaded = ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
                loaded.disableLocatorBar(f.server);
                helper.assertFalse(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Loaded hunt keeps the locator bar disabled");
                loaded.stop(f.server);
                helper.assertValueEqual(f.server.getGameRules().get(GameRules.LOCATOR_BAR), previous,
                        "Loaded hunt restores its saved original setting");
                ManhuntService.stop(f.server);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void legacySavedHuntCapturesLocatorBarBeforeDisabling(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
            encoded.getAsJsonObject().remove("locator_bar_before_hunt");
            var loaded = ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            loaded.disableLocatorBar(f.server);
            helper.assertFalse(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "A saved hunt from the older mod disables the locator bar");
            loaded.stop(f.server);
            helper.assertTrue(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Legacy hunt captures and restores the original setting");
        }
        helper.succeed();
    }

    @GameTest
    public void locatorBarRemainsOffThroughoutAnActiveHunt(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            ManhuntService.start(f.server, runner);
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            ManhuntService.tick(f.server);
            helper.assertFalse(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Tick restores the hunt's disabled locator bar");
            ManhuntService.stop(f.server);
            helper.assertTrue(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Original setting is restored after enforcing the hunt setting");
        }
        helper.succeed();
    }

    @GameTest
    public void fullInventoryDropsCompassWithoutReplacingItems(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            var pos = helper.absolutePos(new BlockPos(1, 2, 1));
            hunter.snapTo(pos.getX() + 0.5, pos.getY(), pos.getZ() + 0.5);
            hunter.getInventory().clearContent();
            for (int slot = 0; slot < 36; slot++) hunter.getInventory().setItem(slot, new ItemStack(Items.STONE, 64));
            f.command(hunter, "manhunt compass", false);
            f.command(hunter, "manhunt compass", false);
            for (int slot = 0; slot < 36; slot++) {
                helper.assertTrue(hunter.getInventory().getItem(slot).is(Items.STONE)
                        && hunter.getInventory().getItem(slot).getCount() == 64, "Inventory slot " + slot + " preserved");
            }
            var drops = hunter.level().getEntitiesOfClass(ItemEntity.class, hunter.getBoundingBox().inflate(3),
                    entity -> TrackingCompass.isTracking(entity.getItem()));
            helper.assertTrue(drops.size() == 1, "Full inventory produces exactly one dropped tracking compass");
            drops.forEach(ItemEntity::discard);
        }
        helper.succeed();
    }

    @GameTest
    public void offhandCompassIsUpdatedAndReused(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            ItemStack tracker = compass(hunter).copy();
            hunter.getInventory().clearContent();
            hunter.setItemInHand(net.minecraft.world.InteractionHand.OFF_HAND, tracker);
            f.command(hunter, "manhunt compass", false);
            helper.assertValueEqual(compassCount(hunter), 1, "Offhand tracker prevents duplicate replacement");
            runner.snapTo(10, 70, 20);
            for (int i = 0; i < ManhuntState.UPDATE_INTERVAL_TICKS; i++) ManhuntService.tick(f.server);
            helper.assertValueEqual(targetOf(hunter.getOffhandItem()).pos(), new BlockPos(10, 70, 20), "Offhand updates");
        }
        helper.succeed();
    }

    static final class Fixture implements AutoCloseable {
        final GameTestHelper helper;
        final MinecraftServer server;
        final ManhuntState state;
        final ManhuntState originalState;
        final boolean originalLocatorBar;
        final ManhuntNetwork.Config originalNetwork;
        final byte[] originalNetworkCheckpoint;
        final List<ServerPlayer> players = new ArrayList<>();
        final List<EmbeddedChannel> channels = new ArrayList<>();
        final boolean realPlayers;
        final Object originalMessenger;

        Fixture(GameTestHelper helper) {
            this(helper, false);
        }

        Fixture(GameTestHelper helper, boolean realPlayers) {
            this.realPlayers = realPlayers;
            this.helper = helper;
            server = helper.getLevel().getServer();
            state = ManhuntState.get(server);
            originalState = ManhuntState.CODEC.parse(JsonOps.INSTANCE,
                    ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow()).getOrThrow();
            originalNetwork = ManhuntNetwork.config(server);
            originalMessenger = LinkedHardcoreCompat.installed() && LinkedHardcoreCompat.active()
                    ? ManhuntLinkedHardcoreGameTests.installGeneration(server) : null;
            try {
                Path checkpoint = ManhuntNetwork.checkpointFile(server);
                originalNetworkCheckpoint = Files.exists(checkpoint) ? Files.readAllBytes(checkpoint) : null;
                Files.deleteIfExists(checkpoint);
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            ManhuntService.stop(server);
            originalLocatorBar = server.getGameRules().get(GameRules.LOCATOR_BAR);
        }

        ServerPlayer player() {
            if (realPlayers) {
                var profile = new GameProfile(UUID.randomUUID(), "hunter" + players.size());
                var player = new ServerPlayer(server, helper.getLevel(), profile, ClientInformation.createDefault());
                var connection = new Connection(PacketFlow.SERVERBOUND);
                channels.add(new EmbeddedChannel(connection));
                server.getPlayerList().placeNewPlayer(connection, player, CommonListenerCookie.createInitial(profile, false));
                players.add(player);
                player.setGameMode(net.minecraft.world.level.GameType.SURVIVAL);
                player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
                ManhuntService.onPlayerReady(player);
                return player;
            }
            var player = helper.makeMockServerPlayerInLevel();
            players.add(player);
            return player;
        }

        ServerPlayer respawn(ServerPlayer player) {
            var replacement = server.getPlayerList().respawn(player, false,
                    net.minecraft.world.entity.Entity.RemovalReason.KILLED);
            players.add(replacement);
            return replacement;
        }

        int deathFrames() throws ReflectiveOperationException {
            return deathReportFrames().size();
        }

        List<byte[]> deathReportFrames() throws ReflectiveOperationException {
            return linkedFrames().stream().filter(frame -> frame[0] == 1 || frame[0] == 9).toList();
        }

        List<byte[]> linkedFrames() throws ReflectiveOperationException {
            List<byte[]> frames = new ArrayList<>();
            for (var channel : channels) {
                Object packet;
                while ((packet = channel.readOutbound()) != null) {
                    if (packet instanceof ClientboundCustomPayloadPacket custom
                            && custom.payload().type().id().toString().equals("linkedhardcore:main")) {
                        byte[] frame = (byte[]) custom.payload().getClass().getMethod("data").invoke(custom.payload());
                        if (frame.length > 0) frames.add(frame);
                    }
                }
            }
            return frames;
        }

        int command(ServerPlayer player, String command, boolean operator) throws CommandSyntaxException {
            var source = player.createCommandSourceStack().withPermission(
                    operator ? LevelBasedPermissionSet.GAMEMASTER : PermissionSet.NO_PERMISSIONS);
            return server.getCommands().getDispatcher().execute(command, source);
        }

        void expectFailure(ServerPlayer player, String command, boolean operator) throws Exception {
            try {
                command(player, command, operator);
                throw helper.assertionException("Command unexpectedly succeeded: " + command);
            } catch (CommandSyntaxException expected) {
                // Brigadier rejected the action before its game state could change.
            }
        }

        @Override
        public void close() {
            if (originalMessenger != null) ManhuntLinkedHardcoreGameTests.restoreMessenger(originalMessenger);
            ManhuntService.stop(server);
            state.stop(server);
            state.restoreNetworkCheckpoint(originalState);
            LinkedHardcoreCompat.onServerStopped(server);
            ManhuntNetwork.onServerStopped(server);
            try {
                if (originalNetworkCheckpoint == null) Files.deleteIfExists(ManhuntNetwork.checkpointFile(server));
                else Files.write(ManhuntNetwork.checkpointFile(server), originalNetworkCheckpoint);
            } catch (IOException error) {
                throw new IllegalStateException(error);
            }
            ManhuntNetwork.configure(server, originalNetwork);
            server.getGameRules().set(GameRules.LOCATOR_BAR, originalLocatorBar, server);
            for (var player : players) {
                if (server.getPlayerList().getPlayer(player.getUUID()) != null) server.getPlayerList().remove(player);
                player.discard();
            }
            for (var channel : channels) channel.finishAndReleaseAll();
        }
    }

    @GameTest
    public void runnerDeathEndsHuntButHunterDeathDoesNot(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(hunter, hunter.damageSources().generic());
            helper.assertTrue(f.state.hunt().isPresent(), "Hunter death does not end the hunt");
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(runner, runner.damageSources().generic());
            helper.assertTrue(f.state.hunt().isEmpty(), "Runner death ends the hunt");
        }
        helper.succeed();
    }

    @GameTest
    public void dyingDragonAwardsWinOnlyToCreditedRunner(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            dragon.setLastHurtByPlayer(runner, 100);
            helper.assertFalse(ManhuntService.runnerDefeatedDragon(f.server, dragon), "An alive dragon is not a victory");
            dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
            dragon.setHealth(1);
            dragon.setLastHurtByPlayer(hunter, 100);
            helper.assertFalse(ManhuntService.runnerDefeatedDragon(f.server, dragon), "Hunter killing the dragon does not award runner victory");
            dragon.setLastHurtByPlayer(runner, 100);
            helper.assertTrue(ManhuntService.runnerDefeatedDragon(f.server, dragon), "Dying dragon with runner credit ends the hunt");
            helper.assertTrue(f.state.hunt().isEmpty(), "Victory clears the active hunt");
            dragon.discard();
        }
        helper.succeed();
    }

    @GameTest
    public void unloadedDragonCannotCarryCreditAcrossHunts(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            try {
                ManhuntService.start(f.server, runner);
                ManhuntService.loaded(dragon);
                dragon.setLastHurtByPlayer(runner, 100);
                dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                ManhuntService.unloaded(dragon, f.server);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isPresent(), "Unloaded dragons are not polled");
                ManhuntService.stop(f.server);
                ManhuntService.start(f.server, runner);
                ManhuntService.loaded(dragon);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isPresent(), "Old flight cannot win after reload");
            } finally {
                ManhuntService.unloaded(dragon, f.server);
                dragon.discard();
            }
        }
        helper.succeed();
    }

    @GameTest
    public void dyingDragonCannotWinAnotherHunt(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            var pos = helper.absolutePos(new BlockPos(1, 2, 1));
            dragon.snapTo(pos.getX(), pos.getY(), pos.getZ());
            helper.assertTrue(helper.getLevel().addFreshEntity(dragon), "Dragon spawns in a loaded test chunk");
            helper.assertTrue(helper.getLevel().getDragons().contains(dragon), "Tick polling can see the dragon");
            try {
                ManhuntService.start(f.server, runner);
                dragon.setLastHurtByPlayer(runner, 100);
                dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                dragon.setHealth(1);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isEmpty(), "The original defeat wins the original hunt");
                helper.assertTrue(ManhuntService.start(f.server, runner), "The runner can start another local hunt");
                UUID nextRun = f.state.hunt().orElseThrow().runId();
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isPresent(), "The old dying dragon cannot win the new hunt");
                helper.assertValueEqual(f.state.hunt().orElseThrow().runId(), nextRun, "The new hunt remains active");
            } finally {
                dragon.discard();
            }
        }
        helper.succeed();
    }

    @GameTest
    public void dragonAlreadyDyingBeforeStartCannotWinHunt(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            var pos = helper.absolutePos(new BlockPos(1, 2, 1));
            dragon.snapTo(pos.getX(), pos.getY(), pos.getZ());
            helper.assertTrue(helper.getLevel().addFreshEntity(dragon), "Dragon spawns in a loaded test chunk");
            helper.assertTrue(helper.getLevel().getDragons().contains(dragon), "Start can see the existing defeat");
            try {
                dragon.setLastHurtByPlayer(runner, 100);
                dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                dragon.setHealth(1);
                ManhuntService.start(f.server, runner);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isPresent(), "An out-of-hunt defeat cannot win a later hunt");
                var saved = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
                f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow());
                ManhuntService.afterDeath(dragon, dragon.damageSources().generic());
                helper.assertTrue(f.state.hunt().isPresent(), "The old defeat stays excluded after saved hunt reload");
                var newDragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
                try {
                    newDragon.setLastHurtByPlayer(runner, 100);
                    newDragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                    newDragon.setHealth(1);
                    ManhuntService.afterDeath(newDragon, newDragon.damageSources().generic());
                    helper.assertTrue(f.state.hunt().isEmpty(), "A new dragon defeat still wins the reloaded hunt");
                } finally {
                    newDragon.discard();
                }
            } finally {
                dragon.discard();
            }
        }
        helper.succeed();
    }

    @GameTest
    public void activeTicksIgnoreLoadedNonDragonEntities(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            var pos = helper.absolutePos(new BlockPos(1, 2, 1));
            var items = new ArrayList<ItemEntity>();
            try {
                for (int i = 0; i < 128; i++) {
                    var item = new ItemEntity(helper.getLevel(), pos.getX(), pos.getY(), pos.getZ(), new ItemStack(Items.STONE));
                    items.add(item);
                    helper.assertTrue(helper.getLevel().addFreshEntity(item), "Non-dragon entity loads");
                }
                for (int i = 0; i < 20; i++) ManhuntService.tick(f.server);
                helper.assertTrue(f.state.isRunner(runner), "Unrelated entities leave the hunt running");
            } finally {
                items.forEach(ItemEntity::discard);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void lateDragonUnloadAndReloadAreTracked(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            var pos = helper.absolutePos(new BlockPos(1, 2, 1));
            dragon.snapTo(pos.getX(), pos.getY(), pos.getZ());
            helper.assertTrue(helper.getLevel().addFreshEntity(dragon), "Dragon loads after hunt start");
            try {
                dragon.setLastHurtByPlayer(runner, 100);
                dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                dragon.setHealth(1);
                ManhuntService.unloaded(dragon, f.server);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isPresent(), "Unloaded dragon is no longer polled");
                ManhuntService.loaded(dragon);
                ManhuntService.tick(f.server);
                helper.assertTrue(f.state.hunt().isEmpty(), "Reloaded dying dragon is polled");
            } finally {
                dragon.discard();
            }
        }
        helper.succeed();
    }

    @GameTest
    public void snapshotIsDurableBeforeTheNextHeartbeat(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            Path file = ManhuntNetwork.checkpointFile(f.server);
            var old = Files.readAllBytes(file);
            Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(10000));
            var stamp = Files.getLastModifiedTime(file);
            ManhuntNetwork.changed(f.server);
            helper.assertValueEqual(Files.getLastModifiedTime(file), stamp, "Unchanged checkpoint avoids a forced write");
            runner.snapTo(123, 80, 456);
            for (int i = 1; i < ManhuntState.UPDATE_INTERVAL_TICKS; i++) f.state.tick(runner);
            ManhuntService.tick(f.server);
            var expected = f.state.hunt().orElseThrow();
            helper.assertValueEqual(expected.lastKnown().pos(), new BlockPos(123, 80, 456), "New sample captured");
            var newest = Files.readAllBytes(file);
            // Simulate shutdown with a newer native save than the last successful checkpoint.
            Files.write(file, old);
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(f.state.hunt().orElseThrow(), expected, "Older checkpoint cannot erase a native sample");
            // Simulate the opposite failure, losing native data immediately after the sample.
            Files.write(file, newest);
            f.state.restoreNetworkCheckpoint(new ManhuntState());
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(f.state.hunt().orElseThrow(), expected, "Checkpoint contains the new sample immediately");
        }
        helper.succeed();
    }

    @GameTest
    public void networkCompletionIsDurableAndUsedWorldCannotRestart(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            f.player();
            var directory = enableNetwork(f);
            UUID worldId = f.state.worldId();
            ManhuntService.start(f.server, runner);
            var active = NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow();
            helper.assertValueEqual(active.phase(), NetworkFiles.Phase.RUNNING, "Network reports running hunt");
            ManhuntService.stop(f.server);
            var completed = NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow();
            helper.assertValueEqual(completed.phase(), NetworkFiles.Phase.COMPLETED, "Stop reports a completed generation");
            helper.assertValueEqual(completed.runId(), active.runId(), "Completion refers to the exact run");
            // Docker checks the world checkpoint independently of the heartbeat and journal.
            var checkpoint = com.google.gson.JsonParser.parseString(Files.readString(ManhuntNetwork.checkpointFile(f.server)))
                    .getAsJsonObject().getAsJsonObject("state");
            helper.assertFalse(checkpoint.has("hunt"), "No active hunt in the completed checkpoint");
            var run = checkpoint.getAsJsonObject("completed_run");
            helper.assertValueEqual(checkpointUuid(checkpoint.get("world_id")), worldId, "Docker world identity");
            helper.assertValueEqual(checkpointUuid(run.get("run_id")), completed.runId(), "Docker run identity");
            helper.assertValueEqual(checkpointUuid(run.get("runner_id")), completed.runnerId(), "Docker runner identity");
            helper.assertValueEqual(run.get("runner_name").getAsString(), completed.runnerName(), "Docker runner name");
            helper.assertValueEqual(run.get("outcome").getAsString(), completed.outcome(), "Docker outcome");
            helper.assertFalse(ManhuntService.start(f.server, runner), "A finished world cannot be reused for another hunt");
            var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
            var loaded = ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow();
            helper.assertValueEqual(loaded.worldId(), worldId, "World generation survives save/load");
            helper.assertValueEqual(loaded.completedRun(), f.state.completedRun(), "Completion survives save/load");
            var stateJson = encoded.getAsJsonObject();
            helper.assertValueEqual(stateJson.getAsJsonArray("world_id").size(), 4, "Docker world UUID words");
            helper.assertValueEqual(stateJson.getAsJsonObject("completed_run").getAsJsonArray("run_id").size(), 4,
                    "Docker run UUID words");
            UUID boot = completed.bootId();
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            var resumed = NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow();
            helper.assertFalse(boot.equals(resumed.bootId()), "Backend restart gets a new boot identity");
            helper.assertValueEqual(resumed.worldId(), worldId, "Backend restart retains world identity");
            helper.assertValueEqual(resumed.phase(), NetworkFiles.Phase.COMPLETED, "Restart never marks a completed world fresh");
        }
        helper.succeed();
    }

    private static UUID checkpointUuid(com.google.gson.JsonElement value) {
        var parts = value.getAsJsonArray();
        if (parts.size() != 4) throw new AssertionError("Expected four signed checkpoint integers");
        var bytes = java.nio.ByteBuffer.allocate(16);
        for (var part : parts) bytes.putInt(part.getAsBigDecimal().intValueExact());
        return new UUID(bytes.getLong(0), bytes.getLong(8));
    }

    @GameTest
    public void automaticStartRequiresMatchingReservationAndOnlineRunner(GameTestHelper helper) throws Exception {
        // Vanilla's GameTest mock overrides spectator checks. Exercise a real ServerPlayer with an embedded connection.
        try (var f = new Fixture(helper, true)) {
            var runner = f.player();
            var directory = enableNetwork(f);
            UUID runId = UUID.randomUUID();
            var initialMode = runner.gameMode();
            var reservation = new NetworkFiles.Reservation(NetworkFiles.SCHEMA, f.state.worldId(), runId);
            NetworkFiles.writeAtomic(directory.resolve("reservation.json"), reservation);
            helper.assertFalse(ManhuntService.start(f.server, runner), "A reserved destination rejects manual starts");
            NetworkFiles.writeAtomic(directory.resolve("start.request.json"), new NetworkFiles.StartRequest(
                    NetworkFiles.SCHEMA, UUID.randomUUID(), runId, runner.getUUID()));
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertTrue(f.state.hunt().isEmpty(), "Wrong-world start request is ignored");
            NetworkFiles.writeAtomic(directory.resolve("start.request.json"), new NetworkFiles.StartRequest(
                    NetworkFiles.SCHEMA, f.state.worldId(), runId, runner.getUUID()));
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertTrue(f.state.hunt().isEmpty(), "Automatic start waits for at least two players");
            helper.assertTrue(runner.isSpectator(), "Lone arrivals cannot play before the reserved run");
            ManhuntNetwork.onPlayerReady(f.server);
            helper.assertTrue(runner.isSpectator(), "Reconnect stays held");
            f.player();
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertTrue(f.state.isRunner(runner), "Matching automatic request chooses the selected online runner");
            helper.assertValueEqual(runner.gameMode(), initialMode, "Committed run restores the original game mode");
            helper.assertValueEqual(f.state.hunt().orElseThrow().runId(), runId, "Start acknowledges the coordinator's exact run ID");
        }
        helper.succeed();
    }

    @GameTest
    public void resetAcknowledgmentRequiresEmptyMatchingCompletedWorld(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            var directory = enableNetwork(f);
            ManhuntService.start(f.server, runner);
            ManhuntService.stop(f.server);
            UUID runId = f.state.completedRun().orElseThrow().runId();
            NetworkFiles.writeAtomic(directory.resolve("reset.request.json"), new NetworkFiles.ResetRequest(
                    NetworkFiles.SCHEMA, f.state.worldId(), runId));
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow().phase(),
                    NetworkFiles.Phase.COMPLETED, "Occupied backend refuses reset acknowledgment");
            f.server.getPlayerList().remove(runner);
            f.server.getPlayerList().remove(hunter);
            NetworkFiles.writeAtomic(directory.resolve("reset.request.json"), new NetworkFiles.ResetRequest(
                    NetworkFiles.SCHEMA, f.state.worldId(), UUID.randomUUID()));
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow().phase(),
                    NetworkFiles.Phase.COMPLETED, "Wrong-run reset request is ignored even with no players");
            NetworkFiles.writeAtomic(directory.resolve("reset.request.json"), new NetworkFiles.ResetRequest(
                    NetworkFiles.SCHEMA, f.state.worldId(), runId));
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow().phase(),
                    NetworkFiles.Phase.RESETTING, "Only empty matching completed world acknowledges reset");
            ManhuntNetwork.onServerStopped(f.server);
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow().phase(),
                    NetworkFiles.Phase.RESETTING, "Shutdown preserves reset acknowledgment for crash recovery");
        }
        helper.succeed();
    }

    private static Path enableNetwork(Fixture f) {
        String directory = "test-network/" + UUID.randomUUID();
        ManhuntNetwork.configure(f.server, new ManhuntNetwork.Config(true, "a", directory));
        return f.server.getServerDirectory().resolve(directory);
    }

    @GameTest
    public void unreadableReservationBlocksManualStart(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var directory = enableNetwork(f);
            Files.writeString(directory.resolve("reservation.json"), "{broken");
            helper.assertFalse(ManhuntService.start(f.server, runner), "Invalid reservation is not treated as no reservation");
            helper.assertTrue(f.state.hunt().isEmpty(), "Invalid reservation cannot create a hunt");
        }
        helper.succeed();
    }

    @GameTest
    public void checkpointWriteFailureCannotStartHunt(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            enableNetwork(f);
            Path checkpoint = ManhuntNetwork.checkpointFile(f.server);
            Files.delete(checkpoint);
            Files.createDirectory(checkpoint);
            try {
                f.command(runner, "manhunt start " + runner.getGameProfile().name(), true);
                throw helper.assertionException("A hunt started without its durable checkpoint");
            } catch (CommandSyntaxException expected) {
                helper.assertTrue(expected.getRawMessage().getString().contains("Unable to save"),
                        "Failed persistence reports its cause instead of claiming a hunt is already running");
            }
            helper.assertTrue(f.state.hunt().isEmpty(), "Failed start rolls back active game state");
            helper.assertFalse(hasCompass(hunter), "Failed start never provisions hunter equipment");
            Files.delete(checkpoint);
        }
        helper.succeed();
    }

    @GameTest
    public void completionCheckpointFailureStillSavesNativeCompletion(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var directory = enableNetwork(f);
            ManhuntService.start(f.server, runner);
            Path checkpoint = ManhuntNetwork.checkpointFile(f.server);
            Files.delete(checkpoint);
            Files.createDirectory(checkpoint);
            try {
                ManhuntService.stop(f.server);
                Path nativeFile = DimensionType.getStorageFolder(Level.OVERWORLD,
                        f.server.getWorldPath(LevelResource.ROOT)).resolve("data/manhunt/state.dat");
                var tag = NbtIo.readCompressed(nativeFile, NbtAccounter.unlimitedHeap());
                var loaded = ManhuntState.CODEC.parse(NbtOps.INSTANCE, tag.getCompoundOrEmpty("data")).getOrThrow();
                helper.assertValueEqual(loaded.completedRun(), f.state.completedRun(),
                        "Native save retains completion when the independent checkpoint cannot write");
                helper.assertTrue(loaded.hunt().isEmpty(), "Native save cannot resurrect the ended hunt");
                helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow().phase(),
                        NetworkFiles.Phase.RUNNING, "Completion is not advertised before a durable checkpoint succeeds");
            } finally {
                Files.delete(checkpoint);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void staleReadyCheckpointCannotForgetRunningHunt(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            Path checkpoint = ManhuntNetwork.checkpointFile(f.server);
            byte[] ready = Files.readAllBytes(checkpoint);
            ManhuntService.start(f.server, runner);
            Files.write(checkpoint, ready);
            expectCheckpointFailure(f);
            helper.assertTrue(f.state.hunt().isPresent(), "An older READY checkpoint cannot mark a running world fresh");
        }
        helper.succeed();
    }

    @GameTest
    public void staleRunningCheckpointCannotResurrectCompletedHunt(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            Path checkpoint = ManhuntNetwork.checkpointFile(f.server);
            byte[] running = Files.readAllBytes(checkpoint);
            ManhuntService.stop(f.server);
            Files.write(checkpoint, running);
            expectCheckpointFailure(f);
            helper.assertTrue(f.state.completedRun().isPresent() && f.state.hunt().isEmpty(),
                    "An older RUNNING checkpoint cannot resurrect a completed hunt");
        }
        helper.succeed();
    }

    @GameTest
    public void foreignReadyCheckpointCannotReplaceCompletedNativeWorld(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var directory = enableNetwork(f);
            ManhuntService.start(f.server, runner);
            ManhuntService.stop(f.server);
            UUID nativeWorld = f.state.worldId();
            var completion = f.state.completedRun();
            var status = NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow();
            NetworkFiles.writeAtomic(ManhuntNetwork.checkpointFile(f.server), java.util.Map.of(
                    "schemaVersion", NetworkFiles.SCHEMA,
                    "state", ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, new ManhuntState()).getOrThrow()));
            expectCheckpointFailure(f);
            helper.assertValueEqual(f.state.worldId(), nativeWorld, "Native world identity must survive rejection");
            helper.assertValueEqual(f.state.completedRun(), completion, "Native completion must survive rejection");
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow(), status,
                    "A foreign checkpoint cannot publish READY for a completed world");
        }
        helper.succeed();
    }

    @GameTest
    public void foreignReadyCheckpointCannotReplaceReadyNativeIdentity(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var directory = enableNetwork(f);
            UUID worldId = f.state.worldId();
            var savedNative = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
            f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, savedNative).getOrThrow());
            var status = NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow();
            NetworkFiles.writeAtomic(ManhuntNetwork.checkpointFile(f.server), java.util.Map.of(
                    "schemaVersion", NetworkFiles.SCHEMA,
                    "state", ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, new ManhuntState()).getOrThrow()));
            expectCheckpointFailure(f);
            helper.assertValueEqual(f.state.worldId(), worldId, "Even a READY native identity rejects a foreign checkpoint");
            helper.assertValueEqual(NetworkFiles.readStatus(directory.resolve("status.json")).orElseThrow(), status,
                    "Rejected checkpoint cannot publish a different identity");
        }
        helper.succeed();
    }

    @GameTest
    public void checkpointRecoversLegacyHuntWithoutNativeIdentity(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            UUID worldId = f.state.worldId();
            var hunt = f.state.hunt();
            var legacy = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow().getAsJsonObject();
            legacy.remove("world_id");
            f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, legacy).getOrThrow());
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(f.state.worldId(), worldId, "Checkpoint supplies an identity missing from legacy native data");
            helper.assertValueEqual(f.state.hunt(), hunt, "Matching active lifecycle survives recovery");
        }
        helper.succeed();
    }

    @GameTest
    public void checkpointRecoversWhenNativeIdentityIsMissing(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            ManhuntService.stop(f.server);
            UUID worldId = f.state.worldId();
            var completion = f.state.completedRun();
            f.state.restoreNetworkCheckpoint(new ManhuntState()); // Simulate missing native SavedData.
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            helper.assertValueEqual(f.state.worldId(), worldId, "Checkpoint restores the lost native identity");
            helper.assertValueEqual(f.state.completedRun(), completion, "Checkpoint recovers the completed lifecycle");
        }
        helper.succeed();
    }

    @GameTest
    public void corruptCheckpointCannotAdvertiseExistingWorldAsFresh(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            enableNetwork(f);
            Files.writeString(ManhuntNetwork.checkpointFile(f.server), "{broken");
            expectCheckpointFailure(f);
        }
        helper.succeed();
    }

    @GameTest
    public void slowHeartbeatCoalescesAndCannotOverwriteCompletion(GameTestHelper helper) throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        var writes = new ArrayList<Integer>();
        try (var writer = new ManhuntNetwork.OrderedWriter<Integer>(value -> {
            if (value == 1) {
                entered.countDown();
                try { release.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
            writes.add(value);
            return value != 4;
        })) {
            writer.submit(1);
            helper.assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS), "Writer started");
            writer.submit(2);
            writer.submit(3);
            release.countDown();
            helper.assertFalse(writer.commit(4), "Transition observes write failure");
            helper.assertTrue(writer.commit(5), "Transition can retry");
            writer.submit(6);
        }
        helper.assertTrue(writes.equals(List.of(1, 3, 4, 5, 6)) || writes.equals(List.of(1, 4, 5, 6)),
                "Stale work omitted and shutdown drains the final heartbeat");
        helper.succeed();
    }

    @GameTest
    public void bothSnapshotFormatsPreserveTheSameRevision(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            runner.snapTo(123, 77, 91);
            for (int i = 0; i < 1200; i++) f.state.tick(runner);
            var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow().getAsJsonObject();
            var legacy = encoded.deepCopy();
            legacy.getAsJsonObject("hunt").remove("snapshot");
            encoded.remove("sample_revision");
            for (var saved : List.of(legacy, encoded)) {
                var restored = ManhuntState.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow();
                helper.assertValueEqual(restored.sampleRevision(), 1L, "Minute revision survives migration");
                helper.assertValueEqual(restored.hunt(), f.state.hunt(), "Run, runner and location survive migration");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void newerNativeSampleSurvivesFailedCheckpoint(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            var config = ManhuntNetwork.config(f.server);
            ManhuntService.start(f.server, runner);
            Path file = ManhuntNetwork.checkpointFile(f.server);
            byte[] old = Files.readAllBytes(file);
            Files.delete(file);
            Files.createDirectory(file);
            runner.snapTo(123, 77, 91);
            for (int i = 0; i < 1200; i++) f.state.tick(runner);
            ManhuntNetwork.sampled(f.server);
            ManhuntNetwork.onServerStopped(f.server);
            Files.delete(file);
            Files.write(file, old);
            var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
            f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow());
            ManhuntNetwork.configure(f.server, config);
            helper.assertValueEqual(f.state.hunt().orElseThrow().lastKnown().pos(), new BlockPos(123, 77, 91),
                    "An older checkpoint cannot roll back the same run");
            helper.assertTrue(Files.readString(file).contains("sample_revision"), "Restart repairs the checkpoint");
        }
        helper.succeed();
    }

    @GameTest
    public void explicitIdleStateCannotBeOverwrittenByActiveCheckpoint(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            f.state.stop(f.server);
            expectCheckpointFailure(f);
            helper.assertTrue(f.state.hunt().isEmpty(), "Explicit idle state remains idle");
        }
        helper.succeed();
    }

    @GameTest
    public void networkWorldRejectsStandaloneSwitch(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            enableNetwork(f);
            ManhuntService.start(f.server, runner);
            for (int i = 0; i < 2; i++) {
                try {
                    ManhuntNetwork.configure(f.server, ManhuntNetwork.Config.standalone());
                    throw helper.assertionException("Network world was reopened locally");
                } catch (IllegalStateException expected) {
                    helper.assertTrue(ManhuntNetwork.enabled(f.server), "Network ownership retained");
                }
                ManhuntService.stop(f.server);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void deadRunnerMustRespawn(GameTestHelper helper) {
        try (var f = new Fixture(helper, true)) {
            var runner = f.player();
            runner.setHealth(0);
            helper.assertFalse(ManhuntService.start(f.server, runner), "Death screen cannot start a hunt");
            var replacement = f.respawn(runner);
            helper.assertTrue(ManhuntService.start(f.server, replacement), "Respawned player can run");
        }
        helper.succeed();
    }

    @GameTest
    public void linkedIntentReplayDoesNotReorderTurns(GameTestHelper helper) throws Exception {
        try (var f = new Fixture(helper)) {
            var first = f.player();
            var second = f.player();
            var dir = Files.createTempDirectory(f.server.getServerDirectory(), "rotation-test-");
            var history = dir.resolve("linked-runners.json");
            var lock = dir.resolve("linked-runners.lock");
            try {
                try (var channel = java.nio.channels.FileChannel.open(lock, java.nio.file.StandardOpenOption.CREATE,
                        java.nio.file.StandardOpenOption.WRITE); var held = channel.tryLock()) {
                    helper.assertFalse(LinkedRotation.update(f.server, List.of(), first, dir), "Busy lock defers start");
                    ManhuntService.tick(f.server);
                    helper.assertTrue(f.state.hunt().isEmpty(), "Ticks continue without activating");
                }
                Files.createDirectory(history);
                helper.assertFalse(LinkedRotation.update(f.server, List.of(), first, dir), "Broken history blocks start");
                helper.assertTrue(f.state.hunt().isEmpty() && !hasCompass(second), "No partial hunt");
                Files.delete(history);
                helper.assertTrue(LinkedRotation.update(f.server, List.of(), first, dir), "Retry after storage repair");
                var run = f.state.hunt().orElseThrow();
                var pending = new ManhuntState();
                var encoded = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow().getAsJsonObject();
                encoded.add("pending_linked_start", encoded.remove("hunt"));
                pending.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, encoded).getOrThrow());
                ManhuntService.stop(f.server);
                f.state.restoreNetworkCheckpoint(new ManhuntState());
                helper.assertTrue(LinkedRotation.update(f.server, List.of(), second, dir), "Other backend commits");
                String newer = Files.readString(history);
                ManhuntService.stop(f.server);
                f.state.restoreNetworkCheckpoint(pending);
                helper.assertTrue(LinkedRotation.update(f.server, List.of(), null, dir), "Interrupted activation recovers");
                helper.assertValueEqual(f.state.hunt().orElseThrow(), run, "Exact pending run resumes");
                helper.assertValueEqual(Files.readString(history), newer, "Repair cannot replace the newer turn");
            } finally {
                Files.deleteIfExists(history);
                Files.deleteIfExists(lock);
                Files.deleteIfExists(dir);
            }
        }
        helper.succeed();
    }

    public static final class MissingDeathApi {
        public static String prepareRunCompletion(UUID id, String result) { throw new AssertionError(); }
        public static String currentDeathGeneration() { return "test"; }
    }

    @GameTest
    public void rejectIncompleteApiAndMailboxAliases(GameTestHelper helper) {
        try {
            LinkedHardcoreCompat.validateApi(MissingDeathApi.class);
            throw helper.assertionException("Missing death API was accepted");
        } catch (NoSuchMethodException expected) {
            helper.assertTrue(expected.getMessage().contains("preparePlayerDeath"), "Missing method identified");
        }
        for (String path : List.of(".", "a/..")) {
            try {
                new ManhuntNetwork.Config(true, "a", path);
                throw helper.assertionException("Empty normalized mailbox accepted");
            } catch (IllegalArgumentException expected) { }
        }
        new ManhuntNetwork.Config(true, "a".repeat(64), "network");
        helper.succeed();
    }

    @GameTest
    public void issuedStacksAreNotVanillaIngredients(GameTestHelper helper) {
        try (var f = new Fixture(helper)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            var stack = compass(hunter);
            helper.assertFalse(stack.is(Items.COMPASS), "Tracker cannot satisfy compass recipes or trades");
            helper.assertValueEqual(stack.get(DataComponents.ITEM_MODEL), new ItemStack(Items.COMPASS).get(DataComponents.ITEM_MODEL),
                    "Vanilla compass needle model retained");
            var stored = stack.copy();
            stored.setCount(10);
            hunter.getEnderChestInventory().setItem(1, stored);
            hunter.getInventory().clearContent();
            ManhuntService.giveCompass(hunter);
            helper.assertTrue(hasCompass(hunter), "Storage does not prevent reissue");
            runner.getInventory().setItem(4, stack.copy());
            ManhuntService.onPlayerReady(runner);
            helper.assertTrue(runner.getInventory().getItem(4).isEmpty(), "Runner pickup retired");
            ManhuntService.stop(f.server);
            helper.assertTrue(stored.isEmpty(), "Whole stored stack retired");
        }
        helper.succeed();
    }

    private static void expectCheckpointFailure(Fixture f) {
        try {
            ManhuntNetwork.configure(f.server, ManhuntNetwork.config(f.server));
            throw f.helper.assertionException("Invalid or stale checkpoint unexpectedly accepted");
        } catch (IllegalStateException expected) {
            // Refuse startup instead of rolling a world back to an earlier lifecycle phase.
        }
    }

    private static boolean hasCompass(ServerPlayer player) {
        return compassCount(player) > 0;
    }

    private static int compassCount(ServerPlayer player) {
        int count = 0;
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            var stack = player.getInventory().getItem(slot);
            if (TrackingCompass.isTracking(stack)) count += stack.getCount();
        }
        return count;
    }

    private static ItemStack compass(ServerPlayer player) {
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            var stack = player.getInventory().getItem(slot);
            if (TrackingCompass.isTracking(stack)) return stack;
        }
        throw new AssertionError("Player has no tracking compass");
    }

    private static GlobalPos targetOf(ItemStack compass) {
        return Optional.ofNullable(compass.get(DataComponents.LODESTONE_TRACKER))
                .flatMap(tracker -> tracker.target()).orElseThrow();
    }
}
