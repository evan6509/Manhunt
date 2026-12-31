package com.evanchubbuck.manhunt;

import com.google.gson.JsonObject;
import com.mojang.serialization.JsonOps;
import net.fabricmc.fabric.api.entity.event.v1.ServerLivingEntityEvents;
import net.fabricmc.fabric.api.entity.event.v1.ServerPlayerEvents;
import net.fabricmc.fabric.api.gametest.v1.GameTest;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.level.GameType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.LongSupplier;

/** Invoked only by -PlinkedHardcoreJar, against the actual transformed companion classes. */
public final class ManhuntLinkedHardcoreGameTests {
    public static class PartialCompanion {
        public static String currentDeathGeneration() { throw new AssertionError("Validation must not call the API"); }
    }

    public static final class DeathOnlyCompanion extends PartialCompanion {
        public static String preparePlayerDeath(UUID player) { throw new AssertionError("Never enqueue a probe death"); }
    }

    public static final class IncorrectCompanion extends PartialCompanion {
        public static String prepareRunCompletion(UUID player, String reason) { throw new AssertionError("Never enqueue a probe victory"); }
        public static void preparePlayerDeath(UUID player) { throw new AssertionError("Never enqueue a probe death"); }
    }

    @GameTest
    public void incompatibleCompanionFailsBeforePreparingAnyDeath(GameTestHelper helper) throws Exception {
        for (var type : java.util.List.of(Object.class, PartialCompanion.class, DeathOnlyCompanion.class, IncorrectCompanion.class)) {
            try {
                LinkedHardcoreCompat.validateCompanionApi(type);
                throw helper.assertionException("Accepted an incompatible death outbox");
            } catch (IllegalStateException expected) {
                helper.assertTrue(expected.getCause() instanceof NoSuchMethodException, "Missing contract is diagnosed");
            }
        }
        LinkedHardcoreCompat.validateCompanionApi(Class.forName("dev.linkedhardcore.fabric.LinkedHardcoreMod"));
        helper.succeed();
    }

    @GameTest
    public void crashAfterLatchBeforeFirstCompanionSendRecoversDeath(GameTestHelper helper) throws Exception {
        crashRecovery(helper, false);
    }

    @GameTest
    public void crashInsideCompanionHookBeforeSendBodyRecoversDeath(GameTestHelper helper) throws Exception {
        crashRecovery(helper, true);
    }

