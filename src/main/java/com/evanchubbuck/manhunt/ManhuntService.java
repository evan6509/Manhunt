package com.evanchubbuck.manhunt;

import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.boss.enderdragon.phases.EnderDragonPhase;
import net.minecraft.world.damagesource.DamageSource;

import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class ManhuntService {
    private static final Map<MinecraftServer, Set<EnderDragon>> DRAGONS = new IdentityHashMap<>();
    private static final String DEFEATED = "manhunt.defeated.";

    static void loaded(EnderDragon dragon) {
        var server = ((net.minecraft.server.level.ServerLevel) dragon.level()).getServer();
        DRAGONS.computeIfAbsent(server, ignored -> new java.util.HashSet<>()).add(dragon);
    }

    static void unloaded(EnderDragon dragon, MinecraftServer server) {
        var loaded = DRAGONS.get(server);
        if (loaded != null) loaded.remove(dragon);
        if (isDragonDefeated(dragon) && LinkedHardcoreCompat.active()) {
            dragon.addTag(DEFEATED + ManhuntState.get(server).hunt().map(hunt -> hunt.runId().toString()).orElse("idle"));
        }
    }

    static void stopped(MinecraftServer server) {
        DRAGONS.remove(server);
        LinkedRotation.stopped(server);
    }

    private ManhuntService() {}

    private static boolean ready(MinecraftServer server) {
        if (!LinkedHardcoreCompat.active()) return false;
        // A standby may have started under another selection. Initialize on first use.
        if (LinkedHardcoreCompat.installed() && !ManhuntNetwork.configured(server)) onServerStarted(server);
        return true;
    }

    static boolean start(MinecraftServer server, ServerPlayer runner) {
        return start(server, runner, null);
    }

    static boolean start(MinecraftServer server, ServerPlayer runner, UUID runId) {
        if (!runner.isAlive() || !ready(server)) return false;
        ManhuntState state = ManhuntState.get(server);
        if (state.hunt().isPresent() || !ManhuntNetwork.canStart(server, runId)) return false;
        if (LinkedHardcoreCompat.installed()) return LinkedRotation.manualStart(server, runner);
        if (!begin(server, runner, runId == null ? UUID.randomUUID() : runId)) return false;
        announceStart(server, runner.getGameProfile().name());
        return true;
    }

    static boolean begin(MinecraftServer server, ServerPlayer runner, UUID runId) {
        var state = ManhuntState.get(server);
        if (!runner.isAlive()) return false;
        state.start(runner, runId);
        excludeExistingDefeats(server, state);
        if (!ManhuntNetwork.changed(server)) {
            state.stop(server);
            return false;
        }
        return true;
    }

    static void excludeExistingDefeats(MinecraftServer server, ManhuntState state) {
        // Defeats already in progress belong to an earlier run, including their later death callbacks.
        for (var dragon : DRAGONS.getOrDefault(server, Set.of())) {
            if (isDragonDefeated(dragon)) state.excludeDragonDefeat(dragon.getUUID());
        }
    }

    static void announceStart(MinecraftServer server, String runnerName) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            onPlayerReady(player);
        }
        server.getPlayerList().broadcastSystemMessage(Component.literal(
                "Manhunt started! " + runnerName
                        + " is the runner. Everyone else is a hunter. Compasses update every 60 seconds."
                        + " The locator bar is disabled during this hunt."), false);
    }

    static boolean stop(MinecraftServer server) {
        return finish(server, "stopped");
    }

    static boolean finish(MinecraftServer server, String outcome) {
        if (!LinkedHardcoreCompat.active()) return false;
        ManhuntState state = ManhuntState.get(server);
        if (state.hunt().isEmpty()) return false;
        var hunt = state.hunt().orElseThrow();
        String runnerName = hunt.runnerName();
        boolean linked = LinkedHardcoreCompat.installed();
        // Persist the companion event first. A manual abort is local, but must survive a restart.
        String generation = !linked ? null : switch (outcome) {
            case "runner_died" -> LinkedHardcoreCompat.prepareDeathReport(hunt.runnerId());
            case "runner_won" -> LinkedHardcoreCompat.prepareVictory(hunt.runnerId());
            default -> null;
        };
        if (ManhuntNetwork.enabled(server) || linked) state.complete(server, outcome);
        else state.stop(server);
        if (linked) {
            if (generation != null || outcome.equals("linked_transfer")) state.awaitLinkedTransfer();
            if (generation != null) state.recordLinkedDeathGeneration(generation);
            server.overworld().getDataStorage().saveAndJoin();
            LinkedHardcoreCompat.holdPlayers(server);
        }
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            refreshCompasses(state, player);
        }
        String message = switch (outcome) {
            case "runner_died" -> "The hunters win! " + runnerName + " died.";
            case "runner_won" -> runnerName + " wins! The runner defeated the Ender Dragon.";
            case "linked_transfer" -> "Manhunt ended. Linked Hardcore is moving everyone to a fresh world.";
            default -> "Manhunt stopped.";
        };
        server.getPlayerList().broadcastSystemMessage(Component.literal(message), false);
        ManhuntNetwork.changed(server);
        return true;
    }

    static void afterDeath(LivingEntity entity, DamageSource damageSource) {
        if (!LinkedHardcoreCompat.active()) return;
        if (!(entity.level() instanceof net.minecraft.server.level.ServerLevel level)) return;
        var server = level.getServer();
        var state = ManhuntState.get(server);
        if (entity instanceof ServerPlayer player) {
            if (state.isRunner(player)) finish(server, "runner_died");
            else if (LinkedHardcoreCompat.installed() && state.hunt().isPresent()) {
                state.rememberHunterDeath(player.getUUID());
            } else if (LinkedHardcoreCompat.installed() && !state.linkedTransferPending()) {
                // Selector-aware companions defer all Manhunt deaths to us, including idle deaths.
                LinkedHardcoreCompat.prepareDeathReport(player.getUUID());
                LinkedHardcoreCompat.prepareTransfer(server);
            }
        } else if (entity instanceof EnderDragon dragon) runnerDefeatedDragon(server, dragon);
    }

    static boolean runnerDefeatedDragon(MinecraftServer server, EnderDragon dragon) {
        var state = ManhuntState.get(server);
        if (!isDragonDefeated(dragon) || state.isDragonDefeatExcluded(dragon.getUUID()) || state.hunt().isEmpty()) return false;
        for (var tag : dragon.entityTags()) {
            if (tag.startsWith(DEFEATED) && !tag.equals(DEFEATED + state.hunt().orElseThrow().runId())) return false;
        }
        if (dragon.getKillCredit() instanceof ServerPlayer player && state.isRunner(player)) {
            return finish(server, "runner_won");
        }
        return false;
    }

    private static boolean isDragonDefeated(EnderDragon dragon) {
        return dragon.getHealth() <= 0 || dragon.getPhaseManager().getCurrentPhase().getPhase() == EnderDragonPhase.DYING;
    }

    static void tick(MinecraftServer server) {
        if (!ready(server)) return;
        LinkedHardcoreCompat.tick(server);
        ManhuntNetwork.tick(server);
        ManhuntState state = ManhuntState.get(server);
        var active = state.hunt();
        if (active.isEmpty()) {
            // Retire old compasses when taken out of a closed chest after a hunt ends.
            if (server.getTickCount() % 20 == 0) {
                for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                    refreshCompasses(state, player);
                }
            }
            return;
        }
        state.disableLocatorBar(server);
        // Also recognize the dragon's special DYING phase, which retains 1 HP during its final flight.
        for (var dragon : DRAGONS.getOrDefault(server, Set.of())) {
            if (!dragon.isRemoved() && runnerDefeatedDragon(server, dragon)) return;
        }
        ServerPlayer runner = server.getPlayerList().getPlayer(active.get().runnerId());
        long previousRevision = state.sampleRevision();
        boolean snapshotUpdated = state.tick(runner);
        if (state.sampleRevision() != previousRevision) ManhuntNetwork.sampled(server);
        // Also apply the stored snapshot to compasses picked up or taken out of storage.
        if (snapshotUpdated || state.ticksUntilUpdate() % 20 == 0) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                refreshCompasses(state, player);
            }
        }
    }

    static void onServerStarted(MinecraftServer server) {
        if (!LinkedHardcoreCompat.active()) return;
        LinkedHardcoreCompat.validateRecovery(server);
        ManhuntState.get(server).disableLocatorBar(server);
        ManhuntNetwork.onServerStarted(server);
        if (LinkedHardcoreCompat.installed()) LinkedRotation.recover(server);
        LinkedHardcoreCompat.holdPlayers(server);
    }

    static void onPlayerReady(ServerPlayer player) {
        if (!ready(player.level().getServer())) return;
        if (LinkedHardcoreCompat.waiting(player.level().getServer())) {
            LinkedHardcoreCompat.holdPlayer(player);
            return;
        }
        ManhuntNetwork.onPlayerReady(player.level().getServer());
        ManhuntState state = ManhuntState.get(player.level().getServer());
        refreshCompasses(state, player);
        if (state.hunt().isEmpty()) return;
        if (state.isRunner(player)) {
            player.sendSystemMessage(Component.literal("You are the runner! Everyone else is hunting you."));
        } else {
            giveCompass(player);
            player.sendSystemMessage(Component.literal("You are a hunter. Your compass tracks "
                    + state.hunt().orElseThrow().runnerName() + "'s last recorded location."));
        }
    }

    /** Idempotent for compasses already carried, including the offhand and cursor. */
    static boolean giveCompass(ServerPlayer player) {
        if (!LinkedHardcoreCompat.active()) return false;
        ManhuntState state = ManhuntState.get(player.level().getServer());
        if (state.hunt().isEmpty() || state.isRunner(player)) return false;
        refreshCompasses(state, player);
        for (int slot = 0; slot < player.getInventory().getContainerSize(); slot++) {
            if (TrackingCompass.isTracking(player.getInventory().getItem(slot))) return true;
        }
        if (TrackingCompass.isTracking(player.containerMenu.getCarried())) return true;

        if (player.getInventory().getFreeSlot() < 0 && !player.level().getEntitiesOfClass(
                net.minecraft.world.entity.item.ItemEntity.class, player.getBoundingBox().inflate(3),
                item -> item.entityTags().contains("manhunt.drop." + player.getUUID())
                        && TrackingCompass.isTracking(item.getItem())).isEmpty()) return true;
        ItemStack compass = TrackingCompass.create(state.hunt().orElseThrow());
        // Inventory.add silently consumes uninsertable stacks for creative players.
        // No matching tracker can be present here, so an empty main slot is required.
        if (player.getInventory().getFreeSlot() >= 0) player.getInventory().add(compass);
        if (!compass.isEmpty()) {
            // Preserve all existing items if the hunter's inventory is full.
            var dropped = MinecraftCompat.dropCompass(player, compass);
            if (dropped != null) {
                dropped.addTag("manhunt.drop." + player.getUUID());
                dropped.setTarget(player.getUUID());
                dropped.setNoPickUpDelay();
            }
        }
        player.containerMenu.broadcastChanges();
        return true;
    }

    private static void refreshCompasses(ManhuntState state, ServerPlayer player) {
        var target = state.isRunner(player) ? null : state.hunt().orElse(null);
        boolean changed = visit(player.getInventory(), target);
        changed |= visit(player.getEnderChestInventory(), target);
        if (!state.isRunner(player)) {
            for (var slot : player.containerMenu.slots) {
                if (slot.container == player.getInventory() || slot.container == player.getEnderChestInventory()) continue;
                if (refresh(slot.getItem(), target)) {
                    slot.setChanged();
                    changed = true;
                }
            }
        }
        changed |= refresh(player.containerMenu.getCarried(), target);
        if (changed) player.containerMenu.broadcastChanges();
    }

    private static boolean refresh(ItemStack stack, ManhuntState.Hunt target) {
        if (!TrackingCompass.isTracking(stack)) return false;
        if (target != null) return TrackingCompass.update(stack, target);
        TrackingCompass.deactivate(stack);
        return true;
    }

    private static boolean visit(Container container, ManhuntState.Hunt target) {
        boolean changed = false;
        for (int slot = 0; slot < container.getContainerSize(); slot++) changed |= refresh(container.getItem(slot), target);
        if (changed) container.setChanged();
        return changed;
    }
}
