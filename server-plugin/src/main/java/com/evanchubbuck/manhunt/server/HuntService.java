package com.evanchubbuck.manhunt.server;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.logging.Level;
import org.bukkit.GameRule;
import org.bukkit.Server;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Only the global scheduler changes hunt state, the timer, game rules and the save file. */
final class HuntService {
    private final Tasks tasks;
    private final Server server;
    private final HuntStore store;
    private final GameRule<Boolean> locator;
    private final Map<UUID, Boolean> previous;
    private final Compasses compasses;
    private volatile Hunt hunt;
    private int remaining = Hunt.INTERVAL;
    private long boundary;
    private volatile UUID starting;
    private boolean dirty;
    private final java.util.Set<UUID> durableRules = new java.util.HashSet<>();
    private final org.bukkit.NamespacedKey restoration;
    private String pendingFinish;
    private static final String SAVE_FAILED =
            "Hunt completion save pending. Retrying. Check storage before restarting the server.";

    HuntService(Tasks tasks, HuntStore store, GameRule<Boolean> locator) throws IOException {
        this.tasks = tasks;
        this.server = tasks.plugin.getServer();
        this.store = store;
        this.locator = locator;
        var state = store.load();
        hunt = state.hunt();
        previous = new HashMap<>(state.previous());
        durableRules.addAll(previous.keySet());
        restoration = new org.bukkit.NamespacedKey(tasks.plugin, "locator_original");
        compasses = new Compasses(tasks, this::current);
        for (World world : server.getWorlds()) recoverWorld(world);
    }

    Hunt current() {
        return hunt;
    }

    String status() {
        if (pendingFinish != null) return SAVE_FAILED;
        if (hunt == null) return "No manhunt is running. Use /manhunt start <player>.";
        int seconds = (remaining + 19) / 20;
        return "Runner: " + hunt.name() + (server.getPlayer(hunt.runner()) == null
                ? " (offline; compasses keep the last known location)" : " (online)")
                + ". Next snapshot in " + seconds + (seconds == 1 ? " second." : " seconds.");
    }

    void start(String name, Consumer<String> reply) {
        if (pendingFinish != null) {
            reply.accept("A manhunt is already running. " + SAVE_FAILED);
            return;
        }
        if (hunt != null || starting != null) {
            reply.accept("A manhunt is already running or starting. Use /manhunt stop first.");
            return;
        }
        Player player = server.getPlayerExact(name);
        if (player == null) {
            reply.accept("Choose an online player.");
            return;
        }
        UUID run = UUID.randomUUID();
        starting = run;
        Runnable retired = () -> tasks.global(() -> {
            if (!run.equals(starting)) return;
            starting = null;
            reply.accept("The runner must be alive and online.");
        });
        tasks.player(player, () -> {
            if (player.isDead()) {
                retired.run();
                return;
            }
            Hunt captured = Hunt.capture(run, player);
            tasks.global(() -> {
                if (!run.equals(starting)) return;
                if (server.getPlayer(captured.runner()) != player) {
                    retired.run();
                    return;
                }
                begin(captured, reply);
                starting = null;
            });
        }, retired);
    }

    private void begin(Hunt first, Consumer<String> reply) {
        var before = new HashMap<>(previous);
        captureRules();
        if (!previous.containsKey(first.world()) || !save(first)) {
            previous.clear();
            previous.putAll(before);
            reply.accept("Unable to save the new hunt. Check the server log.");
            return;
        }
        dirty = false;
        hunt = first;
        remaining = Hunt.INTERVAL;
        reconcileRules();
        announce("Manhunt started! " + first.name() + " is the runner. Everyone else is a hunter. "
                + "Compasses update every 60 seconds. The locator bar is disabled during this hunt.");
        reply.accept("Manhunt started.");
    }

    void stop(Consumer<String> reply) {
        if (starting != null) {
            starting = null;
            reply.accept("Cancelled pending hunt.");
        } else if (hunt == null) {
            reply.accept("No manhunt is running.");
        } else {
            String message = pendingFinish == null ? "Manhunt stopped." : pendingFinish;
            reply.accept(finish(hunt, message) ? message : SAVE_FAILED);
        }
    }

    void death(Player player) {
        UUID id = player.getUniqueId();
        UUID pending = starting;
        Hunt observed = hunt;
        if (observed == null && pending == null) return;
        tasks.global(() -> {
            if (observed != null && observed.runner().equals(id)) {
                finish(observed, "The hunters win! " + observed.name() + " died.");
            } else if (observed == null && hunt != null && hunt.run().equals(pending) && hunt.runner().equals(id)) {
                // Death between capturing the first sample and committing it on the global thread.
                finish(hunt, "The hunters win! " + hunt.name() + " died.");
            }
        });
    }

    void victory(Hunt observed) {
        tasks.global(() -> finish(observed, observed.name() + " wins! The runner defeated the Ender Dragon."));
    }

    private boolean finish(Hunt expected, String message) {
        if (!expected.sameRun(hunt)) return false;
        // Never acknowledge a win or stop, restore rules, or accept another start
        // until completion is durable. Invalidate outstanding Folia samples too.
        boundary++;
        boolean firstAttempt = pendingFinish == null;
        if (firstAttempt) pendingFinish = message;
        if (!saveCompletion()) {
            if (firstAttempt) announce(SAVE_FAILED);
            remaining = 20;
            return false;
        }
        message = pendingFinish;
        pendingFinish = null;
        hunt = null;
        remaining = Hunt.INTERVAL;
        dirty = false;
        reconcileRules();
        announce(message);
        return true;
    }