    private void crashRecovery(GameTestHelper helper, boolean companionFirst) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            // Crash at the send boundary in both listener orders, after the
            // native latch commit but before the companion send body can execute.
            if (companionFirst) {
                helper.assertTrue(LinkedHardcoreCompat.allowDeathReport(runner), "Hook permits the original runner report");
            } else {
                ManhuntService.afterDeath(runner, runner.damageSources().generic());
            }
            var loaded = readState(f.server);
            helper.assertTrue(loaded.linkedTransferPending(), "Crash point is after the native latch commit");
            helper.assertValueEqual(f.deathFrames(), 0, "Crash point is before the first companion send");
            LinkedHardcoreCompat.onServerStopped(f.server);
            f.state.restoreNetworkCheckpoint(loaded);
            LinkedHardcoreCompat.validateRecovery(f.server);
            var restarted = messenger(); // Discard the entire old sender and its in-memory retry queue.
            invoke(restarted, "checkPendingAcks", MinecraftServer.class, f.server);
            var recovered = f.deathReportFrames();
            helper.assertValueEqual(recovered.size(), 1,
                    "Restart must resend the durably recorded runner death without a new death callback");
            String generation = (String) restarted.getClass().getMethod("currentGenerationId").invoke(restarted);
            byte[] expected = (byte[]) Class.forName("dev.linkedhardcore.fabric.net.Protocol")
                    .getMethod("encodePlayerDied", UUID.class, String.class).invoke(null, runner.getUUID(), generation);
            helper.assertTrue(java.util.Arrays.equals(expected, recovered.getFirst()),
                    "Restart must preserve the exact deceased UUID, generation, and frame bytes");
            helper.assertTrue(f.state.linkedTransferPending(), "Recovery keeps the completed source closed");
        }
        helper.succeed();
    }

    @GameTest
    public void legacyLatchedDeathWithoutDurableIdentityFailsClosed(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            ManhuntService.afterDeath(runner, runner.damageSources().generic());
            var legacy = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow().getAsJsonObject();
            legacy.remove("linked_death_generation");
            f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, legacy).getOrThrow());
            try {
                ManhuntService.onServerStarted(f.server);
                throw helper.assertionException("Old latched death without durable intent proof was reopened");
            } catch (IllegalStateException expected) {
                helper.assertTrue(expected.getMessage().contains("death"), "Recovery explains the missing death identity");
            }
            helper.assertTrue(f.state.linkedTransferPending(), "Failing recovery preserves the source latch");
        }
        helper.succeed();
    }

    @GameTest
    public void outboxFailureCannotCommitTheManhuntLatchOrSend(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            var file = journal;
            byte[] previous = java.nio.file.Files.exists(file) ? java.nio.file.Files.readAllBytes(file) : null;
            java.nio.file.Files.deleteIfExists(file);
            java.nio.file.Files.createDirectory(file);
            java.nio.file.Files.writeString(file.resolve("blocker"), "disposable failure fixture");
            try {
                try {
                    ManhuntService.afterDeath(runner, runner.damageSources().generic());
                    throw helper.assertionException("Death intent failure was ignored before the completion commit");
                } catch (IllegalStateException expected) {
                    helper.assertTrue(f.state.hunt().isPresent() && !f.state.linkedTransferPending(),
                            "Failed intent persistence must precede any hunt/latch mutation");
                    helper.assertValueEqual(f.deathFrames(), 0, "Failed intent cannot permit a send");
                }
            } finally {
                java.nio.file.Files.delete(file.resolve("blocker"));
                java.nio.file.Files.delete(file);
                if (previous != null) java.nio.file.Files.write(file, previous);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void foreignDeathGenerationCannotRecoverIntoThisWorld(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            ManhuntService.afterDeath(runner, runner.damageSources().generic());
            var foreign = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow().getAsJsonObject();
            foreign.addProperty("linked_death_generation", "another-world");
            f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, foreign).getOrThrow());
            try {
                ManhuntService.onServerStarted(f.server);
                throw helper.assertionException("Foreign death generation was accepted");
            } catch (IllegalStateException expected) {
                helper.assertTrue(f.state.linkedTransferPending(), "Foreign-generation recovery preserves the latch");
            }
        }
        helper.succeed();
    }

    @GameTest
    public void hunterReportsAreSuppressedAndRunnerReportsOnce(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            helper.assertTrue(LinkedHardcoreCompat.installed(), "Actual Linked Hardcore must be loaded");
            var runner = f.player();
            var hunter = f.player();
            var messenger = liveMessenger();
            ManhuntService.start(f.server, runner);
            report(messenger, hunter);
            helper.assertTrue(pending(messenger).isEmpty(), "Hunter death never queues a proxy death report");
            helper.assertTrue(f.state.hunt().isPresent(), "Hunter death leaves the hunt active");
            report(messenger, runner); // Companion listener runs before Manhunt's listener.
            helper.assertTrue(pending(messenger).containsKey(runner.getUUID()), "Only the runner is reported");
            helper.assertTrue(f.state.linkedTransferPending(), "Runner death closes the source");
            helper.assertTrue(f.state.hunt().isEmpty(), "Runner death ends the hunt");
            acknowledgeDeaths(f.server);
            report(messenger, runner);
            report(messenger, hunter);
            helper.assertTrue(pending(messenger).isEmpty(), "Duplicate and teammate reports stay suppressed");
        }
        helper.succeed();
    }

    @GameTest
    public void manhuntListenerCanFinishBeforeCompanionReports(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            f.player();
            var messenger = liveMessenger();
            ManhuntService.start(f.server, runner);
            ManhuntService.afterDeath(runner, runner.damageSources().generic());
            report(messenger, runner);
            helper.assertTrue(pending(messenger).containsKey(runner.getUUID()),
                    "Finishing the hunt first must retain the original runner death report");
        }
        helper.succeed();
    }

    @GameTest
    public void actualDeathEventLeavesHuntersPlaying(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            hunter.setGameMode(GameType.SURVIVAL);
            ManhuntService.start(f.server, runner);
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(hunter, hunter.damageSources().generic());
            helper.assertTrue(f.state.hunt().isPresent() && !f.state.linkedTransferPending(),
                    "Real registered death listeners must ignore hunters");
            hunter.getInventory().clearContent();
            hunter.setGameMode(GameType.SPECTATOR);
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
            helper.assertValueEqual(hunter.gameMode(), GameType.SURVIVAL,
                    "A hardcore hunter respawn returns to survival");
            hunter.setGameMode(GameType.SPECTATOR); // Vanilla hardcore applies this after the Fabric callback.
            ManhuntService.tick(f.server);
            helper.assertValueEqual(hunter.gameMode(), GameType.SURVIVAL,
                    "Post-callback vanilla hardcore spectator mode is repaired on the next tick");
            helper.assertTrue(hunter.getInventory().contains(TrackingCompass::isTracking),
                    "Respawning hunter receives its tracking compass");
        }
        helper.succeed();
    }

    @GameTest
    public void queuedHunterRespawnRespectsAbortAndTransfer(GameTestHelper helper) {
        for (String outcome : java.util.List.of("stopped", "runner_won")) {
            try (var f = new ManhuntGameTests.Fixture(helper, true)) {
                var runner = f.player();
                var hunter = f.player();
                ManhuntService.start(f.server, runner);
                ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
                hunter.setGameMode(GameType.SPECTATOR); // Vanilla hardcore applies this after the Fabric callback.
                helper.assertTrue(ManhuntService.finish(f.server, outcome), "Hunt ends before the tick");
                ManhuntService.tick(f.server);
                helper.assertValueEqual(hunter.gameMode(), outcome.equals("stopped") ? GameType.SURVIVAL : GameType.SPECTATOR,
                        "Queued respawn must respect " + outcome);
            }
        }
        helper.succeed();
    }

    @GameTest
    public void hunterWaitingAtDeathScreenSurvivesLocalCompletion(GameTestHelper helper) throws Exception {
        for (String outcome : java.util.List.of("stopped", "runner_won", "linked_transfer")) {
            try (var f = new ManhuntGameTests.Fixture(helper, true)) {
                var runner = f.player();
                var hunter = f.player();
                ManhuntService.start(f.server, runner);
                hunter.hurtServer(helper.getLevel(), hunter.damageSources().generic(), Float.MAX_VALUE);
                helper.assertFalse(hunter.isAlive(), "Hunter reaches the death screen");
                helper.assertValueEqual(f.deathFrames(), 0, "No hunter death report");
                ManhuntService.finish(f.server, outcome);
                if (!outcome.equals("linked_transfer")) {
                    // A clean restart can also occur while a hunter is still on the death screen.
                    var saved = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, f.state).getOrThrow();
                    LinkedHardcoreCompat.onServerStopped(f.server);
                    f.state.restoreNetworkCheckpoint(ManhuntState.CODEC.parse(JsonOps.INSTANCE, saved).getOrThrow());
                }
                hunter = f.respawn(hunter);
                hunter.setGameMode(GameType.SPECTATOR);
                ManhuntService.tick(f.server);
                // A dragon victory now requests a transfer, just like a remote termination.
                boolean transferring = !outcome.equals("stopped");
                helper.assertValueEqual(f.state.linkedTransferPending(), transferring, "Transfer latch for " + outcome);
                helper.assertValueEqual(hunter.isSpectator(), transferring,
                        "Only a transferring source stays closed after " + outcome);
                if (!transferring) {
                    ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
                    hunter.setGameMode(GameType.SPECTATOR);
                    ManhuntService.tick(f.server);
                    helper.assertTrue(hunter.isSpectator(), "Eligibility is consumed only once");
                }
            }
        }
        helper.succeed();
    }

    @GameTest
    public void queuedRepairCannotReopenATransferringSource(GameTestHelper helper) {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
            LinkedHardcoreCompat.prepareTransfer(f.server);
            ManhuntService.tick(f.server);
            helper.assertTrue(hunter.isSpectator(), "Pending transfer takes priority over queued respawn repair");
        }
        helper.succeed();
    }

    @GameTest
    public void companionHoldTakesPriorityOverQueuedHunterRepair(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            ServerPlayerEvents.AFTER_RESPAWN.invoker().afterRespawn(hunter, hunter, false);
            assignment("HOLD", null);
            invoke(countdown, "afterRespawn", ServerPlayer.class, hunter);
            helper.assertTrue(hunter.isSpectator(), "Companion holds the respawn before the Manhunt tick");
            ManhuntService.tick(f.server);
            helper.assertTrue(hunter.isSpectator(), "Queued repair cannot release a protected player");
            helper.assertFalse(f.state.linkedTransferPending(), "HOLD is temporary and cannot end the hunt");
            assignment("ACTIVE", null);
            now += 1000;
            invoke(countdown, "tick", MinecraftServer.class, f.server);
            helper.assertFalse(hunter.isSpectator(), "Only the companion may release the player after HOLD");
        }
        helper.succeed();
    }

    @GameTest
    public void realDeathsAndRespawnProduceOnlyOneRunnerFrame(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            hunter.hurtServer(helper.getLevel(), hunter.damageSources().generic(), Float.MAX_VALUE);
            helper.assertFalse(hunter.isAlive(), "Hunter actually dies in Minecraft");
            helper.assertValueEqual(f.deathFrames(), 0, "Hunter death emits no PLAYER_DIED frame");
            hunter = f.respawn(hunter);
            helper.assertTrue(hunter.isAlive() && !hunter.isSpectator(), "Hunter actually respawns into play");
            helper.assertTrue(hunter.getInventory().contains(TrackingCompass::isTracking),
                    "Real respawn restores a compass");
            runner.hurtServer(helper.getLevel(), runner.damageSources().generic(), Float.MAX_VALUE);
            helper.assertFalse(runner.isAlive(), "Runner actually dies in Minecraft");
            helper.assertTrue(f.state.linkedTransferPending() && hunter.isSpectator(), "Survivor waits for transfer");
            // The selected companion sends prepared events from its registered end-tick callback.
            net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(f.server);
            var frames = f.deathReportFrames();
            helper.assertValueEqual(frames.size(), 1, "Only the original runner death reaches the proxy channel");
            byte[] expected = (byte[]) Class.forName("dev.linkedhardcore.fabric.net.Protocol")
                    .getMethod("encodePlayerDied", UUID.class, String.class).invoke(null, runner.getUUID(), generation);
            helper.assertTrue(java.util.Arrays.equals(expected, frames.getFirst()), "Exact runner death identity");
        }
        helper.succeed();
    }

    @GameTest
    public void waitAndCountdownCloseSourceAndKeepReconnectsSpectating(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var hunter = f.player();
            ManhuntService.start(f.server, runner);
            assignment("ENDED", null);
            invoke(countdown, "waitForServer", MinecraftServer.class, f.server);
            helper.assertTrue(f.state.hunt().isEmpty() && f.state.linkedTransferPending(),
                    "A proxy wait from another backend also closes this hunt");
            helper.assertTrue(runner.isSpectator() && hunter.isSpectator(), "Source players spectate");
            invoke(countdown, "respawnOnJoin", ServerPlayer.class, hunter);
            helper.assertTrue(hunter.isSpectator(), "Companion join code cannot reopen the source");
            var newcomer = f.player();
            invoke(countdown, "respawnOnJoin", ServerPlayer.class, newcomer);
            helper.assertTrue(newcomer.isSpectator(), "A late arrival stays spectating");
            startTransfer(f.server);
            f.expectFailure(runner, "manhunt start " + runner.getGameProfile().name(), true);
            helper.assertFalse(ManhuntService.start(f.server, runner), "Internal starts are also blocked");
            helper.assertFalse(ManhuntService.stop(f.server), "Stop cannot clear a pending transfer");
            helper.assertValueEqual(f.command(runner, "manhunt status", false), 1,
                    "Status remains available while waiting for Linked Hardcore");
        }
        helper.succeed();
    }

    @GameTest
    public void staleTransferFramesCannotCloseCurrentHunt(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            helper.assertTrue(ManhuntService.start(f.server, runner), "Start an active hunt");
            invoke(countdown, "waitForServer", MinecraftServer.class, f.server);
            prepareFrame(f.server, UUID.randomUUID());
            helper.assertTrue(f.state.isRunner(runner) && !runner.isSpectator(), "Active assignment rejects old frames");
            var token = UUID.randomUUID();
            assignment("ENDED", token);
            invoke(countdown, "waitForServer", MinecraftServer.class, f.server);
            prepareFrame(f.server, UUID.randomUUID());
            helper.assertTrue(f.state.isRunner(runner) && !f.state.linkedTransferPending(), "Wrong token cannot latch");
            prepareFrame(f.server, token);
            helper.assertTrue(f.state.linkedTransferPending() && runner.isSpectator(), "Matching token closes the source");
        }
        helper.succeed();
    }

    @GameTest
    public void transferWithoutActiveHuntStillLocksSource(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var player = f.player();
            startTransfer(f.server);
            helper.assertTrue(f.state.linkedTransferPending() && player.isSpectator(),
                    "An idle source is also closed when the proxy prepares a transfer");
            helper.assertFalse(ManhuntService.start(f.server, player), "No hunt may start in a transferring world");
        }
        helper.succeed();
    }

    @GameTest
    public void completionSurvivesDiskReloadAndFreshWorldStartsNormally(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            ManhuntService.afterDeath(runner, runner.damageSources().generic());
            var loaded = readState(f.server);
            helper.assertTrue(loaded.linkedTransferPending() && loaded.completedRun().isPresent(),
                    "Native disk save retains the source lock and the completed runner");
            f.state.restoreNetworkCheckpoint(loaded);
            helper.assertFalse(ManhuntService.start(f.server, runner), "Reloaded source cannot restart");
            f.state.restoreNetworkCheckpoint(new ManhuntState()); // The destination has a different world save.
            installGeneration(f.server);
            invoke(countdown, "respawnOnJoin", ServerPlayer.class, runner);
            helper.assertValueEqual(runner.gameMode(), GameType.SURVIVAL, "Fresh destination restores survival");
            helper.assertTrue(ManhuntService.start(f.server, runner), "Fresh world accepts its first hunt");
            var legacy = ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, new ManhuntState()).getOrThrow().getAsJsonObject();
            legacy.remove("linked_transfer_pending");
            helper.assertFalse(ManhuntState.CODEC.parse(JsonOps.INSTANCE, legacy).getOrThrow().linkedTransferPending(),
                    "Existing standalone saves remain compatible");
        }
        helper.succeed();
    }

    @GameTest
    public void companionCountdownStillNotifiesItsProxy(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            f.player();
            UUID token = startTransfer(f.server);
            invoke(countdown, "tick", MinecraftServer.class, f.server);
            invoke(countdown, "tick", MinecraftServer.class, f.server);
            var frames = f.linkedFrames();
            helper.assertValueEqual(frames.size(), 1, "The companion sends one TRANSFER_READY before retry");
            var expected = java.nio.ByteBuffer.allocate(17).put((byte) 0x0e)
                    .putLong(token.getMostSignificantBits()).putLong(token.getLeastSignificantBits()).array();
            helper.assertTrue(java.util.Arrays.equals(expected, frames.getFirst()), "Ready echoes the reservation UUID");
        }
        helper.succeed();
    }

    @GameTest
    public void competingManhuntControllerIsRejected(GameTestHelper helper) {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            try {
                ManhuntNetwork.configure(f.server, new ManhuntNetwork.Config(true, "a", "network"));
                throw helper.assertionException("Competing world controllers were accepted");
            } catch (IllegalStateException expected) {
                helper.assertTrue(expected.getMessage().contains("Linked Hardcore owns"), "Conflict explains the fix");
            }
            helper.assertFalse(ManhuntNetwork.enabled(f.server), "Rejected bridge remains disabled");
        }
        helper.succeed();
    }

    @GameTest
    public void idleHookCommitsTheDeathBeforeReturningPermission(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var player = f.player();
            helper.assertTrue(LinkedHardcoreCompat.allowDeathReport(player), "Ordinary death is permitted");
            helper.assertValueEqual(f.deathFrames(), 0, "The send body has not run");
            helper.assertFalse(ManhuntService.start(f.server, player), "An idle death blocks starts before the proxy replies");
            helper.assertTrue(pending(messenger()).containsKey(player.getUUID()),
                    "Even outside a hunt, permission requires the durable death identity first");
        }
        helper.succeed();
    }

    @GameTest
    public void selectedIdleDeathIsCommittedAndSentOnTick(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var player = f.player();
            ServerLivingEntityEvents.AFTER_DEATH.invoker().afterDeath(player, player.damageSources().generic());
            helper.assertTrue(f.state.linkedTransferPending(), "Idle death closes the source");
            helper.assertTrue(pending(messenger()).containsKey(player.getUUID()), "Idle death persisted before tick");
            net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents.END_SERVER_TICK.invoker().onEndTick(f.server);
            helper.assertValueEqual(f.deathFrames(), 1, "Idle death is sent once");
        }
        helper.succeed();
    }

    @GameTest
    public void idleDeathReportsRetainOrdinaryLinkedHardcoreBehavior(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var player = f.player();
            var messenger = liveMessenger();
            report(messenger, player);
            helper.assertTrue(pending(messenger).containsKey(player.getUUID()),
                    "Outside a hunt the companion retains its ordinary linked life pool");
        }
        helper.succeed();
    }

    @GameTest
    public void manualStopAndVictoryDoNotManufactureDeaths(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            helper.assertTrue(ManhuntService.stop(f.server), "Manual stop ends the hunt locally");
            helper.assertFalse(f.state.linkedTransferPending(), "Manual stop does not request a linked death transfer");
            helper.assertTrue(ManhuntService.start(f.server, runner), "Another local hunt can start after stop");
            helper.assertTrue(ManhuntService.finish(f.server, "runner_won"), "Runner victory ends the hunt");
            var saved = readState(f.server);
            helper.assertTrue(saved.linkedTransferPending() && saved.linkedDeathGeneration().isPresent(),
                    "Victory durably closes the source with generation proof");
            f.state.restoreNetworkCheckpoint(saved);
            LinkedHardcoreCompat.validateRecovery(f.server);
            helper.assertFalse(ManhuntService.start(f.server, runner), "Victory cannot reopen the old world");
            helper.assertFalse(LinkedHardcoreCompat.allowDeathReport(runner), "No death after victory");
            helper.assertTrue(pending(messenger()).isEmpty(), "No fabricated death in the durable outbox");
            var restarted = messenger();
            invoke(restarted, "checkPendingAcks", MinecraftServer.class, f.server);
            var frames = f.linkedFrames();
            helper.assertValueEqual(frames.size(), 1, "Recovered victory produces just one event");
            var frame = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.wrappedBuffer(frames.getFirst()));
            try {
                helper.assertValueEqual(frame.readUnsignedByte(), (short) 0x0b, "Non-death victory frame");
                helper.assertValueEqual(frame.readUUID(), runner.getUUID(), "Victory belongs to the runner");
                helper.assertValueEqual(frame.readUtf(), saved.linkedDeathGeneration().orElseThrow(), "Correct generation");
            } finally { frame.release(); }
        }
        helper.succeed();
    }

    @GameTest
    public void previousDragonCannotWinAgain(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            var dragon = new EnderDragon(EntityTypes.ENDER_DRAGON, helper.getLevel());
            try {
                ManhuntService.start(f.server, runner);
                dragon.setLastHurtByPlayer(runner, 100);
                dragon.getPhaseManager().setPhase(EnderDragonPhase.DYING);
                dragon.setHealth(1);
                helper.assertTrue(ManhuntService.runnerDefeatedDragon(f.server, dragon), "The credited runner wins");
                helper.assertFalse(ManhuntService.runnerDefeatedDragon(f.server, dragon), "Only one victory per defeat");
                helper.assertFalse(ManhuntService.start(f.server, runner), "A linked win closes this generation");
                var sender = liveMessenger();
                acknowledge(sender, f.server, 0x0a, runner.getUUID(), generation);
                acknowledge(sender, f.server, 0x0c, runner.getUUID(), "unrelated");
                var restarted = messenger();
                invoke(restarted, "checkPendingAcks", MinecraftServer.class, f.server);
                var frames = f.linkedFrames();
                helper.assertTrue(frames.size() == 1 && frames.getFirst()[0] == 0x0b,
                        "A death ACK or a stale victory ACK cannot clear a victory");
                acknowledge(restarted, f.server, 0x0c, runner.getUUID(), generation);
                invoke(messenger(), "checkPendingAcks", MinecraftServer.class, f.server);
                helper.assertTrue(f.linkedFrames().isEmpty(), "A matching victory ACK survives restart");
                helper.assertTrue(f.state.linkedTransferPending(), "Acknowledgement cannot reopen this world");
            } finally {
                dragon.discard();
            }
        }
        helper.succeed();
    }

    @GameTest public void commandsAndInitialCompasses(GameTestHelper helper) throws Exception {
        new ManhuntGameTests().startCommandGivesEveryOtherPlayerSnapshot(helper);
    }
    @GameTest public void minuteSnapshots(GameTestHelper helper) {
        new ManhuntGameTests().locationChangesOnlyAtMinuteBoundary(helper);
    }
    @GameTest public void lateHuntersAndReplacementCompasses(GameTestHelper helper) throws Exception {
        new ManhuntGameTests().replacementAndLateJoinUseStoredLocation(helper);
    }
    @GameTest
    public void victoryWriteFailureKeepsHuntOpen(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var runner = f.player();
            ManhuntService.start(f.server, runner);
            var sender = liveMessenger();
            var file = journal;
            Files.createDirectory(file);
            try {
                ManhuntService.finish(f.server, "runner_won");
                throw helper.assertionException("Victory accepted without durable completion");
            } catch (IllegalStateException expected) {
                helper.assertTrue(f.state.hunt().isPresent() && !f.state.linkedTransferPending(),
                        "Failure cannot commit the victory latch");
                helper.assertValueEqual(f.linkedFrames().size(), 0, "Failed write sends no event");
            } finally { Files.delete(file); }
            helper.assertTrue(pending(sender).isEmpty(), "No fallback death");
            // A journal failure suspends admission until the companion's next one-second check.
            now += 1000;
            invoke(countdown, "tick", MinecraftServer.class, f.server);
            helper.assertTrue(ManhuntService.finish(f.server, "runner_won"), "Victory can retry after storage recovery");
            invoke(messenger(), "checkPendingAcks", MinecraftServer.class, f.server);
            var frames = f.linkedFrames();
            helper.assertValueEqual(frames.size(), 1, "Exactly one recovered victory");
            helper.assertTrue(frames.getFirst()[0] == 0x0b, "Retry preserves victory instead of death");
        }
        helper.succeed();
    }

    @GameTest
    public void linkedRotationPersistsAcrossAbortRestartAndNewWorld(GameTestHelper helper) throws Exception {
        try (var f = new ManhuntGameTests.Fixture(helper, true)) {
            var first = f.player();
            LinkedRotation.autoStart(f.server);
            helper.assertTrue(f.state.hunt().isEmpty(), "One player must wait");
            var second = f.player();
            second.setGameMode(GameType.SPECTATOR);
            LinkedRotation.autoStart(f.server);
            helper.assertTrue(f.state.hunt().isEmpty(), "Spectators do not count");
            second.setGameMode(GameType.SURVIVAL);
            LinkedRotation.autoStart(f.server);
            var hunt = f.state.hunt().orElseThrow();
            helper.assertValueEqual(readState(f.server).hunt().orElseThrow(), hunt, "Start saved before autosave");
            var history = LinkedRotation.directory(f.server.getServerDirectory().toAbsolutePath().normalize())
                    .resolve("linked-runners.json");
            String recorded = Files.readString(history);
            f.state.restoreNetworkCheckpoint(readState(f.server));
            ManhuntService.onServerStarted(f.server);
            helper.assertValueEqual(Files.readString(history), recorded, "Restart does not count a second turn");
            ManhuntService.stop(f.server);
            f.state.restoreNetworkCheckpoint(readState(f.server));
            LinkedRotation.autoStart(f.server);
            helper.assertTrue(f.state.hunt().isEmpty() && !f.state.linkedTransferPending(),
                    "Abort remains local and prevents automatic restart");
            f.state.restoreNetworkCheckpoint(new ManhuntState());
            LinkedRotation.autoStart(f.server);
            var next = f.state.hunt().orElseThrow().runnerId();
            helper.assertValueEqual(next, hunt.runnerId().equals(first.getUUID()) ? second.getUUID() : first.getUUID(),
                    "Next world excludes the preceding runner");
            var third = f.player();
            f.state.restoreNetworkCheckpoint(new ManhuntState());
            LinkedRotation.autoStart(f.server);
            helper.assertTrue(f.state.isRunner(third), "Prefer the player with fewer turns");
        }
        helper.succeed();
    }

    @GameTest public void dyingDragonAtStartRemainsExcludedAfterReload(GameTestHelper helper) {
        new ManhuntGameTests().dragonAlreadyDyingBeforeStartCannotWinHunt(helper);
    }

    private static ManhuntState readState(MinecraftServer server) throws Exception {
        var nativeFile = net.minecraft.world.level.dimension.DimensionType.getStorageFolder(
                net.minecraft.world.level.Level.OVERWORLD,
                server.getWorldPath(net.minecraft.world.level.storage.LevelResource.ROOT))
                .resolve("data/manhunt/state.dat");
        var tag = net.minecraft.nbt.NbtIo.readCompressed(nativeFile, net.minecraft.nbt.NbtAccounter.unlimitedHeap());
        return ManhuntState.CODEC.parse(net.minecraft.nbt.NbtOps.INSTANCE,
                tag.getCompoundOrEmpty("data")).getOrThrow();
    }

    // The companion retains the first terminal event even after ACK. Give each
    // synchronous GameTest its own real sender and journal, including restart probes.
    private static Path journal;
    private static String generation;
    private static String run;
    static Object countdown;
    private static long now;

    private static java.lang.reflect.Field messengerField() throws ReflectiveOperationException {
        var field = Class.forName("dev.linkedhardcore.fabric.LinkedHardcoreMod").getDeclaredField("messenger");
        field.setAccessible(true);
        return field;
    }

    private static Object liveMessenger() throws ReflectiveOperationException {
        return messengerField().get(null);
    }

    static Object installGeneration(MinecraftServer server) {
        try {
            Object original = liveMessenger();
            generation = UUID.randomUUID().toString();
            journal = Files.createTempDirectory(server.getServerDirectory(), "linked-generation-").resolve("death-outbox.json");
            run = UUID.randomUUID().toString();
            var world = new JsonObject();
            world.addProperty("schemaVersion", 2);
            world.addProperty("serverId", "manhunt-test");
            world.addProperty("generationId", generation);
            world.addProperty("runId", run);
            world.addProperty("used", false);
            world.addProperty("ended", false);
            Files.writeString(journal.resolveSibling("world-generation.json"), world.toString());
            assignment("ACTIVE", null);
            var sender = messenger();
            var countdownType = Class.forName("dev.linkedhardcore.fabric.death.TransferCountdown");
            var notifier = Class.forName("dev.linkedhardcore.fabric.death.TransferReadyNotifier");
            var config = config();
            var writer = Class.forName("dev.linkedhardcore.fabric.status.StatusFileWriter");
            var status = writer.getConstructor(String.class, Path.class).newInstance("manhunt-test", journal.getParent());
            writer.getMethod("setInstalledModifiers", Set.class).invoke(status, Set.of("manhunt"));
            now = 0;
            LongSupplier clock = () -> now;
            countdown = countdownType.getConstructor(config.getClass(), notifier, writer, LongSupplier.class)
                    .newInstance(config, sender, status, clock);
            sender.getClass().getMethod("setTransferCountdown", countdownType).invoke(sender, countdown);
            invoke(countdown, "serverStarted", MinecraftServer.class, server);
            messengerField().set(null, sender);
            return original;
        } catch (Exception e) {
            throw new IllegalStateException("Cannot isolate Linked Hardcore test generation", e);
        }
    }

    static void restoreMessenger(Object original) {
        try {
            messengerField().set(null, original);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    private static Object config() throws Exception {
        return Class.forName("dev.linkedhardcore.fabric.config.ModConfig")
                .getConstructor(String.class, int.class, int.class).newInstance("manhunt-test", 10, 0);
    }

    private static Object messenger() throws Exception {
        var config = config();
        String id = generation;
        java.util.function.Supplier<String> identity = () -> id;
        java.util.function.LongSupplier clock = System::currentTimeMillis;
        return Class.forName("dev.linkedhardcore.fabric.net.ProxyMessenger")
                .getConstructor(config.getClass(), java.util.function.Supplier.class,
                        java.util.function.LongSupplier.class, Path.class).newInstance(config, identity, clock, journal);
    }

    private static void report(Object messenger, ServerPlayer player) throws Exception {
        invoke(messenger, "sendPlayerDied", ServerPlayer.class, player);
    }

    private static Map<UUID, Object> pending(Object messenger) throws Exception {
        var field = messenger.getClass().getDeclaredField("outbox");
        field.setAccessible(true);
        var outbox = field.get(messenger);
        var deaths = (java.util.List<?>) outbox.getClass().getMethod("pending").invoke(outbox);
        Map<UUID, Object> result = new java.util.HashMap<>();
        for (var death : deaths) {
            result.put((UUID) death.getClass().getMethod("playerUuid").invoke(death), death);
        }
        return result;
    }

    private static void acknowledgeDeaths(MinecraftServer server) throws Exception {
        var messenger = liveMessenger();
        for (var death : pending(messenger).values()) {
            var player = (UUID) death.getClass().getMethod("playerUuid").invoke(death);
            var generation = (String) death.getClass().getMethod("generationId").invoke(death);
            acknowledge(messenger, server, 0x0a, player, generation);
        }
    }

    private static void acknowledge(Object sender, MinecraftServer server, int opcode, UUID player, String id)
            throws Exception {
        var buf = new net.minecraft.network.FriendlyByteBuf(io.netty.buffer.Unpooled.buffer());
        try {
            buf.writeByte(opcode);
            buf.writeUUID(player);
            buf.writeUtf(id);
            byte[] frame = new byte[buf.readableBytes()];
            buf.readBytes(frame);
            inbound(sender, server, frame);
        } finally { buf.release(); }
    }

    private static void inbound(Object sender, MinecraftServer server, byte[] frame) throws Exception {
        var method = sender.getClass().getDeclaredMethod("handleInbound", MinecraftServer.class, byte[].class);
        method.setAccessible(true);
        method.invoke(sender, server, frame);
    }

    static void assignment(String state, UUID token) throws Exception {
        var assignment = new JsonObject();
        assignment.addProperty("protocolVersion", 5);
        assignment.addProperty("generationId", generation);
        assignment.addProperty("runId", run);
        assignment.addProperty("modifier", LinkedHardcoreCompat.active() ? "manhunt" : "none");
        assignment.addProperty("state", state);
        if (token != null) assignment.addProperty("transferToken", token.toString());
        Files.writeString(journal.resolveSibling("modifier.json"), assignment.toString());
    }

    static UUID startTransfer(MinecraftServer server) throws Exception {
        var token = UUID.randomUUID();
        assignment("ENDED", token);
        prepareFrame(server, token);
        return token;
    }

    private static void prepareFrame(MinecraftServer server, UUID token) throws Exception {
        var frame = java.nio.ByteBuffer.allocate(17).put((byte) 0x0d)
                .putLong(token.getMostSignificantBits()).putLong(token.getLeastSignificantBits()).array();
        inbound(liveMessenger(), server, frame);
    }

    static void invoke(Object target, String method, Class<?> argumentType, Object argument) throws Exception {
        target.getClass().getMethod(method, argumentType).invoke(target, argument);
    }
}
