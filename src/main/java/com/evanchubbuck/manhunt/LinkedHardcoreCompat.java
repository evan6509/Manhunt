package com.evanchubbuck.manhunt;

import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** Linked Hardcore owns real death reports, countdowns, transfers, timers, and resets. */
public final class LinkedHardcoreCompat {
    private static final Map<MinecraftServer, UUID> REPORTED_RUNS = new IdentityHashMap<>();
    private static final Map<MinecraftServer, Set<UUID>> RESPAWNED_HUNTERS = new IdentityHashMap<>();

    private LinkedHardcoreCompat() {}

    public static boolean installed() {
        return FabricLoader.getInstance().isModLoaded("linkedhardcore");
    }

    // Cache the API, never the choice. A fresh standby can change modes before the first join.
    private static final class Selector {
        static final Method API = find();
        static final boolean SOLE_MODIFIER = !FabricLoader.getInstance().isModLoaded("deathswap")
                && !FabricLoader.getInstance().isModLoaded("shared_vitals")
                && !FabricLoader.getInstance().isModLoaded("sharedvitals");

        static Method find() {
            try {
                return Class.forName("dev.linkedhardcore.fabric.LinkedHardcoreMod")
                        .getMethod("isModifierActive", String.class);
            } catch (NoSuchMethodException legacy) {
                return null;
            } catch (ClassNotFoundException missing) {
                throw new IllegalStateException("Linked Hardcore is installed but its API is unavailable", missing);
            }
        }
    }

    static boolean active() {
        if (!installed()) return true;
        return selected(Selector.API, Selector.SOLE_MODIFIER);
    }

    static boolean selected(Method selector, boolean soleModifier) {
        if (selector == null) return soleModifier;
        if (!Modifier.isStatic(selector.getModifiers()) || selector.getReturnType() != boolean.class) return false;
        try {
            return (boolean) selector.invoke(null, "manhunt");
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException("Cannot read Linked Hardcore modifier selection", error);
        }
    }

    /** The companion must commit its outbox BEFORE Manhunt can commit a runner-death latch. */
    static String prepareDeathReport(UUID runner) {
        return companionCall("preparePlayerDeath", new Class<?>[]{UUID.class}, runner);
    }

    static String prepareVictory(UUID runner) {
        return companionCall("prepareRunCompletion", new Class<?>[]{UUID.class, String.class}, runner, "dragon_victory");
    }

    static void validateRecovery(MinecraftServer server) {
        if (!installed()) return;
        validateCompanionApi(companionClass());
        String generation = companionCall("currentDeathGeneration", new Class<?>[0]);
        var state = ManhuntState.get(server);
        if (!state.linkedTransferPending() || state.completedRun().isEmpty()
                || !Set.of("runner_died", "runner_won").contains(state.completedRun().orElseThrow().outcome())) return;
        if (state.linkedDeathGeneration().isEmpty()) {
            throw new IllegalStateException("Latched runner death or victory lacks durable completion proof. Preserve this world "
                    + "and reconcile the companion/proxy journals before upgrading; never clear the latch to reopen it.");
        }
        if (!state.linkedDeathGeneration().orElseThrow().equals(generation)) {
            throw new IllegalStateException("Latched runner death or victory belongs to another Linked Hardcore generation; preserve the world");
        }
    }

    static void validateApi(Class<?> api) throws NoSuchMethodException {
        for (var method : java.util.List.of(api.getMethod("prepareRunCompletion", UUID.class, String.class),
                api.getMethod("preparePlayerDeath", UUID.class), api.getMethod("currentDeathGeneration"))) {
            if (method.getReturnType() != String.class || !Modifier.isStatic(method.getModifiers()))
                throw new NoSuchMethodException("Expected public static String " + method.getName());
        }
    }

    private static Class<?> companionClass() {
        try {
            return Class.forName("dev.linkedhardcore.fabric.LinkedHardcoreMod");
        } catch (ClassNotFoundException error) {
            throw incompatible(error);
        }
    }

    // Validate the complete contract before play. Preparing a death here would create a real report.
    static void validateCompanionApi(Class<?> companion) {
        try {
            validateApi(companion);
        } catch (NoSuchMethodException error) {
            throw incompatible(error);
        }
    }

    private static IllegalStateException incompatible(ReflectiveOperationException error) {
        return new IllegalStateException("Linked Hardcore durable death and victory outbox API is required. Upgrade the companion "
                + "on every backend before playing and preserve all existing worlds and journals.", error);
    }

