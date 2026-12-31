package com.evanchubbuck.manhunt.velocity;

import com.evanchubbuck.manhunt.network.NetworkFiles;
import com.evanchubbuck.manhunt.network.NetworkFiles.Phase;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.player.ServerConnectedEvent;
import com.velocitypowered.api.event.player.ServerPostConnectEvent;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.ConnectionRequestBuilder;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import com.velocitypowered.api.proxy.server.ServerInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;

import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RotationCoordinatorTest {
    @TempDir Path temporary;
    private static final long NOW = 100_000;

    @Test
    void failedConnectionIsRetriedAndOccupiedSourceNeverResets() throws Exception {
        Fixture fixture = new Fixture();
        Player previous = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        fixture.completed("a", previous.getUniqueId(), 2);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        assertTrue(Files.exists(fixture.file("b", "reservation.json")));
        assertFalse(coordinator.canStartManually());
        assertEquals("b", coordinator.route().orElseThrow().getServerInfo().getName());
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));

        fixture.complete(previous, true, true);
        fixture.complete(hunter, false, false);
        fixture.completed("a", previous.getUniqueId(), 1);
        fixture.ready("b", 1);
        fixture.newAttempt(hunter);
        coordinator.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));

        fixture.complete(hunter, true, true);
        fixture.completed("a", previous.getUniqueId(), 0);
        fixture.ready("b", 2);
        coordinator.tick();
        assertEquals(fixture.worlds.get("a"), NetworkFiles.readReset(fixture.file("a", "reset.request.json"))
                .orElseThrow().worldId());
        var next = NetworkFiles.readStart(fixture.file("b", "start.request.json")).orElseThrow();
        assertEquals(hunter.getUniqueId(), next.runnerId());
        assertEquals(fixture.worlds.get("b"), next.worldId());
    }

    @Test
    void successfulFutureWithoutEmptySourceDoesNotAuthorizeReset() throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 1);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        fixture.complete(runner, true, false); // Result alone cannot prove evacuation.
        fixture.completed("a", runner.getUniqueId(), 0); // Nor can an incorrect backend count.
        coordinator.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failedTransferRemainsRequiredAfterDisconnectAndProxyRestart(boolean restart) throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 2);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        fixture.complete(runner, true, true);
        fixture.complete(hunter, false, false);
        fixture.players.remove(hunter);
        fixture.members.get("a").remove(hunter);
        fixture.completed("a", runner.getUniqueId(), 0);
        fixture.ready("b", 1);

        if (restart) coordinator = fixture.controller();
        coordinator.tick();
        coordinator.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")),
                "Disconnecting cannot erase a failed transfer obligation");
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));

        // A reconnect into the reserved world confirms the outstanding arrival.
        fixture.playerBackends.get(hunter.getUniqueId()).set("b");
        fixture.players.add(hunter);
        fixture.members.get("b").add(hunter);
        fixture.ready("b", 2);
        coordinator.tick();
        coordinator.tick();
        assertTrue(Files.exists(fixture.file("a", "reset.request.json")));
        assertTrue(Files.exists(fixture.file("b", "start.request.json")));
    }

    @Test
    void proxyRestartDuringTransferCannotForgetOfflineParticipant() throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 2);
        fixture.ready("b", 0);
        fixture.controller().tick(); // Neither connection future has completed before the crash.
        fixture.players.clear();
        fixture.members.get("a").clear();
        fixture.completed("a", runner.getUniqueId(), 0);
        RotationCoordinator restored = fixture.controller();
        restored.tick();
        restored.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
    }

    @Test
    void confirmedArrivalSurvivesDisconnectBeforeOtherTransfersFinish() throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 2);
        fixture.ready("b", 0);
        fixture.controller().tick();
        fixture.complete(runner, true, true);
        fixture.players.remove(runner);
        fixture.members.get("b").remove(runner);
        fixture.players.remove(hunter);
        fixture.members.get("a").remove(hunter);
        fixture.completed("a", runner.getUniqueId(), 0);

        RotationCoordinator restored = fixture.controller();
        restored.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        fixture.playerBackends.get(hunter.getUniqueId()).set("b");
        fixture.players.add(hunter);
        fixture.members.get("b").add(hunter);
        fixture.ready("b", 1);
        restored.tick();
        restored.tick();
        assertTrue(Files.exists(fixture.file("a", "reset.request.json")),
                "The runner's durable arrival remains satisfied while offline");
        assertFalse(Files.exists(fixture.file("b", "start.request.json")), "One player cannot auto-start");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void successfulArrivalDuringHeartbeatGapSurvivesDisconnectAndRestart(boolean missingStatus) throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        Player otherHunter = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 3);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();

        if (missingStatus) Files.delete(fixture.file("b", "status.json"));
        else fixture.write("b", Phase.READY, null, 0, NOW - 10_000);
        fixture.complete(runner, true, true);
        fixture.players.remove(runner);
        fixture.members.get("b").remove(runner);
        fixture.complete(hunter, true, true);
        fixture.complete(otherHunter, true, true);
        fixture.completed("a", runner.getUniqueId(), 0);

        RotationCoordinator restored = fixture.controller();
        restored.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));

        fixture.ready("b", 2);
        restored.tick();
        restored.tick();
        assertTrue(Files.exists(fixture.file("a", "reset.request.json")),
                "The runner's successful arrival remains valid once the reserved world is verified");
        assertTrue(Files.exists(fixture.file("b", "start.request.json")));
    }

    @Test
    void differentDestinationGenerationInvalidatesUnverifiedArrival() throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 1);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();

        Files.delete(fixture.file("b", "status.json"));
        fixture.complete(runner, true, true);
        fixture.players.remove(runner);
        fixture.members.get("b").remove(runner);
        fixture.completed("a", runner.getUniqueId(), 0);
        assertTrue(new ControllerStore(fixture.statePath).load().transition.unverifiedArrivals
                .contains(runner.getUniqueId()));

        UUID reservedWorld = fixture.worlds.put("b", UUID.randomUUID());
        fixture.ready("b", 0);
        coordinator.tick();
        fixture.worlds.put("b", reservedWorld);
        fixture.ready("b", 0);
        coordinator.tick();
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")),
                "Evidence from the heartbeat gap cannot be reused after observing another world");
    }

    @Test
    void staleDestinationAndChangedGenerationCannotBeUsed() throws Exception {
        Fixture fixture = new Fixture();
        Player runner = fixture.addPlayer("a");
        fixture.completed("a", runner.getUniqueId(), 1);
        fixture.write("b", Phase.READY, null, 0, NOW - 10_000);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        assertTrue(coordinator.route().isEmpty());
        assertFalse(Files.exists(fixture.file("b", "reservation.json")));
        fixture.ready("b", 0);
        coordinator.tick();
        fixture.worlds.put("b", UUID.randomUUID());
        fixture.ready("b", 0);
        fixture.complete(runner, true, true);
        fixture.completed("a", runner.getUniqueId(), 0);
        coordinator.tick();
        assertTrue(coordinator.route().isEmpty());
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
    }

    @Test
    void proxyRestartPreservesNextRunAndRunnerSelectionUntilBackendAccepts() throws Exception {
        Fixture fixture = new Fixture();
        Player previous = fixture.addPlayer("a"), hunter = fixture.addPlayer("a");
        fixture.completed("a", previous.getUniqueId(), 2);
        fixture.ready("b", 0);
        RotationCoordinator first = fixture.controller();
        first.tick();
        fixture.complete(previous, true, true);
        fixture.complete(hunter, true, true);
        fixture.completed("a", previous.getUniqueId(), 0);
        fixture.ready("b", 2);
        first.tick();
        var request = NetworkFiles.readStart(fixture.file("b", "start.request.json")).orElseThrow();
        Files.delete(fixture.file("b", "start.request.json"));
        RotationCoordinator restored = fixture.controller();
        restored.tick();
        assertEquals(request, NetworkFiles.readStart(fixture.file("b", "start.request.json")).orElseThrow());
        fixture.runs.put("b", request.runId());
        fixture.write("b", Phase.RUNNING, request.runnerId(), 2, NOW);
        restored.tick();
        assertFalse(Files.exists(fixture.file("b", "reservation.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
        var persisted = new ControllerStore(fixture.statePath).load();
        assertNull(persisted.transition);
        assertEquals(1, persisted.selections.get(previous.getUniqueId()));
        assertEquals(1, persisted.selections.get(hunter.getUniqueId()));
        assertEquals("b", fixture.controllerRoute().getServerInfo().getName());
    }

    @Test
    void emptyCompletionRotatesButWaitsForTwoPlayersBeforeAutomaticStart() throws Exception {
        Fixture fixture = new Fixture();
        fixture.completed("a", UUID.randomUUID(), 0);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        coordinator.tick();
        assertTrue(Files.exists(fixture.file("a", "reset.request.json")));
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
        fixture.addPlayer("b");
        fixture.ready("b", 1);
        coordinator.tick();
        assertFalse(Files.exists(fixture.file("b", "start.request.json")));
        fixture.addPlayer("b");
        fixture.ready("b", 2);
        coordinator.tick();
        assertTrue(Files.exists(fixture.file("b", "start.request.json")));
    }

    @Test
    void rebootWithSameWorldContinuesButDifferentWorldCannotReplaceActiveHunt() throws Exception {
        Fixture fixture = new Fixture();
        UUID runner = UUID.randomUUID();
        fixture.write("a", Phase.RUNNING, runner, 0, NOW);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        fixture.boots.put("a", UUID.randomUUID());
        fixture.write("a", Phase.RUNNING, runner, 0, NOW);
        coordinator.tick();
        assertEquals("a", coordinator.route().orElseThrow().getServerInfo().getName());
        fixture.worlds.put("a", UUID.randomUUID());
        fixture.write("a", Phase.RUNNING, runner, 0, NOW);
        coordinator.tick();
        assertTrue(coordinator.route().isEmpty());
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
    }

    @Test
    void lateStartAcknowledgementAfterRunnerDisconnectAndReselectionSurvivesProxyRestart() throws Exception {
        Fixture fixture = new Fixture();
        Player previous = fixture.addPlayer("a"), firstHunter = fixture.addPlayer("a"), secondHunter = fixture.addPlayer("a");
        fixture.completed("a", previous.getUniqueId(), 3);
        fixture.ready("b", 0);
        RotationCoordinator coordinator = fixture.controller();
        coordinator.tick();
        for (Player player : List.copyOf(fixture.players)) fixture.complete(player, true, true);
        fixture.completed("a", previous.getUniqueId(), 0);
        fixture.ready("b", 3);
        coordinator.tick();
        var originalRequest = NetworkFiles.readStart(fixture.file("b", "start.request.json")).orElseThrow();
        assertNotEquals(previous.getUniqueId(), originalRequest.runnerId());
        Player acceptedRunner = List.of(firstHunter, secondHunter).stream()
                .filter(player -> player.getUniqueId().equals(originalRequest.runnerId())).findFirst().orElseThrow();

        // Fabric accepted the original request but has not published its durable RUNNING heartbeat yet.
        fixture.players.remove(acceptedRunner);
        fixture.members.get("b").remove(acceptedRunner);
        fixture.ready("b", 2);
        coordinator.tick();
        var replacement = NetworkFiles.readStart(fixture.file("b", "start.request.json")).orElseThrow();
        assertEquals(originalRequest.runId(), replacement.runId());
        assertNotEquals(originalRequest.runnerId(), replacement.runnerId());
        assertNotEquals(previous.getUniqueId(), replacement.runnerId());

        // The original acceptance arrives after replacement and a proxy restart.
        fixture.runs.put("b", originalRequest.runId());
        fixture.write("b", Phase.RUNNING, originalRequest.runnerId(), 2, NOW);
        RotationCoordinator restored = fixture.controller();
        restored.tick();
        assertEquals("b", restored.route().orElseThrow().getServerInfo().getName());
        var persisted = new ControllerStore(fixture.statePath).load();
        assertNull(persisted.transition);
        assertEquals(1, persisted.selections.get(originalRequest.runnerId()));
        assertEquals(0, persisted.selections.getOrDefault(replacement.runnerId(), 0));
        assertEquals(originalRequest.runnerId(), persisted.previousRunner);
        restored.tick();
        assertEquals(1, new ControllerStore(fixture.statePath).load().selections.get(originalRequest.runnerId()));
    }

    @Test
    void routingAndConnectionCompletionsDoNotWaitForJournalMonitor() throws Exception {
        var fixture = new Fixture();
        var runner = fixture.addPlayer("a");
        var id = runner.getUniqueId();
        fixture.completed("a", id, 1);
        fixture.ready("b", 0);
        var coordinator = fixture.controller();
        coordinator.tick();
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        when(result.getAttemptedConnection()).thenReturn(fixture.servers.get("b"));
        synchronized (coordinator) {
            var route = CompletableFuture.supplyAsync(coordinator::route);
            var session = activePlayer();
            when(session.getUniqueId()).thenReturn(UUID.randomUUID());
            var target = fixture.servers.get("b");
            var login = CompletableFuture.runAsync(() -> {
                var event = new ServerPreConnectEvent(session, target, null);
                coordinator.admit(event);
                assertTrue(event.getResult().isAllowed());
                coordinator.connected(session, target);
                coordinator.disconnected(session);
            });
            login.get(2, java.util.concurrent.TimeUnit.SECONDS);
            var arrival = CompletableFuture.supplyAsync(() -> fixture.pending.get(id).complete(result));
            assertEquals(fixture.servers.get("b"), route.get(2, java.util.concurrent.TimeUnit.SECONDS).orElseThrow());
            assertTrue(arrival.get(2, java.util.concurrent.TimeUnit.SECONDS));
        }
        coordinator.drain();
        assertTrue(new ControllerStore(fixture.statePath).load().transition.confirmedArrivals.contains(id));
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
        coordinator.close();
    }

    @Test
    void timedOutConnectionRetriesAndLateSuccessCannotReleaseSource() throws Exception {
        var fixture = new Fixture();
        var runner = fixture.addPlayer("a");
        var id = runner.getUniqueId();
        fixture.completed("a", id, 1);
        fixture.ready("b", 0);
        var coordinator = fixture.controller();
        coordinator.tick();
        var stalled = fixture.pending.get(id);
        fixture.newAttempt(runner);
        fixture.now += 31_000;
        fixture.write("a", Phase.COMPLETED, id, 1, fixture.now);
        fixture.write("b", Phase.READY, null, 0, fixture.now);
        coordinator.tick();
        verify(runner, times(2)).createConnectionRequest(fixture.servers.get("b"));
        var result = mock(ConnectionRequestBuilder.Result.class);
        when(result.isSuccessful()).thenReturn(true);
        when(result.getAttemptedConnection()).thenReturn(fixture.servers.get("b"));
        stalled.complete(result);
        coordinator.drain();
        assertTrue(new ControllerStore(fixture.statePath).load().transition.confirmedArrivals.isEmpty());
        assertFalse(Files.exists(fixture.file("a", "reset.request.json")));
    }

    @Test
    void preConnectPreservesDenialsAndOnlyHoldsRealAdmissions() throws Exception {
        Fixture f = new Fixture();
        f.ready("a", 0);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        Player denied = activePlayer();
        var event = new ServerPreConnectEvent(denied, f.servers.get("b"), null);
        event.setResult(ServerPreConnectEvent.ServerResult.denied());
        c.admit(event);
        assertFalse(event.getResult().isAllowed());
        Player pending = activePlayer();
        var allowed = new ServerPreConnectEvent(pending, f.servers.get("b"), null);
        c.admit(allowed);
        assertEquals(f.servers.get("a"), allowed.getResult().getServer().orElseThrow());
        f.completed("a", UUID.randomUUID(), 0);
        c.tick();
        c.rejected(pending, f.servers.get("b"));
        c.tick();
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
        c.rejected(pending, f.servers.get("a"));
        c.tick();
        assertTrue(Files.exists(f.file("a", "reset.request.json")));
    }

    @Test
    void delayedLoginBlocksStartAndResetUntilItsOwnArrival() throws Exception {
        Fixture f = new Fixture();
        Player runner = f.addPlayer("a"), hunter = f.addPlayer("a"), late = f.addPlayer("a");
        f.players.remove(late);
        f.members.get("a").remove(late);
        f.write("a", Phase.RUNNING, runner.getUniqueId(), 2, NOW);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        var source = late.getCurrentServer();
        when(late.getCurrentServer()).thenReturn(Optional.empty());
        c.admit(new ServerPreConnectEvent(late, f.servers.get("a"), null));
        when(late.getCurrentServer()).thenReturn(source);
        f.completed("a", runner.getUniqueId(), 2);
        c.tick();
        f.complete(runner, true, true);
        f.complete(hunter, true, true);
        f.completed("a", runner.getUniqueId(), 0);
        f.ready("b", 2);
        c.tick();
        c.tick();
        assertFalse(Files.exists(f.file("b", "start.request.json")));
        assertFalse(Files.exists(f.file("a", "reset.request.json")));

        f.dispatch(c, new ServerPostConnectEvent(late, null));
        assertTrue(new ControllerStore(f.statePath).load().transition.requiredParticipants.contains(late.getUniqueId()));
        f.players.add(late);
        f.members.get("a").add(late);
        c.tick();
        verify(late).createConnectionRequest(f.servers.get("b"));
        assertFalse(Files.exists(f.file("b", "start.request.json")));
        f.complete(late, true, true);
        f.ready("b", 3);
        c.tick();
        assertTrue(Files.exists(f.file("b", "start.request.json")));
        assertTrue(Files.exists(f.file("a", "reset.request.json")));
    }

    @Test
    void occupancyAfterLastFutureReopensEvacuationBeforeRunnerSelection() throws Exception {
        Fixture f = new Fixture();
        Player runner = f.addPlayer("a"), hunter = f.addPlayer("a");
        f.completed("a", runner.getUniqueId(), 2);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        f.complete(runner, true, true);
        f.complete(hunter, true, true);
        var late = f.addPlayer("a");
        f.completed("a", runner.getUniqueId(), 1);
        f.ready("b", 2);
        c.tick();
        verify(late).createConnectionRequest(f.servers.get("b"));
        assertFalse(Files.exists(f.file("b", "start.request.json")));
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void briefReconnectDuringAnotherTransferSurvivesRestartOnlyForReservedWorld(boolean wrongWorld) throws Exception {
        Fixture f = new Fixture();
        Player runner = f.addPlayer("a"), hunter = f.addPlayer("a");
        f.completed("a", runner.getUniqueId(), 2);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        f.complete(hunter, false, false);
        f.players.remove(hunter);
        f.members.get("a").remove(hunter);
        UUID world = f.worlds.get("b");
        if (wrongWorld) f.worlds.put("b", UUID.randomUUID());
        f.ready("b", 1);
        // The reconnect completes and leaves entirely between coordinator polls.
        var session = activePlayer();
        UUID hunterId = hunter.getUniqueId();
        when(session.getUniqueId()).thenReturn(hunterId);
        c.admit(new ServerPreConnectEvent(session, f.servers.get("b"), null));
        var connected = mock(ServerConnection.class);
        when(connected.getServer()).thenReturn(f.servers.get("b"));
        when(session.getCurrentServer()).thenReturn(Optional.of(connected));
        f.dispatch(c, new ServerPostConnectEvent(session, null));
        c.disconnected(session);
        f.worlds.put("b", world);
        f.ready("b", 0);
        f.complete(runner, true, true);
        f.completed("a", runner.getUniqueId(), 0);
        f.ready("b", 1);
        var restored = f.controller();
        restored.tick();
        assertEquals(!wrongWorld, Files.exists(f.file("a", "reset.request.json")));
        assertFalse(Files.exists(f.file("b", "start.request.json")));
    }

    @Test
    void cancelledLoginCannotBlockEvacuationOrCancelAnotherSession() throws Exception {
        Fixture f = new Fixture();
        f.ready("a", 0);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        Player old = mock(Player.class), current = activePlayer();
        UUID id = UUID.randomUUID();
        when(old.getUniqueId()).thenReturn(id);
        when(current.getUniqueId()).thenReturn(id);
        c.admit(new ServerPreConnectEvent(current, f.servers.get("a"), null));
        c.disconnected(old);
        var delayed = new ServerPreConnectEvent(old, f.servers.get("a"), null);
        c.admit(delayed);
        assertFalse(delayed.getResult().isAllowed());
        f.completed("a", id, 0);
        c.tick();
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
        c.disconnected(current);
        c.tick();
        assertTrue(Files.exists(f.file("a", "reset.request.json")));
    }

    private static Player activePlayer() {
        var player = mock(Player.class);
        when(player.isActive()).thenReturn(true);
        return player;
    }

    @Test
    void connectedEventBeforeFailedLoginIsNotProofOfArrival() throws Exception {
        Fixture f = new Fixture();
        Player runner = f.addPlayer("a"), hunter = f.addPlayer("a");
        f.completed("a", runner.getUniqueId(), 2);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        f.complete(runner, true, true);
        f.dispatch(c, new ServerConnectedEvent(hunter, f.servers.get("b"), f.servers.get("a")));
        f.players.remove(hunter);
        f.members.get("a").remove(hunter);
        c.disconnected(hunter);
        f.complete(hunter, false, false);
        f.addPlayer("b");
        f.completed("a", runner.getUniqueId(), 0);
        f.ready("b", 2);
        var restored = f.controller();
        restored.tick();
        restored.tick();
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
        assertFalse(Files.exists(f.file("b", "start.request.json")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void lateSourceDisconnectBeforePostConnectStillRequiresTransfer(boolean disconnectNotified) throws Exception {
        Fixture f = new Fixture();
        f.ready("a", 0);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        Player late = activePlayer();
        UUID id = UUID.randomUUID();
        when(late.getUniqueId()).thenReturn(id);
        c.admit(new ServerPreConnectEvent(late, f.servers.get("a"), null));
        f.completed("a", UUID.randomUUID(), 0);
        c.tick();
        f.addPlayer("b");
        f.addPlayer("b");
        f.ready("b", 2);

        // The source login succeeded and went away before Velocity delivered post-connect.
        var source = mock(ServerConnection.class);
        when(source.getServer()).thenReturn(f.servers.get("a"));
        when(late.getCurrentServer()).thenReturn(Optional.of(source));
        when(late.isActive()).thenReturn(false);
        if (disconnectNotified) c.disconnected(late);
        c.tick();
        c.tick();
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
        assertFalse(Files.exists(f.file("b", "start.request.json")));
        assertTrue(new ControllerStore(f.statePath).load().transition.requiredParticipants.contains(id));

        var replacement = activePlayer();
        when(replacement.getUniqueId()).thenReturn(id);
        c.admit(new ServerPreConnectEvent(replacement, f.servers.get("b"), null));
        var destination = mock(ServerConnection.class);
        when(destination.getServer()).thenReturn(f.servers.get("b"));
        when(replacement.getCurrentServer()).thenReturn(Optional.of(destination));
        f.dispatch(c, new ServerPostConnectEvent(replacement, null));
        f.dispatch(c, new ServerPostConnectEvent(late, null));
        var restored = f.controller();
        restored.tick();
        restored.tick();
        assertTrue(Files.exists(f.file("a", "reset.request.json")));
        assertTrue(Files.exists(f.file("b", "start.request.json")));
    }

    @Test
    void kickRedirectToPreviousServerCountsAsAdmissionUntilInactive() throws Exception {
        Fixture f = new Fixture();
        f.ready("a", 0);
        f.ready("b", 0);
        var c = f.controller();
        c.tick();
        Player fallback = activePlayer();
        var event = new ServerPreConnectEvent(fallback, f.servers.get("b"), f.servers.get("a"));
        c.admit(event);
        assertEquals(f.servers.get("a"), event.getResult().getServer().orElseThrow());
        f.completed("a", UUID.randomUUID(), 0);
        c.tick();
        assertFalse(Files.exists(f.file("a", "reset.request.json")));
        when(fallback.isActive()).thenReturn(false);
        c.tick();
        assertTrue(Files.exists(f.file("a", "reset.request.json")));
    }

    private final class Fixture {
        RotationCoordinator active;
        long now = NOW;
        final ProxyServer proxy = mock(ProxyServer.class);
        final Map<String, RegisteredServer> servers = new LinkedHashMap<>();
        final Map<String, List<Player>> members = new LinkedHashMap<>();
        final Map<UUID, AtomicReference<String>> playerBackends = new LinkedHashMap<>();
        final Map<UUID, CompletableFuture<ConnectionRequestBuilder.Result>> pending = new LinkedHashMap<>();
        final Map<String, UUID> worlds = new LinkedHashMap<>(), boots = new LinkedHashMap<>(), runs = new LinkedHashMap<>();
        final List<Player> players = new ArrayList<>();
        final Path statePath = temporary.resolve("controller-state.json");
        final PluginConfig config;

        Fixture() {
            var backends = new LinkedHashMap<String, PluginConfig.Backend>();
            for (String name : List.of("a", "b")) {
                worlds.put(name, UUID.randomUUID());
                boots.put(name, UUID.randomUUID());
                runs.put(name, UUID.randomUUID());
                RegisteredServer server = mock(RegisteredServer.class);
                servers.put(name, server);
                members.put(name, new ArrayList<>());
                when(server.getServerInfo()).thenReturn(new ServerInfo(name, new InetSocketAddress("localhost", 25565)));
                when(server.getPlayersConnected()).thenAnswer(ignored -> members.get(name));
                when(proxy.getServer(name)).thenReturn(Optional.of(server));
                backends.put(name, new PluginConfig.Backend(name, file(name, "status.json").toString()));
            }
            when(proxy.getAllPlayers()).thenReturn(players);
            config = new PluginConfig(backends, 5, 1);
        }

        Player addPlayer(String backend) {
            Player player = activePlayer();
            UUID id = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(id);
            when(player.getUsername()).thenReturn("Player-" + players.size());
            var current = new AtomicReference<>(backend);
            playerBackends.put(id, current);
            ServerConnection connection = mock(ServerConnection.class);
            when(connection.getServer()).thenAnswer(ignored -> servers.get(current.get()));
            when(connection.getServerInfo()).thenAnswer(ignored -> servers.get(current.get()).getServerInfo());
            when(player.getCurrentServer()).thenReturn(Optional.of(connection));
            ConnectionRequestBuilder builder = mock(ConnectionRequestBuilder.class);
            when(player.createConnectionRequest(servers.get("b"))).thenReturn(builder);
            when(builder.connect()).thenAnswer(ignored -> pending.get(id));
            players.add(player);
            members.get(backend).add(player);
            newAttempt(player);
            return player;
        }

        void newAttempt(Player player) { pending.put(player.getUniqueId(), new CompletableFuture<>()); }

        void complete(Player player, boolean successful, boolean move) {
            if (move) {
                String source = playerBackends.get(player.getUniqueId()).getAndSet("b");
                members.get(source).remove(player);
                members.get("b").add(player);
            }
            var result = mock(ConnectionRequestBuilder.Result.class);
            when(result.isSuccessful()).thenReturn(successful);
            when(result.getAttemptedConnection()).thenReturn(servers.get("b"));
            pending.get(player.getUniqueId()).complete(result);
            active.drain(); // deterministic barrier before simulating a process crash
        }

        Path file(String name, String file) { return temporary.resolve(name).resolve(file); }
        void ready(String name, int count) throws Exception { write(name, Phase.READY, null, count, NOW); }
        void completed(String name, UUID runner, int count) throws Exception { write(name, Phase.COMPLETED, runner, count, NOW); }
        void write(String name, Phase phase, UUID runner, int count, long time) throws Exception {
            NetworkFiles.writeAtomic(file(name, "status.json"), new NetworkFiles.Status(1, name, worlds.get(name), boots.get(name),
                    phase, phase == Phase.READY ? null : runs.get(name), runner,
                    phase == Phase.READY ? null : "Runner", phase == Phase.COMPLETED ? "runner_died" : null, count, time));
        }

        // Exercise the plugin's actual subscriptions, including which event qualifies as success.
        void dispatch(RotationCoordinator coordinator, Object event) throws Exception {
            var plugin = new ManhuntVelocityPlugin(proxy, LoggerFactory.getLogger("test"), temporary);
            var field = ManhuntVelocityPlugin.class.getDeclaredField("coordinator");
            field.setAccessible(true);
            field.set(plugin, coordinator);
            for (var method : ManhuntVelocityPlugin.class.getDeclaredMethods()) {
                if (method.isAnnotationPresent(Subscribe.class) && method.getParameterTypes()[0].isInstance(event)) {
                    method.invoke(plugin, event);
                }
            }
            coordinator.drain(); // Wait for the journal worker before inspecting the durable result.
        }

        RotationCoordinator controller() throws Exception {
            if (active != null) active.close();
            return active = new RotationCoordinator(proxy, config, statePath, LoggerFactory.getLogger("test"), () -> now, new Random(1));
        }
        RegisteredServer controllerRoute() throws Exception {
            RotationCoordinator coordinator = controller();
            coordinator.tick();
            return coordinator.route().orElseThrow();
        }
    }
}