    private boolean saveCompletion() {
        if (save(null)) return true;
        try {
            store.recordCompletion(hunt.run());
        } catch (IOException failure) {
            tasks.plugin.getLogger().log(Level.SEVERE, SAVE_FAILED, failure);
        }
        return false;
    }

    void shutdown() {
        // Folia no longer accepts player tasks here. Restore pending rules on next enable.
        boolean saved = pendingFinish != null ? saveCompletion() : !dirty || save(hunt);
        if (!saved) tasks.plugin.getLogger().severe("Manhunt state still unsaved at shutdown!");
    }

    void tick() {
        if (pendingFinish != null) {
            if (--remaining == 0) finish(hunt, pendingFinish);
            return;
        }
        if (dirty && remaining % 20 == 0) dirty = !save(hunt);
        reconcileRules();
        Hunt beforeSample = hunt;
        if (--remaining == 0) {
            remaining = Hunt.INTERVAL;
            if (hunt != null) sample(hunt, ++boundary);
        }
        if (remaining % 20 == 0 && beforeSample == hunt) refreshAll();
    }

    private void sample(Hunt expected, long sequence) {
        Player runner = server.getPlayer(expected.runner());
        if (runner == null) return;
        tasks.player(runner, () -> {
            if (!expected.sameRun(hunt) || runner.isDead()) return;
            var sample = Hunt.capture(expected.run(), runner);
            tasks.global(() -> {
                if (!expected.sameRun(hunt) || boundary != sequence || server.getPlayer(sample.runner()) != runner) return;
                if (sample.equals(hunt)) return;
                captureRules();
                if (!previous.containsKey(sample.world())) return;
                hunt = sample;
                dirty = !save(hunt);
                refreshAll();
            });
        }, () -> {});
    }

    private boolean captureRules() {
        boolean changed = false;
        for (World world : server.getWorlds()) {
            if (previous.containsKey(world.getUID())) continue;
            Boolean value = world.getGameRuleValue(locator);
            if (value != null) {
                previous.put(world.getUID(), value);
                changed = true;
            }
        }
        return changed;
    }

    void recoverWorld(World world) {
        var data = world.getPersistentDataContainer();
        if (data == null) return;
        var value = data.get(restoration, org.bukkit.persistence.PersistentDataType.BYTE);
        if (value != null && previous.putIfAbsent(world.getUID(), value != 0) == null) {
            // A pending completion owns the next save. Never rewrite its active predecessor.
            dirty = pendingFinish != null || !save(hunt);
        }
    }

    void reconcileRules() {
        if (pendingFinish != null) return;
        if (hunt == null && previous.isEmpty()) return;
        // Never disable a newly loaded world's rule before persisting its original value.
        if (hunt != null && captureRules()) dirty = !save(hunt);
        boolean restored = false;
        for (World world : server.getWorlds()) {
            Boolean original = previous.get(world.getUID());
            if (original == null || (hunt != null && !durableRules.contains(world.getUID()))) continue;
            // The original travels with the world's persisted disabled rule. A crash
            // before the restoration saves leaves this marker in the old world data.
            var data = world.getPersistentDataContainer();
            if (hunt != null && data != null && !data.has(restoration, org.bukkit.persistence.PersistentDataType.BYTE)) {
                data.set(restoration, org.bukkit.persistence.PersistentDataType.BYTE, (byte) (original ? 1 : 0));
            }
            Boolean desired = hunt == null && original;
            if (!desired.equals(world.getGameRuleValue(locator))
                    && !world.setGameRule(locator, desired)) continue;
            if (hunt == null) {
                if (data != null) data.remove(restoration);
                previous.remove(world.getUID());
                restored = true;
            }
        }
        if (restored) dirty = !save(null);
    }

    private boolean save(Hunt value) {
        try {
            store.save(value, previous);
            durableRules.clear();
            durableRules.addAll(previous.keySet());
            return true;
        } catch (IOException failure) {
            tasks.plugin.getLogger().log(Level.SEVERE, "Could not persist Manhunt state", failure);
            return false;
        }
    }

    private void refreshAll() {
        for (Player player : server.getOnlinePlayers()) {
            tasks.player(player, () -> compasses.refresh(player, false), () -> {});
        }
    }

    private void announce(String message) {
        Hunt expected = hunt;
        tasks.plugin.getLogger().info(message);
        for (Player player : server.getOnlinePlayers()) {
            tasks.player(player, () -> {
                if (expected == null ? hunt != null : !expected.sameRun(hunt)) return;
                ready(player);
                player.sendMessage(message);
            }, () -> {});
        }
    }

    void ready(Player player) {
        Hunt active = hunt;
        compasses.refresh(player, true);
        if (active != null) {
            player.sendMessage(active.runner().equals(player.getUniqueId())
                    ? "You are the runner! Everyone else is hunting you."
                    : "You are a hunter. Your compass tracks " + active.name() + "'s last recorded location.");
        }
    }

    void changedWorld(Player player) {
        compasses.refresh(player, false);
    }

    boolean marked(org.bukkit.inventory.ItemStack stack) { return compasses.marked(stack); }

    void compass(Player player) {
        Hunt active = hunt;
        if (active == null) player.sendMessage("No manhunt is running.");
        else if (active.runner().equals(player.getUniqueId())) player.sendMessage("The runner cannot request a hunting compass.");
        else {
            compasses.refresh(player, true);
            player.sendMessage("Your hunting compass is ready. A full inventory drops it at your feet.");
        }
    }
}
