package com.evanchubbuck.manhunt.server;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;

record HuntStore(Path file) {
    record State(Hunt hunt, Map<UUID, Boolean> previous) {}

    private Path completionFile() {
        return file.resolveSibling(file.getFileName() + ".ended");
    }

    // If replacing the main save fails, a run-scoped receipt can still protect a restart.
    void recordCompletion(UUID run) throws IOException {
        Properties receipt = new Properties();
        receipt.setProperty("run", run.toString());
        replace(completionFile(), receipt);
    }

    State load() throws IOException {
        Properties data = new Properties();
        if (Files.notExists(file)) return new State(null, Map.of());
        try (var in = Files.newInputStream(file)) {
            data.load(in);
            Map<UUID, Boolean> rules = new HashMap<>();
            for (String key : data.stringPropertyNames()) {
                if (key.startsWith("locator.")) {
                    rules.put(UUID.fromString(key.substring(8)), flag(data, key));
                }
            }
            if (!flag(data, "active")) return new State(null, rules);
            var hunt = new Hunt(UUID.fromString(required(data, "run")), UUID.fromString(required(data, "runner")),
                    required(data, "name"), UUID.fromString(required(data, "world")), required(data, "dimension"),
                    Integer.parseInt(required(data, "x")), Integer.parseInt(required(data, "y")),
                    Integer.parseInt(required(data, "z")));
            if (!rules.containsKey(hunt.world())) throw new IOException("Missing original locator rule");
            Path terminal = file.resolveSibling(file.getFileName() + ".finished");
            if (!Files.notExists(terminal) && hunt.run().equals(UUID.fromString(Files.readString(terminal)))) {
                return new State(null, rules);
            }
            if (!Files.notExists(completionFile())) {
                Properties receipt = new Properties();
                try (var input = Files.newInputStream(completionFile())) {
                    receipt.load(input);
                }
                if (hunt.run().equals(UUID.fromString(required(receipt, "run")))) return new State(null, rules);
            }
            return new State(hunt, rules);
        } catch (IllegalArgumentException malformed) {
            throw new IOException("Invalid hunt file " + file, malformed);
        }
    }

    private static String required(Properties data, String key) throws IOException {
        String value = data.getProperty(key);
        if (value == null || value.isBlank()) throw new IOException("Missing " + key);
        return value;
    }

    private static boolean flag(Properties data, String key) throws IOException {
        return switch (required(data, key)) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IOException("Invalid " + key);
        };
    }

    void save(Hunt hunt, Map<UUID, Boolean> previous) throws IOException {
        Properties data = new Properties();
        data.setProperty("active", Boolean.toString(hunt != null));
        previous.forEach((id, value) -> data.setProperty("locator." + id, value.toString()));
        if (hunt != null) {
            data.setProperty("run", hunt.run().toString());
            data.setProperty("runner", hunt.runner().toString());
            data.setProperty("name", hunt.name());
            data.setProperty("world", hunt.world().toString());
            data.setProperty("dimension", hunt.dimension());
            data.setProperty("x", Integer.toString(hunt.x()));
            data.setProperty("y", Integer.toString(hunt.y()));
            data.setProperty("z", Integer.toString(hunt.z()));
        }
        replace(file, data);
    }

    private static void replace(Path file, Properties data) throws IOException {
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "manhunt-", ".tmp");
        try {
            try (var out = Files.newOutputStream(temp)) {
                data.store(out, "Manhunt");
            }
            try (var channel = java.nio.channels.FileChannel.open(temp, java.nio.file.StandardOpenOption.WRITE)) {
                channel.force(true);
            }
            Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
