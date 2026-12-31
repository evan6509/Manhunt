package com.evanchubbuck.manhunt;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.mojang.serialization.JsonOps;
import com.evanchubbuck.manhunt.network.NetworkFiles;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.UUID;

/** Optional shared-volume bridge. All game state changes happen on the server thread. */
final class ManhuntNetwork {
    private static final Logger LOGGER = LoggerFactory.getLogger("manhunt-network");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Map<MinecraftServer, Bridge> BRIDGES = new IdentityHashMap<>();

    private ManhuntNetwork() {}

    record Config(boolean enabled, String serverId, String controlDirectory) {
        Config {
            if (enabled && !NetworkFiles.validServerId(serverId)) {
                throw new IllegalArgumentException("Manhunt network serverId must be a lowercase backend ID");
            }
            if (enabled && (controlDirectory == null || Path.of(controlDirectory).isAbsolute()
                    || Path.of(controlDirectory).normalize().startsWith("..") || controlDirectory.isBlank()
                    || Path.of(controlDirectory).normalize().toString().isEmpty())) {
                throw new IllegalArgumentException("Manhunt network controlDirectory must stay inside the backend directory");
            }
        }

        static Config standalone() { return new Config(false, "a", "network"); }
    }

    static boolean configured(MinecraftServer server) {
        return BRIDGES.containsKey(server);
    }

    static void onServerStarted(MinecraftServer server) {
        if (!LinkedHardcoreCompat.active()) return;
        Path file = server.getServerDirectory().resolve("config/manhunt/network.json");
        try {
            Config config;
            if (Files.exists(file)) {
                config = GSON.fromJson(Files.readString(file), Config.class);
                if (config == null) throw new IllegalArgumentException("Empty Manhunt network configuration");
            } else {
                config = Config.standalone();
                Files.createDirectories(file.getParent());
                Files.writeString(file, GSON.toJson(config));
            }
            configure(server, config);
        } catch (IOException | RuntimeException error) {
            throw new IllegalStateException("Unable to configure Manhunt network; check " + file, error);
        }
    }

    static void configure(MinecraftServer server, Config config) {
        if (!LinkedHardcoreCompat.active()) return;
        if (config.enabled() && LinkedHardcoreCompat.installed()) {
            throw new IllegalStateException("Linked Hardcore owns world transfers and resets. Set enabled=false in "
                    + "config/manhunt/network.json and remove the Manhunt Velocity plugin from this proxy.");
        }
        if (!config.enabled() && !Files.notExists(checkpointFile(server))) {
            throw new IllegalStateException("This world has a Manhunt network checkpoint. Keep the network enabled "
                    + "and finish rotation, or use a separate standalone world.");
        }
        onServerStopped(server);
        Bridge bridge = new Bridge(config, UUID.randomUUID(), server.getServerDirectory().resolve(
                config.enabled() ? config.controlDirectory() : "network"));
        BRIDGES.put(server, bridge);
        if (config.enabled()) {
            bridge.restoreCheckpoint(server);
            ManhuntState.get(server).disableLocatorBar(server);
            bridge.tick(server, true);
        }
    }

    static Config config(MinecraftServer server) {
        Bridge bridge = BRIDGES.get(server);
        return bridge == null ? Config.standalone() : bridge.config;
    }

    static boolean enabled(MinecraftServer server) { return config(server).enabled(); }

    static boolean canStart(MinecraftServer server, UUID requestedRunId) {
        if (!LinkedHardcoreCompat.active() || LinkedHardcoreCompat.waiting(server)) return false;
        if (!enabled(server)) return LinkedHardcoreCompat.installed() || ManhuntState.get(server).completedRun().isEmpty();
        var state = ManhuntState.get(server);
        if (state.completedRun().isPresent()) return false;
        Bridge bridge = BRIDGES.get(server);
        var reservation = NetworkFiles.readReservation(bridge.directory.resolve("reservation.json"));
        if (reservation.isEmpty() && !Files.notExists(bridge.directory.resolve("reservation.json"))) return false;
        if (reservation.isPresent() && reservation.get().worldId().equals(state.worldId())) {
            return requestedRunId != null && requestedRunId.equals(reservation.get().runId());
        }
        return requestedRunId == null;
    }

    static boolean changed(MinecraftServer server) {
        Bridge bridge = BRIDGES.get(server);
        if (bridge == null || !bridge.config.enabled()) return true;
        if (ManhuntState.get(server).completedRun().isPresent()) freezePlayers(server);
        boolean durable = bridge.writeStatus(server, true);
        // A failed start must roll back before vanilla saves it. A completion also
        // tries the independent native save, so a single checkpoint IO failure
        // cannot silently resurrect the run after a crash. Status still waits.
        if (durable || ManhuntState.get(server).completedRun().isPresent()) {
            server.overworld().getDataStorage().saveAndJoin();
        }
        return durable;
    }

    static void tick(MinecraftServer server) {
        Bridge bridge = BRIDGES.get(server);
        if (bridge == null || !bridge.config.enabled()) return;
        if (server.getTickCount() % 20 == 0) bridge.tick(server, false);
        else if (bridge.waiting) bridge.hold(server);
    }

