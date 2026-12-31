package com.evanchubbuck.manhunt;

import com.evanchubbuck.manhunt.network.NetworkFiles;
import com.evanchubbuck.manhunt.network.RunnerSelection;
import com.google.gson.Gson;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/** Both Linked Hardcore backends can use the same history outside their disposable worlds. */
final class LinkedRotation {
    private record History(UUID previous, Map<UUID, Integer> turns, Map<String, UUID> lastStarts) {}

    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("manhunt-rotation");
    private static final java.util.Set<MinecraftServer> REPAIR = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());

    static void stopped(MinecraftServer server) { REPAIR.remove(server); }

    private LinkedRotation() {}

    static Path directory(Path backend) {
        String override = System.getenv("MANHUNT_HISTORY_DIR");
        if (override != null && !override.isBlank()) return Path.of(override);
        if (backend.equals(Path.of("/lh/server-a")) || backend.equals(Path.of("/lh/server-b"))) {
            return Path.of("/lh/manhunt");
        }
        return backend.resolve("config/manhunt");
    }

    static void autoStart(MinecraftServer server) {
        if (REPAIR.contains(server)) {
            recover(server);
            return;
        }
        var state = ManhuntState.get(server);
        if (state.hunt().isPresent() || state.completedRun().isPresent() || !ManhuntNetwork.canStart(server, null)) return;
        var eligible = server.getPlayerList().getPlayers().stream()
                .filter(player -> player.isAlive() && player.gameMode() == GameType.SURVIVAL)
                .map(ServerPlayer::getUUID).toList();
        if (eligible.size() >= 2) update(server, eligible, null);
    }

    static boolean manualStart(MinecraftServer server, ServerPlayer runner) {
        return update(server, List.of(), runner);
    }

    static void recover(MinecraftServer server) {
        var state = ManhuntState.get(server);
        if ((state.hunt().isPresent() || state.pendingStart().isPresent()) && !update(server, List.of(), null)) {
            REPAIR.add(server);
        } else REPAIR.remove(server);
    }

    private static boolean update(MinecraftServer server, List<UUID> candidates, ServerPlayer manual) {
        return update(server, candidates, manual, directory(server.getServerDirectory().toAbsolutePath().normalize()));
    }

    static boolean update(MinecraftServer server, List<UUID> candidates, ServerPlayer manual, Path dir) {
        Path file = dir.resolve("linked-runners.json");
        var state = ManhuntState.get(server);
        ServerPlayer runner = manual;
        try {
            Files.createDirectories(dir);
            try (var channel = FileChannel.open(dir.resolve("linked-runners.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 var lock = channel.tryLock()) {
                if (lock == null) return false;
                History history = Files.notExists(file) ? new History(null, new HashMap<>(), new HashMap<>())
                        : new Gson().fromJson(Files.readString(file), History.class);
                if (history == null || history.turns == null || history.lastStarts == null
                        || (!history.turns.isEmpty() && !history.turns.containsKey(history.previous))
                        || history.turns.values().stream().anyMatch(count -> count == null || count < 1)) {
                    throw new IOException("Incomplete history");
                }
                if (!candidates.isEmpty()) {
                    var id = RunnerSelection.choose(candidates, history.previous, history.turns, ThreadLocalRandom.current());
                    if (id.isEmpty()) return false;
                    runner = server.getPlayerList().getPlayer(id.get());
                    if (runner == null) return false;
                }
                // The native intent is inert. The shared, lock-ordered history replacement
                // commits it. A reboot can distinguish either side of this exact write.
                String key = state.worldId().toString();
                if (runner != null) {
                    if (state.pendingStart().isPresent() || !runner.isAlive() || state.hunt().isPresent()
                            || !ManhuntNetwork.canStart(server, null)) return false;
                    state.prepareStart(runner, UUID.randomUUID());
                    server.overworld().getDataStorage().saveAndJoin();
                    var intent = state.pendingStart().orElseThrow();
                    history.turns.merge(intent.runnerId(), 1, Math::addExact);
                    history.lastStarts.put(key, intent.runId());
                    NetworkFiles.writeAtomic(file, new History(intent.runnerId(), history.turns, history.lastStarts));
                } else if (state.pendingStart().isPresent()) {
                    var intent = state.pendingStart().orElseThrow();
                    if (state.linkedTransferPending() || !intent.runId().equals(history.lastStarts.get(key))) {
                        state.cancelStart();
                        server.overworld().getDataStorage().saveAndJoin();
                        return true;
                    }
                } else {
                    var active = state.hunt().orElseThrow();
                    // Legacy path keys may move. Never promote an undated repair over a newer turn.
                    if (!history.lastStarts.containsValue(active.runId())) {
                        history.turns.merge(active.runnerId(), 1, Math::addExact);
                        history.lastStarts.put(key, active.runId());
                        NetworkFiles.writeAtomic(file, new History(history.previous == null ? active.runnerId()
                                : history.previous, history.turns, history.lastStarts));
                    }
                    return true;
                }
            }
        } catch (IOException | com.google.gson.JsonParseException | java.nio.channels.OverlappingFileLockException error) {
            LOGGER.warn("Unable to commit runner selection at {}, retry when storage is available", file, error);
            if (state.pendingStart().isPresent()) REPAIR.add(server);
            return false;
        }
        REPAIR.remove(server);
        state.activateStart(server);
        ManhuntService.excludeExistingDefeats(server, state);
        server.overworld().getDataStorage().saveAndJoin();
        ManhuntService.announceStart(server, state.hunt().orElseThrow().runnerName());
        return true;
    }
}
