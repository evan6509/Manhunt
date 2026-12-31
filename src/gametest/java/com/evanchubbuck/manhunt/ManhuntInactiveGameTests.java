package com.evanchubbuck.manhunt;

import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.gamerules.GameRules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Predicate;

import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.assignment;
import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.countdown;
import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.installGeneration;
import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.restoreMessenger;
import static com.evanchubbuck.manhunt.ManhuntLinkedHardcoreGameTests.startTransfer;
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
            var original = installGeneration(f.server);
            try {
                assignment("ENDED", null);
                invoke(countdown, "waitForServer", MinecraftServer.class, f.server);
                startTransfer(f.server);
                helper.assertFalse(f.state.linkedTransferPending(), "No Manhunt transfer latch");
                helper.assertTrue(hunter.isSpectator(), "Companion retains control over the source");
                f.state.awaitLinkedTransfer();
                installGeneration(f.server);
                invoke(countdown, "respawnOnJoin", ServerPlayer.class, hunter);
                helper.assertValueEqual(hunter.gameMode(), GameType.SURVIVAL, "No cancellation of companion join");
            } finally {
                restoreMessenger(original);
            }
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
        var original = field.get(null);
        var type = original.getClass();
        var constructor = type.getDeclaredConstructor(Path.class, String.class, Predicate.class);
        constructor.setAccessible(true);
        var file = Files.createTempDirectory(f.server.getServerDirectory(), "standby-").resolve("modifier.json");
        var generation = java.util.UUID.randomUUID().toString();
        var assignment = new com.google.gson.JsonObject();
        assignment.addProperty("generationId", generation);
        assignment.addProperty("runId", java.util.UUID.randomUUID().toString());
        assignment.addProperty("protocolVersion", 5);
        assignment.addProperty("state", "ACTIVE");
        assignment.addProperty("modifier", "none");
        Files.writeString(file, assignment.toString());
        Predicate<String> loaded = net.fabricmc.loader.api.FabricLoader.getInstance()::isModLoaded;
        var selector = constructor.newInstance(file, generation, loaded);
        var admit = type.getDeclaredMethod("admit");
        admit.setAccessible(true);
        try {
            field.set(null, selector);
            helper.assertFalse(LinkedHardcoreCompat.active(), "Standby is initially inactive");
            assignment.addProperty("modifier", "manhunt");
            Files.writeString(file, assignment.toString());
            admit.invoke(selector);
            helper.assertTrue(LinkedHardcoreCompat.active(), "New standby assignment is visible");
            ManhuntService.onPlayerReady(f.players.getFirst());
            helper.assertTrue(ManhuntNetwork.configured(f.server), "First join initializes selected Manhunt");
            helper.assertValueEqual(f.command(f.players.getFirst(), "manhunt status", false), 1,
                    "Command becomes available without re-registering");
        } finally {
            field.set(null, original);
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
