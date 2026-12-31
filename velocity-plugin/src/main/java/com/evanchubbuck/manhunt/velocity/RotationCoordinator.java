package com.evanchubbuck.manhunt.velocity;

import com.evanchubbuck.manhunt.network.RunnerSelection;
import com.evanchubbuck.manhunt.network.NetworkFiles;
import com.evanchubbuck.manhunt.network.NetworkFiles.Phase;
import com.evanchubbuck.manhunt.network.NetworkFiles.Status;
import com.velocitypowered.api.event.player.ServerPreConnectEvent;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.server.RegisteredServer;
import net.kyori.adventure.text.Component;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;
import java.util.random.RandomGenerator;

/** One durable rotation for all managed players, with no reset until successful evacuation. */
final class RotationCoordinator {
    private final ProxyServer proxy;
    private final PluginConfig config;
    private final Logger logger;
    private final ControllerStore store;
    private final ControllerStore.State state;
    private final LongSupplier clock;
    private final RandomGenerator random;
    private final Map<String, Status> statuses = new LinkedHashMap<>();
    private record Routing(String name, Status status, boolean manual) {}
    private volatile Routing routing;
    private record Arrival(long attempt, UUID player, boolean success) {}
    private final ConcurrentLinkedQueue<Arrival> arrivals = new ConcurrentLinkedQueue<>();
    private final AtomicBoolean queued = new AtomicBoolean();
    private final java.util.concurrent.ScheduledExecutorService writer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("manhunt-arrivals").factory());
    private long attempt;
    private long deadline;
    private int outstanding;
    private boolean failed;
    // A connection can be allowed before completion but land after the last transfer.
    // Track sessions by identity so an old disconnect cannot erase a new login.
    private final Map<Player, Routing> admissions = new IdentityHashMap<>();
    private record Session(UUID player, Routing target) {}
    // Guard both collections together. A successful source login must fence reset
    // from admission until the journal worker has taken responsibility for it.
    private final List<Session> connectedSessions = new ArrayList<>();
    private boolean connecting;
    private boolean halted;
    private long lastNotice;

    RotationCoordinator(ProxyServer proxy, PluginConfig config, Path statePath, Logger logger) throws IOException {
        this(proxy, config, statePath, logger, System::currentTimeMillis, RandomGenerator.getDefault());
    }

    RotationCoordinator(ProxyServer proxy, PluginConfig config, Path statePath, Logger logger,
                        LongSupplier clock, RandomGenerator random) throws IOException {
        this.proxy = proxy;
        this.config = config;
        this.logger = logger;
        this.clock = clock;
        this.random = random;
        this.store = new ControllerStore(statePath);
        this.state = store.load();
        if (state.activeBackend != null && !config.backendServers().containsKey(state.activeBackend)) {
            throw new IOException("Persisted active backend is no longer configured");
        }
        if (state.transition != null && (!config.backendServers().containsKey(state.transition.sourceBackend)
                || (state.transition.destinationBackend != null
                    && !config.backendServers().containsKey(state.transition.destinationBackend)))) {
            throw new IOException("Persisted rotation references a removed backend");
        }
    }

    synchronized void tick() {
        if (halted) return;
        try {
            drain();
            if (halted) return;
            if (connecting && clock.getAsLong() >= deadline) {
                connecting = false;
                attempt++;
            }
            refreshStatuses();
            // Withdraw stale routes immediately. Publish new ones only after reservation.
            var view = routing;
            if (view != null) {
                var fresh = current(view.name, view.status.worldId());
                if (fresh == null || fresh.phase() != view.status.phase()) routing = null;
            }
            establishActiveWorld();
            acknowledgeAutomaticStart();
            detectCompletion();
            synchronized (admissions) {
                for (Player player : new ArrayList<>(admissions.keySet())) {
                    if (!player.isActive()) disconnected(player);
                }
            }
            drainSessions();
            if (halted) return;
            advanceRotation();
            requestSafeResets();
            publishRouting();
        } catch (IOException | RuntimeException exception) {
            halt(exception);
        }
    }

    private void refreshStatuses() {
        statuses.clear();
        config.backendServers().forEach((name, backend) -> NetworkFiles.readStatus(backend.statusPath())
                .filter(status -> backend.serverId().equals(status.serverId()))
                .filter(status -> NetworkFiles.isFresh(status, clock.getAsLong(), config.staleSeconds()))
                .ifPresent(status -> statuses.put(name, status)));
    }

    private void establishActiveWorld() throws IOException {
        if (state.activeBackend != null) return;
        List<String> existingRuns = statuses.entrySet().stream()
                .filter(entry -> entry.getValue().phase() == Phase.RUNNING || entry.getValue().phase() == Phase.COMPLETED)
                .map(Map.Entry::getKey).toList();
        if (existingRuns.size() > 1) throw new IOException("Multiple existing hunts; refusing to choose one to erase");
        String initial = existingRuns.isEmpty() ? statuses.entrySet().stream()
                .filter(entry -> entry.getValue().phase() == Phase.READY && !isRetired(entry.getKey(), entry.getValue().worldId()))
                .map(Map.Entry::getKey).findFirst().orElse(null) : existingRuns.getFirst();
        if (initial != null) {
            state.activeBackend = initial;
            state.activeWorldId = statuses.get(initial).worldId();
            store.save(state);
        }
    }

    private void acknowledgeAutomaticStart() throws IOException {
        var transition = state.transition;
        if (transition == null || !transition.moved) return;
        Status destination = current(transition.destinationBackend, transition.destinationWorldId);
        if (destination == null || (destination.phase() != Phase.RUNNING && destination.phase() != Phase.COMPLETED)) return;
        if (!transition.nextRunId.equals(destination.runId())
                || (!java.util.Objects.equals(transition.selectedRunner, destination.runnerId())
                    && !transition.authorizedRunners.contains(destination.runnerId()))) {
            throw new IOException("Destination started an unexpected hunt while rotation was reserved");
        }
        countRun(destination);
        state.transition = null;
        store.save(state);
        Path control = config.backendServers().get(transition.destinationBackend).statusPath().getParent();
        NetworkFiles.readReservation(control.resolve("reservation.json"))
                .filter(reservation -> reservation.worldId().equals(transition.destinationWorldId)
                        && reservation.runId().equals(transition.nextRunId))
                .ifPresent(reservation -> deleteMailbox(control.resolve("reservation.json")));
        NetworkFiles.readStart(control.resolve("start.request.json"))
                .filter(request -> request.worldId().equals(transition.destinationWorldId)
                        && request.runId().equals(transition.nextRunId))
                .ifPresent(request -> deleteMailbox(control.resolve("start.request.json")));
        logger.info("Manhunt {} started on {} with runner {}", destination.runId(),
                state.activeBackend, destination.runnerName());
    }

    private void detectCompletion() throws IOException {
        if (state.transition != null || state.activeBackend == null) return;
        Status active = current(state.activeBackend, state.activeWorldId);
        if (active == null) return;
        if (active.phase() == Phase.RUNNING) {
            if (!active.runId().equals(state.lastCountedRunId)) {
                countRun(active);
                store.save(state);
            }
        } else if (active.phase() == Phase.COMPLETED) {
            // A very short manual hunt may finish between two polls; count its runner once too.
            countRun(active);
            var transition = new ControllerStore.Transition();
            transition.sourceBackend = state.activeBackend;
            transition.sourceWorldId = active.worldId();
            transition.sourceRunId = active.runId();
            transition.previousRunner = active.runnerId();
            transition.nextRunId = UUID.randomUUID();
            rememberParticipants(transition, List.copyOf(proxy.getAllPlayers()));
            state.transition = transition;
            state.retired.put(state.activeBackend, new ControllerStore.RetiredWorld(active.worldId(), active.runId()));
            store.save(state);
            logger.info("Manhunt {} completed ({}); reserving a fresh world", active.runId(), active.outcome());
        }
    }

    private void countRun(Status status) {
        if (!status.runId().equals(state.lastCountedRunId)) {
            state.selections.put(status.runnerId(), Math.incrementExact(state.count(status.runnerId())));
            state.lastCountedRunId = status.runId();
        }
        state.previousRunner = status.runnerId();
    }

    private void advanceRotation() throws IOException {
        var transition = state.transition;
        if (transition == null) return;
        if (transition.destinationBackend == null) {
            for (var entry : config.backendServers().entrySet()) {
                String name = entry.getKey();
                Status candidate = statuses.get(name);
                if (!name.equals(transition.sourceBackend) && candidate != null && candidate.phase() == Phase.READY
                        && candidate.playerCount() == 0 && !isRetired(name, candidate.worldId()) && serverEmpty(name)) {
                    transition.destinationBackend = name;
                    transition.destinationWorldId = candidate.worldId();
                    store.save(state); // The reservation survives a proxy restart before any player moves.
                    break;
                }
            }
        }
        if (transition.destinationBackend == null) {
            notice("Hunt finished. Waiting for a fresh Manhunt world.");
            return;
        }
        Status destination = current(transition.destinationBackend, transition.destinationWorldId);
        if (destination == null) {
            if (!transition.unverifiedArrivals.isEmpty()) reconcileArrivals(transition, List.of());
            notice("Waiting for the next Manhunt server to become available.");
            return;
        }
        // Also recreate the reservation after a proxy restart or interrupted mailbox write.
        if (destination.phase() == Phase.READY) {
            Path reservationPath = config.backendServers().get(transition.destinationBackend).controlFile("reservation.json");
            var expected = new NetworkFiles.Reservation(NetworkFiles.SCHEMA, transition.destinationWorldId, transition.nextRunId);
            if (NetworkFiles.readReservation(reservationPath).filter(expected::equals).isEmpty()) {
                NetworkFiles.writeAtomic(reservationPath, expected);
            }
        }
        // Recheck actual occupancy before the first automatic start, even if an
        // earlier evacuation finished just before the connection became visible.
        if (transition.moved && transition.selectedRunner == null && !serverEmpty(transition.sourceBackend)) {
            resumeEvacuation(transition);
            rememberParticipants(transition, List.copyOf(proxy.getAllPlayers()));
            store.save(state);
        }
        if (!transition.moved) {
            if (destination.phase() != Phase.READY) throw new IOException("Reserved destination is no longer a fresh world");
            publishRouting(); // ServerPreConnect can fire during connect().
            if (!connecting) beginConnections(transition);
            else reconcileArrivals(transition, List.of());
            return;
        }
        if (destination.phase() != Phase.READY) return;
        Status source = current(transition.sourceBackend, transition.sourceWorldId);
        if (source != null && source.playerCount() != 0) return;
        List<Player> arrived = proxy.getServer(transition.destinationBackend)
                .map(server -> List.copyOf(server.getPlayersConnected())).orElse(List.of());
        if (arrived.size() < 2) {
            notice("Fresh world ready. Waiting for at least two players to start the next hunt.");
            return;
        }
        List<UUID> ids = arrived.stream().map(Player::getUniqueId).toList();
        if (transition.selectedRunner == null || !ids.contains(transition.selectedRunner)) {
            // A previous request may already be accepted while its RUNNING heartbeat is still being flushed.
            // Keep its authorization even when an offline candidate must be replaced, including across restarts.
            if (transition.selectedRunner != null) transition.authorizedRunners.add(transition.selectedRunner);
            transition.selectedRunner = RunnerSelection.choose(ids, transition.previousRunner, state.counts(ids), random)
                    .orElseThrow();
            transition.authorizedRunners.add(transition.selectedRunner);
            store.save(state); // Persist the exact request before Fabric can accept it.
        }
        NetworkFiles.writeAtomic(config.backendServers().get(transition.destinationBackend).controlFile("start.request.json"),
                new NetworkFiles.StartRequest(NetworkFiles.SCHEMA, transition.destinationWorldId,
                        transition.nextRunId, transition.selectedRunner));
    }

    private void resumeEvacuation(ControllerStore.Transition transition) {
        transition.moved = false;
        state.activeBackend = transition.sourceBackend;
        state.activeWorldId = transition.sourceWorldId;
    }

    private boolean rememberParticipants(ControllerStore.Transition transition, List<Player> players) {
        boolean changed = false;
        for (Player player : players) {
            String backend = player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse(null);
            if (backend != null && config.backendServers().containsKey(backend)
                    && !backend.equals(transition.destinationBackend)) {
                changed |= transition.requiredParticipants.add(player.getUniqueId());
            }
        }
        return changed;
    }

    private void beginConnections(ControllerStore.Transition transition) throws IOException {
        Optional<RegisteredServer> registered = proxy.getServer(transition.destinationBackend);
        if (registered.isEmpty()) return;
        List<Player> players = List.copyOf(proxy.getAllPlayers());
        // Persist obligations before any connection can complete or a player can disappear.
        if (rememberParticipants(transition, players)) store.save(state);
        connecting = true;
        notice("Hunt finished. Moving everyone to a fresh world.");
        long batch = ++attempt;
        deadline = clock.getAsLong() + 30_000;
        outstanding = 0;
        failed = false;
        for (Player player : players) {
            String backend = player.getCurrentServer().map(connection -> connection.getServerInfo().getName()).orElse(null);
            if (backend == null || !config.backendServers().containsKey(backend)
                    || transition.destinationBackend.equals(backend)) continue;
            UUID id = player.getUniqueId();
            outstanding++;
            try {
                player.createConnectionRequest(registered.get()).connect().copy().orTimeout(30, TimeUnit.SECONDS)
                        .whenComplete((result, error) -> enqueue(new Arrival(batch, id,
                                error == null && result != null && result.isSuccessful()
                                        && registered.get().equals(result.getAttemptedConnection()))));
            } catch (RuntimeException exception) {
                logger.warn("Could not request transfer for {}", id, exception);
                enqueue(new Arrival(batch, id, false));
            }
        }
        if (outstanding == 0) finishConnections(transition, true, List.of());
    }

    private void enqueue(Arrival arrival) {
        arrivals.add(arrival);
        scheduleDrain();
    }

    private void scheduleDrain() {
        if (queued.compareAndSet(false, true) && !writer.isShutdown()) {
            writer.schedule(() -> {
                queued.set(false);
                drain();
            }, 20, TimeUnit.MILLISECONDS);
        }
    }

    synchronized void drain() {
        if (halted) return;
        try {
            drainSessions();
        } catch (IOException | RuntimeException exception) {
            halt(exception);
            return;
        }
        var successful = new ArrayList<UUID>();
        for (Arrival result; (result = arrivals.poll()) != null;) {
            if (halted || !connecting || result.attempt != attempt) continue;
            if (result.success) successful.add(result.player);
            else failed = true;
            outstanding--;
        }
        if (halted || !connecting) return;
        try {
            if (outstanding == 0) finishConnections(state.transition, !failed, successful);
            else if (!successful.isEmpty()) reconcileArrivals(state.transition, successful);
        } catch (IOException | RuntimeException exception) {
            halt(exception);
        }
    }

    synchronized void close() {
        drain();
        halted = true;
        routing = null;
        writer.shutdown();
    }

    private boolean reconcileArrivals(ControllerStore.Transition transition, List<UUID> successful) throws IOException {
        var backend = config.backendServers().get(transition.destinationBackend);
        Status status = NetworkFiles.readStatus(backend.statusPath()).orElse(null);
        if (status != null && (!backend.serverId().equals(status.serverId())
                || !transition.destinationWorldId.equals(status.worldId()) || status.phase() != Phase.READY)) {
            if (!transition.unverifiedArrivals.isEmpty()) {
                transition.unverifiedArrivals.clear();
                store.save(state);
            }
            return false;
        }

        // A successful proxy connection can outlive the session while the world's heartbeat is unavailable.
        boolean changed = false;
        for (UUID id : successful) {
            if (transition.requiredParticipants.contains(id) && !transition.confirmedArrivals.contains(id)) {
                changed |= transition.unverifiedArrivals.add(id);
            }
        }
        boolean verified = status != null && NetworkFiles.isFresh(status, clock.getAsLong(), config.staleSeconds());
        if (verified) {
            if (!transition.unverifiedArrivals.isEmpty()) {
                transition.confirmedArrivals.addAll(transition.unverifiedArrivals);
                transition.unverifiedArrivals.clear();
                changed = true;
            }
            // Also reconcile reconnects after a proxy restart.
            for (Player player : proxy.getServer(transition.destinationBackend).orElseThrow().getPlayersConnected()) {
                UUID id = player.getUniqueId();
                if (transition.requiredParticipants.contains(id)) changed |= transition.confirmedArrivals.add(id);
            }
        }
        if (changed) store.save(state);
        return verified;
    }

    private synchronized void finishConnections(ControllerStore.Transition transition, boolean success, List<UUID> successful) {
        connecting = false;
        if (halted || state.transition != transition || transition.moved) return;
        // An allowed but unfinished source admission also prevents evacuation.
        boolean sourcesEmpty = config.backendServers().keySet().stream()
                .filter(name -> !name.equals(transition.destinationBackend)).allMatch(this::serverEmpty);
        try {
            boolean destinationUnchanged = reconcileArrivals(transition, successful);
            boolean allArrived = transition.confirmedArrivals.containsAll(transition.requiredParticipants);
            if (!success || !allArrived || !sourcesEmpty || !destinationUnchanged) {
                logger.warn("Rotation incomplete (connectionsSucceeded={}, allArrived={}, sourcesEmpty={}, destinationUnchanged={}); retrying without resetting",
                        success, allArrived, sourcesEmpty, destinationUnchanged);
                return;
            }
            transition.moved = true;
            state.activeBackend = transition.destinationBackend;
            state.activeWorldId = transition.destinationWorldId;
            store.save(state); // Durable active world and next run precede every reset request.
        } catch (IOException | RuntimeException exception) {
            halt(exception);
        }
    }

    private void requestSafeResets() throws IOException {
        boolean changed = false;
        for (var entry : new ArrayList<>(state.retired.entrySet())) {
            String name = entry.getKey();
            var retired = entry.getValue();
            Status status = statuses.get(name);
            if (status == null) continue;
            if (!retired.worldId().equals(status.worldId())) {
                state.retired.remove(name);
                changed = true;
                continue;
            }
            var transition = state.transition;
            if (transition != null && !transition.moved && name.equals(transition.sourceBackend)) continue;
            if (name.equals(state.activeBackend) || !serverEmpty(name) || status.playerCount() != 0
                    || !retired.runId().equals(status.runId())
                    || (status.phase() != Phase.COMPLETED && status.phase() != Phase.RESETTING)) continue;
            Path requestPath = config.backendServers().get(name).controlFile("reset.request.json");
            var expected = new NetworkFiles.ResetRequest(NetworkFiles.SCHEMA, retired.worldId(), retired.runId());
            if (!NetworkFiles.readReset(requestPath).filter(expected::equals).isPresent()) {
                NetworkFiles.writeAtomic(requestPath, expected);
                logger.info("Requested reset of evacuated world {} on {}", retired.worldId(), name);
            }
        }
        if (changed) store.save(state);
    }

    void admit(ServerPreConnectEvent event) {
        Player player = event.getPlayer();
        if (!player.isActive()) {
            disconnected(player);
            event.setResult(ServerPreConnectEvent.ServerResult.denied());
            return;
        }
        if (!event.getResult().isAllowed()) return;
        synchronized (admissions) {
            var view = routing;
            var destination = route(view);
            if (destination.isEmpty()) {
                event.setResult(ServerPreConnectEvent.ServerResult.denied());
                return;
            }
            RegisteredServer target = destination.get();
            // On a kick redirect the previous server may already have been detached.
            if (player.getCurrentServer().filter(connection -> target.equals(connection.getServer())).isEmpty()) {
                admissions.put(player, view);
            }
            event.setResult(ServerPreConnectEvent.ServerResult.allowed(target));
        }
    }

    void rejected(Player player, RegisteredServer attempted) {
        synchronized (admissions) {
            var target = admissions.get(player);
            if (target != null && attempted.getServerInfo().getName().equals(target.name)) admissions.remove(player);
        }
    }

    void disconnected(Player player) {
        synchronized (admissions) {
            // A successful login can disconnect before the post-connect handler runs.
            if (!admissions.containsKey(player)) return;
            player.getCurrentServer().ifPresent(connection -> connected(player, connection.getServer()));
            admissions.remove(player);
        }
    }

    void connected(Player player, RegisteredServer server) {
        synchronized (admissions) {
            var target = admissions.get(player);
            if (target == null || proxy.getServer(target.name).filter(server::equals).isEmpty()) return;
            admissions.remove(player);
            connectedSessions.add(new Session(player.getUniqueId(), target));
            scheduleDrain();
        }
    }

    private void drainSessions() throws IOException {
        List<Session> sessions;
        synchronized (admissions) {
            if (connectedSessions.isEmpty()) return;
            sessions = List.copyOf(connectedSessions);
            connectedSessions.clear();
        }
        var transition = state.transition;
        if (transition == null) return;
        var successful = new java.util.LinkedHashSet<UUID>();
        boolean sourceChanged = false;
        for (var session : sessions) {
            var target = session.target;
            var id = session.player;
            if (target.name.equals(transition.destinationBackend)
                    && target.status.worldId().equals(transition.destinationWorldId)) {
                if (transition.requiredParticipants.contains(id)) successful.add(id);
            } else if (target.name.equals(transition.sourceBackend)
                    && target.status.worldId().equals(transition.sourceWorldId) && transition.selectedRunner == null) {
                if (transition.moved) resumeEvacuation(transition);
                transition.requiredParticipants.add(id);
                transition.confirmedArrivals.remove(id);
                transition.unverifiedArrivals.remove(id);
                successful.remove(id);
                sourceChanged = true;
            }
        }
        if (sourceChanged) store.save(state);
        if (!successful.isEmpty()) reconcileArrivals(transition, List.copyOf(successful));
    }

    private void publishRouting() {
        var transition = state.transition;
        String name = transition == null ? state.activeBackend : transition.destinationBackend;
        UUID worldId = transition == null ? state.activeWorldId : transition.destinationWorldId;
        Status status = name == null || worldId == null ? null : current(name, worldId);
        routing = halted || status == null || isRetired(name, worldId)
                || (status.phase() != Phase.READY && status.phase() != Phase.RUNNING)
                ? null : new Routing(name, status, transition == null && status.phase() == Phase.READY);
    }

    Optional<RegisteredServer> route() {
        return route(routing);
    }

    private Optional<RegisteredServer> route(Routing view) {
        return view != null && NetworkFiles.isFresh(view.status, clock.getAsLong(), config.staleSeconds())
                ? proxy.getServer(view.name) : Optional.empty();
    }

    boolean canStartManually() {
        var view = routing;
        return view != null && view.manual && NetworkFiles.isFresh(view.status, clock.getAsLong(), config.staleSeconds());
    }

    private Status current(String name, UUID worldId) {
        Status status = statuses.get(name);
        return status != null && status.worldId().equals(worldId)
                && NetworkFiles.isFresh(status, clock.getAsLong(), config.staleSeconds()) ? status : null;
    }

    private boolean isRetired(String name, UUID worldId) {
        return Optional.ofNullable(state.retired.get(name)).map(retired -> retired.worldId().equals(worldId)).orElse(false);
    }

    private boolean serverEmpty(String name) {
        // Missing configured server registrations are errors, not proof of evacuation.
        synchronized (admissions) {
            if (admissions.values().stream().anyMatch(view -> name.equals(view.name))
                    || connectedSessions.stream().anyMatch(session -> name.equals(session.target.name))) return false;
        }
        return proxy.getServer(name).map(server -> server.getPlayersConnected().isEmpty()).orElse(false);
    }

    private void notice(String text) {
        long now = clock.getAsLong();
        if (now - lastNotice < 5_000) return;
        lastNotice = now;
        for (Player player : proxy.getAllPlayers()) {
            if (player.getCurrentServer().map(connection -> config.backendServers().containsKey(connection.getServerInfo().getName()))
                    .orElse(false)) player.sendActionBar(Component.text(text));
        }
    }

    private void halt(Exception exception) {
        halted = true;
        routing = null;
        logger.error("Manhunt routing paused to preserve worlds. Repair the reported problem and restart the proxy.", exception);
    }

    private void deleteMailbox(Path path) {
        try {
            java.nio.file.Files.deleteIfExists(path);
        } catch (IOException exception) {
            throw new java.io.UncheckedIOException(exception);
        }
    }
}