    static void sampled(MinecraftServer server) {
        Bridge bridge = BRIDGES.get(server);
        if (bridge != null && bridge.config.enabled()) bridge.writeStatus(server, false);
    }

    static void onPlayerReady(MinecraftServer server) {
        if (!enabled(server)) return;
        if (ManhuntState.get(server).completedRun().isPresent()) freezePlayers(server);
        else BRIDGES.get(server).updateWait(server);
    }

    static void onServerStopped(MinecraftServer server) {
        // Leave an acknowledged RESETTING status intact for the controller's crash recovery.
        var old = BRIDGES.remove(server);
        if (old != null) old.writer.close();
    }

    static Path checkpointFile(MinecraftServer server) {
        return server.getWorldPath(LevelResource.ROOT).resolve("manhunt-network.json");
    }

    private record DurableState(int schemaVersion, JsonElement state) {}

    private static void freezePlayers(MinecraftServer server) {
        for (var player : server.getPlayerList().getPlayers()) {
            if (!player.isSpectator()) player.setGameMode(GameType.SPECTATOR);
            player.sendOverlayMessage(Component.literal("Hunt finished. Moving everyone to a fresh world..."));
        }
    }

    /** One server-thread producer. Only the most recent queued heartbeat is useful.
     * A synchronous lifecycle change fences every publication already in progress. */
    static final class OrderedWriter<T> implements AutoCloseable {
        private final java.util.concurrent.ExecutorService executor = java.util.concurrent.Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().name("manhunt-heartbeat").factory());
        private final java.util.concurrent.atomic.AtomicReference<T> latest = new java.util.concurrent.atomic.AtomicReference<>();
        private final java.util.function.Predicate<T> publish;

        OrderedWriter(java.util.function.Predicate<T> publish) { this.publish = publish; }

        void submit(T snapshot) {
            if (latest.getAndSet(snapshot) == null) executor.execute(() -> {
                var pending = latest.getAndSet(null);
                if (pending != null) publish.test(pending);
            });
        }

        boolean commit(T snapshot) {
            latest.set(null);
            return java.util.concurrent.CompletableFuture.supplyAsync(() -> publish.test(snapshot), executor).join();
        }