    private static String companionCall(String method, Class<?>[] types, Object... arguments) {
        try {
            String generation = (String) companionClass()
                    .getMethod(method, types).invoke(null, arguments);
            if (generation == null || generation.isBlank()) throw new IllegalStateException("Missing Linked Hardcore generation");
            return generation;
        } catch (java.lang.reflect.InvocationTargetException error) {
            throw new IllegalStateException("Linked Hardcore durable completion failed", error.getCause());
        } catch (ReflectiveOperationException error) {
            throw incompatible(error);
        }
    }

    /** Called at the companion's send boundary, independently of death-event listener order. */
    public static boolean allowDeathReport(ServerPlayer player) {
        if (!active()) return true;
        var server = player.level().getServer();
        var state = ManhuntState.get(server);
        state.consumeHunterDeath(player.getUUID());
        if (state.hunt().isPresent()) {
            if (!state.isRunner(player)) {
                // The hunt may end while this hunter is still on the death screen.
                state.rememberHunterDeath(player.getUUID());
                return false;
            }
            ManhuntService.finish(server, "runner_died");
        }
        if (!state.linkedTransferPending()) {
            prepareDeathReport(player.getUUID()); // Ordinary Linked Hardcore also commits before permission.
            prepareTransfer(server); // Block automatic starts while the proxy receives this idle death.
            return true;
        }
        var completed = state.completedRun().orElse(null);
        if (completed == null || !completed.outcome().equals("runner_died")
                || !completed.runnerId().equals(player.getUUID())
                || completed.runId().equals(REPORTED_RUNS.get(server))) return false;
        prepareDeathReport(player.getUUID());
        REPORTED_RUNS.put(server, completed.runId());
        return true;
    }

    /** Also latch sources when another backend died or the proxy recovered a transfer. */
    public static void prepareTransfer(MinecraftServer server) {
        if (!active()) return;
        var state = ManhuntState.get(server);
        if (state.hunt().isPresent()) ManhuntService.finish(server, "linked_transfer");
        if (!state.linkedTransferPending()) {
            state.awaitLinkedTransfer();
            server.overworld().getDataStorage().saveAndJoin();
        }
        holdPlayers(server);
    }

    public static boolean waiting(MinecraftServer server) {
        return active() && ManhuntState.get(server).linkedTransferPending();
    }

    static void holdPlayers(MinecraftServer server) {
        if (!waiting(server)) return;
        for (var player : server.getPlayerList().getPlayers()) holdPlayer(player);
    }

    static void tick(MinecraftServer server) {
        holdPlayers(server);
        var respawned = RESPAWNED_HUNTERS.remove(server);
        var state = ManhuntState.get(server);
        if (installed() && server.getTickCount() % 20 == 0) LinkedRotation.autoStart(server);
        if (respawned == null || state.linkedTransferPending()) return;
        for (var id : respawned) {
            var player = server.getPlayerList().getPlayer(id);
            if (player != null && player.isAlive() && player.isSpectator()) {
                player.setGameMode(GameType.SURVIVAL);
            }
        }
    }

    public static void holdPlayer(ServerPlayer player) {
        // Preserve the actual dead player until Linked Hardcore respawns it through its connection.
        if (player.isAlive() && !player.isSpectator()) player.setGameMode(GameType.SPECTATOR);
    }

    public static void cancelHunterRepair(ServerPlayer player) {
        // Linked Hardcore can also hold a player temporarily without ending the run.
        var queued = RESPAWNED_HUNTERS.get(player.level().getServer());
        if (queued != null) queued.remove(player.getUUID());
    }

    static void afterRespawn(ServerPlayer player, boolean alive) {
        if (!active()) return;
        var server = player.level().getServer();
        var state = ManhuntState.get(server);
        boolean suppressed = !alive && state.consumeHunterDeath(player.getUUID());
        if (state.linkedTransferPending()) holdPlayer(player);
        else if (installed() && !alive && (suppressed || (state.hunt().isPresent() && !state.isRunner(player)))) {
            if (player.isSpectator()) player.setGameMode(GameType.SURVIVAL);
            // The vanilla hardcore packet handler sets spectator AFTER the Fabric respawn event.
            // Recheck only these respawned hunters on the next tick, after that handler returns.
            RESPAWNED_HUNTERS.computeIfAbsent(player.level().getServer(), ignored -> new HashSet<>())
                    .add(player.getUUID());
        }
    }

    static void onServerStopped(MinecraftServer server) {
        REPORTED_RUNS.remove(server);
        RESPAWNED_HUNTERS.remove(server);
    }
}
