package com.evanchubbuck.manhunt;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicInteger;

import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.countdown;
import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.invoke;

/** Run on a disposable Linked Hardcore server with the current modifier set to none. */
public final class ManhuntInactiveGameTests {
    @GameTest
    public void inactiveHooksLeaveLinkedHardcoreInControl(GameTestHelper helper) throws Exception {
        helper.assertFalse(LinkedHardcoreCompat.active(), "Fixture requires inactive Manhunt");
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            helper.assertFalse(ManhuntNetwork.configured(f.server), "No network configuration on boot");
            f.expectFailure(runner, "manhunt start " + runner.getGameProfile().name(), true);
            f.expectFailure(hunter, "manhunt status", false);
            helper.assertFalse(ManhuntService.start(f.server, runner), "Internal start also blocked");
            LinkedRotation.autoStart(f.server);
            helper.assertTrue(f.state.hunt().isEmpty(), "No automatic start with two players");

            // Model stale saved state from an earlier installation. No hook may act on it.
            f.state.start(runner);
            f.server.getGameRules().set(GameRules.LOCATOR_BAR, true, f.server);
            ManhuntService.onServerStarted(f.server);
            ManhuntService.onPlayerReady(hunter);
            ManhuntService.tick(f.server);
            helper.assertTrue(f.server.getGameRules().get(GameRules.LOCATOR_BAR), "Locator bar untouched");
            helper.assertFalse(hunter.getInventory().contains(TrackingCompass::isTracking), "No compass");
            f.expectFailure(hunter, "manhunt compass", false);
            f.expectFailure(runner, "manhunt stop", true);
            hunter.setGameMode(GameType.SPECTATOR);
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
            ManhuntService.tick(f.server);
            helper.assertTrue(hunter.isSpectator(), "No hunter respawn override");
            hunter.setGameMode(GameType.SURVIVAL);
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(hunter, hunter.damageSources().generic());
            helper.assertValueEqual(f.deathFrames(), 1, "Companion reports ordinary deaths despite stale hunt");
            ManhuntService.afterDeath(runner, runner.damageSources().generic());
            helper.assertTrue(f.state.hunt().isPresent(), "No runner completion");
            var transfer = countdown(new AtomicInteger());
            invoke(transfer, "waitForServer", MinecraftServer.class, f.server);
            invoke(transfer, "start", MinecraftServer.class, f.server);
            helper.assertFalse(f.state.linkedTransferPending(), "No Manhunt transfer latch");
            f.state.awaitLinkedTransfer();
            invoke(countdown(new AtomicInteger()), "respawnOnJoin", ServerPlayer.class, hunter);
            helper.assertValueEqual(hunter.gameMode(), GameType.SURVIVAL, "No cancellation of companion join");
            helper.assertFalse(ManhuntNetwork.configured(f.server), "Inactive hooks never boot the bridge");
            f.state.restoreNetworkCheckpoint(new ManhuntState());
            verifyStandbyActivation(f, helper);
        } finally {
            ManhuntNetwork.onServerStopped(helper.getLevel().getServer());
        }
        helper.succeed();
    }

    // Exercise the actual login-query refresh without running an external login server.
    private static void verifyStandbyActivation(ManhuntGameTests.Fixture f, GameTestHelper helper) throws Exception {
        var field = Class.forName("dev.linkedhardcore.fabric.LinkedHardcoreMod").getDeclaredField("selector");
        field.setAccessible(true);
        var selector = field.get(null);
        var refresh = selector.getClass().getDeclaredMethod("refresh");
        refresh.setAccessible(true);
        var file = ((Path) Class.forName("dev.linkedhardcore.fabric.config.ModConfig")
                .getField("CONFIG_DIR").get(null)).resolve("modifier.json");
        byte[] original = Files.exists(file) ? Files.readAllBytes(file) : null;
        try {
            Files.writeString(file, "{\"modifier\":\"manhunt\"}");
            refresh.invoke(selector);
            helper.assertTrue(LinkedHardcoreCompat.active(), "New standby assignment is visible");
            ManhuntService.onPlayerReady(f.players.getFirst());
            helper.assertTrue(ManhuntNetwork.configured(f.server), "First join initializes selected Manhunt");
            helper.assertValueEqual(f.command(f.players.getFirst(), "manhunt status", false), 1,
                    "Command becomes available without re-registering");
        } finally {
            if (original == null) Files.deleteIfExists(file);
            else Files.write(file, original);
            refresh.invoke(selector);
        }
        helper.assertFalse(LinkedHardcoreCompat.active(), "Selection is not cached in Manhunt");
    }

    @GameTest
    public void missingSelectorOnlyAllowsLegacySingleModifier(GameTestHelper helper) {
        helper.assertFalse(LinkedHardcoreCompat.selected(null, false), "Missing selector with peers fails closed");
        helper.assertTrue(LinkedHardcoreCompat.selected(null, true), "Sole modifier preserves legacy behavior");
        helper.succeed();
    }
}