        @Override public void close() { executor.close(); }
    }

    private static final class Bridge {
        final Config config;
        final UUID bootId;
        final Path directory;
        boolean resetting;
        boolean waiting;
        final OrderedWriter<Publication> writer = new OrderedWriter<>(this::publish);
        DurableState persisted;
        private record Publication(Path path, DurableState checkpoint, NetworkFiles.Status status) {}

        // Player tags survive disconnect and process restart together with spectator mode.
        private static final String HOLD = "manhunt.wait.";

        void updateWait(MinecraftServer server) {
            var state = ManhuntState.get(server);
            waiting = state.hunt().isEmpty() && !canStart(server, null);
            hold(server);
        }

        void hold(MinecraftServer server) {
            for (var player : server.getPlayerList().getPlayers()) {
                String tag = player.entityTags().stream().filter(value -> value.startsWith(HOLD)).findFirst().orElse(null);
                if (tag == null && !waiting) continue;
                if (tag == null) {
                    tag = HOLD + player.gameMode().name() + "," + player.getX() + "," + player.getY() + "," + player.getZ();
                    if (!player.addTag(tag)) {
                        player.connection.disconnect(Component.literal("Unable to save waiting mode. Contact an operator."));
                        continue;
                    }
                }
                var parts = tag.substring(HOLD.length()).split(",");
                if (!waiting) {
                    player.setGameMode(GameType.valueOf(parts[0]));
                    player.removeTag(tag);
                    continue;
                }
                if (!player.isSpectator()) player.setGameMode(GameType.SPECTATOR);
                if (player.getCamera() != player) player.setCamera(player);
                double x = Double.parseDouble(parts[1]), y = Double.parseDouble(parts[2]), z = Double.parseDouble(parts[3]);
                if (player.distanceToSqr(x, y, z) > 0.25) player.teleportTo(x, y, z);
                if (server.getTickCount() % 20 == 0) player.sendOverlayMessage(Component.literal("Waiting for the next hunt..."));
            }
        }

        Bridge(Config config, UUID bootId, Path directory) {
            this.config = config;
            this.bootId = bootId;
            this.directory = directory;
        }

        void restoreCheckpoint(MinecraftServer server) {
            Path file = checkpointFile(server);
            if (Files.notExists(file)) return;
            try {
                if (!Files.isRegularFile(file) || Files.isSymbolicLink(file) || Files.size(file) > 65_536) {
                    throw new IOException("Invalid Manhunt network checkpoint");
                }
                var checkpoint = GSON.fromJson(Files.readString(file), DurableState.class);
                if (checkpoint == null || checkpoint.schemaVersion() != NetworkFiles.SCHEMA || checkpoint.state() == null
                        || !checkpoint.state().isJsonObject() || !checkpoint.state().getAsJsonObject().has("world_id")) {
                    throw new IOException("Invalid Manhunt network checkpoint schema");
                }
                var saved = ManhuntState.CODEC.parse(JsonOps.INSTANCE, checkpoint.state()).getOrThrow();
                var current = ManhuntState.get(server);
                if (current.hasEstablishedWorldIdentity() && !current.worldId().equals(saved.worldId())) {
                    throw new IOException("Checkpoint belongs to a different world");
                }
                if (current.hasEstablishedWorldIdentity() && current.hunt().isEmpty()
                        && current.completedRun().isEmpty() && saved.hunt().isPresent()) {
                    throw new IOException("Native idle state conflicts with an active checkpoint. Reconcile the backup before starting");
                }
                if (current.completedRun().isPresent() && !current.completedRun().equals(saved.completedRun())) {
                    throw new IOException("Checkpoint would roll a completed hunt backward");
                }
                if (current.hunt().isPresent()) {
                    UUID runId = current.hunt().orElseThrow().runId();
                    boolean sameActive = saved.hunt().map(hunt -> hunt.runId().equals(runId)).orElse(false);
                    boolean sameFinished = saved.completedRun().map(run -> run.runId().equals(runId)).orElse(false);
                    if (sameActive && !current.hunt().orElseThrow().runnerId().equals(saved.hunt().orElseThrow().runnerId()))
                        throw new IOException("Conflicting runner identity");
                    if (sameActive && current.hasEstablishedWorldIdentity()
                            && current.sampleRevision() > saved.sampleRevision()) return;
                    if (!sameActive && !sameFinished) throw new IOException("Checkpoint would forget an active hunt");
                }
                current.restoreNetworkCheckpoint(saved);
            } catch (IOException | RuntimeException error) {
                throw new IllegalStateException("Refusing to treat an unreadable existing world as fresh: " + file, error);
            }
        }

        void tick(MinecraftServer server, boolean immediate) {
            var state = ManhuntState.get(server);
            if (state.completedRun().isPresent()) {
                freezePlayers(server);
                var reset = NetworkFiles.readReset(directory.resolve("reset.request.json"));
                resetting = reset.isPresent() && reset.get().worldId().equals(state.worldId())
                        && reset.get().runId().equals(state.completedRun().orElseThrow().runId())
                        && server.getPlayerCount() == 0;
            } else if (state.hunt().isEmpty()) {
                updateWait(server);
                var start = NetworkFiles.readStart(directory.resolve("start.request.json"));
                if (start.isPresent() && start.get().worldId().equals(state.worldId()) && server.getPlayerCount() >= 2
                        && canStart(server, start.get().runId())) {
                    var runner = server.getPlayerList().getPlayer(start.get().runnerId());
                    if (runner != null && ManhuntService.start(server, runner, start.get().runId())) return;
                }
            } else if (waiting || immediate) {
                updateWait(server);
            }
            writeStatus(server, immediate);
        }

        boolean writeStatus(MinecraftServer server, boolean immediate) {
            var state = ManhuntState.get(server);
            var hunt = state.hunt().orElse(null);
            var finished = state.completedRun().orElse(null);
            var phase = hunt != null ? NetworkFiles.Phase.RUNNING : finished != null
                    ? (resetting ? NetworkFiles.Phase.RESETTING : NetworkFiles.Phase.COMPLETED) : NetworkFiles.Phase.READY;
            var snapshot = new Publication(checkpointFile(server), new DurableState(NetworkFiles.SCHEMA,
                    ManhuntState.CODEC.encodeStart(JsonOps.INSTANCE, state).getOrThrow()), new NetworkFiles.Status(
                        NetworkFiles.SCHEMA, config.serverId(), state.worldId(), bootId, phase,
                        hunt != null ? hunt.runId() : finished != null ? finished.runId() : null,
                        hunt != null ? hunt.runnerId() : finished != null ? finished.runnerId() : null,
                        hunt != null ? hunt.runnerName() : finished != null ? finished.runnerName() : null,
                        finished == null ? null : finished.outcome(), server.getPlayerCount(), System.currentTimeMillis()));
            if (immediate) {
                // Starts must know whether to roll back, and shutdown must drain all earlier writes.
                boolean durable = writer.commit(snapshot);
                if (durable) state.confirmWorldIdentity();
                return durable;
            }
            writer.submit(snapshot);
            return true;
        }

        private boolean publish(Publication snapshot) {
            try {
                if (!snapshot.checkpoint.equals(persisted) || !Files.isRegularFile(snapshot.path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                    NetworkFiles.writeAtomic(snapshot.path, snapshot.checkpoint, 65_536);
                    persisted = snapshot.checkpoint;
                }
            } catch (IOException | RuntimeException error) {
                LOGGER.error("Unable to persist Manhunt network state; transition will wait", error);
                return false;
            }
            try {
                NetworkFiles.writeAtomic(directory.resolve("status.json"), snapshot.status, 65_536);
            } catch (IOException | RuntimeException error) {
                LOGGER.error("Unable to publish Manhunt network status; rotation will wait", error);
            }
            return true;
        }
    }
}
