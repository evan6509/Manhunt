package com.evanchubbuck.manhunt.velocity;

import com.evanchubbuck.manhunt.network.NetworkFiles;
import com.google.gson.Gson;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Everything needed to finish a rotation after a proxy restart lives outside world data. */
final class ControllerStore {
    private static final int LIMIT = 4_194_304;
    private record Bucket(Map<UUID, Integer> counts) {}

    static final class State {
        int schemaVersion = NetworkFiles.SCHEMA;
        String activeBackend;
        UUID activeWorldId;
        UUID lastCountedRunId;
        UUID previousRunner;
        Map<UUID, Integer> selections = new LinkedHashMap<>();
        // Small journals remain compatible. Older counts move into immutable
        // buckets. Only the journal replacement commits a new bucket generation.
        Map<Integer, UUID> buckets = new LinkedHashMap<>();
        transient Map<UUID, Integer> historical = new LinkedHashMap<>();

        int count(UUID id) { return selections.getOrDefault(id, historical.getOrDefault(id, 0)); }

        Map<UUID, Integer> counts(java.util.List<UUID> players) {
            var result = new LinkedHashMap<UUID, Integer>();
            for (var id : players) result.put(id, count(id));
            return result;
        }

        Map<String, RetiredWorld> retired = new LinkedHashMap<>();
        Transition transition;

        void validate() {
            if (schemaVersion != NetworkFiles.SCHEMA || selections == null || retired == null
                    || (activeBackend == null) != (activeWorldId == null)) {
                throw new IllegalArgumentException("Invalid controller state");
            }
            selections.forEach((id, count) -> {
                if (id == null || count == null || count < 0) throw new IllegalArgumentException("Invalid runner counts");
            });
            retired.forEach((name, world) -> {
                if (name == null || name.isBlank() || world == null) throw new IllegalArgumentException("Invalid retired world");
            });
            if (transition != null) transition.validate();
        }
    }

    record RetiredWorld(UUID worldId, UUID runId) {
        RetiredWorld {
            java.util.Objects.requireNonNull(worldId);
            java.util.Objects.requireNonNull(runId);
        }
    }

    static final class Transition {
        String sourceBackend;
        UUID sourceWorldId;
        UUID sourceRunId;
        UUID previousRunner;
        String destinationBackend;
        UUID destinationWorldId;
        UUID nextRunId;
        UUID selectedRunner;
        Set<UUID> authorizedRunners = new LinkedHashSet<>();
        Set<UUID> requiredParticipants = new LinkedHashSet<>();
        Set<UUID> confirmedArrivals = new LinkedHashSet<>();
        Set<UUID> unverifiedArrivals = new LinkedHashSet<>();
        boolean moved;

        void validate() {
            if (sourceBackend == null || sourceBackend.isBlank() || sourceWorldId == null || sourceRunId == null
                    || previousRunner == null || nextRunId == null
                    || authorizedRunners == null || requiredParticipants == null || confirmedArrivals == null
                    || unverifiedArrivals == null || requiredParticipants.contains(null)
                    || confirmedArrivals.contains(null) || unverifiedArrivals.contains(null)
                    || !requiredParticipants.containsAll(confirmedArrivals)
                    || !requiredParticipants.containsAll(unverifiedArrivals)
                    || (moved && !confirmedArrivals.containsAll(requiredParticipants))
                    || (destinationBackend == null) != (destinationWorldId == null)
                    || (!unverifiedArrivals.isEmpty() && (moved || destinationBackend == null))
                    || (moved && destinationBackend == null) || (selectedRunner != null && !moved)
                    || (!authorizedRunners.isEmpty() && !moved)
                    || previousRunner.equals(selectedRunner)
                    || authorizedRunners.stream().anyMatch(candidate -> candidate == null || candidate.equals(previousRunner))
                    || sourceBackend.equals(destinationBackend)) {
                throw new IllegalArgumentException("Invalid persisted rotation");
            }
        }
    }

    private final Path path;
    ControllerStore(Path path) { this.path = path; }

    State load() throws IOException {
        if (!Files.exists(path)) return new State();
        try {
            if (Files.size(path) > LIMIT) throw new IllegalArgumentException("Controller state is too large");
            var json = JsonParser.parseString(Files.readString(path)).getAsJsonObject();
            if (!json.has("schemaVersion") || !json.has("selections") || !json.has("retired")) {
                throw new IllegalArgumentException("Incomplete controller state");
            }
            State state = new Gson().fromJson(json, State.class);
            if (state == null) throw new IllegalArgumentException("Empty controller state");
            if (state.transition != null && !state.transition.moved) {
                var transition = json.getAsJsonObject("transition");
                if (!transition.has("requiredParticipants") || !transition.has("confirmedArrivals")) {
                    throw new IllegalArgumentException("Unfinished rotation has no durable transfer participants");
                }
            }
            state.validate();
            for (var entry : state.buckets.entrySet()) {
                var file = bucket(entry.getValue());
                if (Files.size(file) > LIMIT) throw new IOException("Oversized runner history");
                var history = new Gson().fromJson(Files.readString(file), Bucket.class);
                history.counts.forEach((id, count) -> {
                    if (index(id) != entry.getKey() || count == null || count < 0)
                        throw new IllegalArgumentException("Invalid runner history");
                    state.historical.put(id, count);
                });
            }
            return state;
        } catch (RuntimeException exception) {
            throw new IOException("Invalid controller state; refusing to forget an unfinished rotation", exception);
        }
    }

    private Path bucket(UUID generation) {
        return path.resolveSibling(path.getFileName() + ".history").resolve(generation + ".json");
    }

    private static int index(UUID id) { return id.hashCode() & 255; }

    void save(State state) throws IOException {
        state.validate();
        if (state.selections.size() <= 1024) {
            NetworkFiles.writeAtomic(path, state, LIMIT);
            return;
        }
        var old = new LinkedHashMap<>(state.buckets);
        var delta = state.selections;
        var changed = new LinkedHashMap<Integer, Map<UUID, Integer>>();
        delta.forEach((id, count) -> changed.computeIfAbsent(index(id), k -> new LinkedHashMap<>()).put(id, count));
        state.historical.forEach((id, count) -> {
            var entries = changed.get(index(id));
            if (entries != null) entries.putIfAbsent(id, count);
        });
        try {
            for (var entry : changed.entrySet()) {
                var generation = UUID.randomUUID();
                NetworkFiles.writeAtomic(bucket(generation), new Bucket(entry.getValue()), LIMIT);
                state.buckets.put(entry.getKey(), generation);
            }
            state.selections = new LinkedHashMap<>();
            NetworkFiles.writeAtomic(path, state, LIMIT);
        } catch (IOException | RuntimeException failure) {
            state.buckets = old;
            state.selections = delta;
            throw failure;
        }
        state.historical.putAll(delta);
        for (int key : changed.keySet()) {
            if (old.containsKey(key)) {
                try { Files.deleteIfExists(bucket(old.get(key))); }
                catch (IOException ignored) { /* Unreferenced generations are harmless. */ }
            }
        }
    }
}
