package com.evanchubbuck.manhunt;

import com.mojang.serialization.Codec;
import com.mojang.serialization.codecs.RecordCodecBuilder;
import net.minecraft.core.GlobalPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/** One hunt per world; only minute snapshots, never live movement, are saved. */
final class ManhuntState extends SavedData {
    static final int UPDATE_INTERVAL_TICKS = 20 * 60;
    static final Codec<ManhuntState> CODEC = RecordCodecBuilder.create(instance -> instance.group(
            Codec.LONG.optionalFieldOf("sample_revision", 0L).forGetter(ManhuntState::sampleRevision),
            Hunt.CODEC.optionalFieldOf("pending_linked_start").forGetter(state -> state.pendingStart),
            Hunt.CODEC.optionalFieldOf("hunt").forGetter(state -> state.hunt),
            Codec.BOOL.optionalFieldOf("locator_bar_before_hunt").forGetter(state -> state.locatorBarBeforeHunt),
            UUIDUtil.CODEC.optionalFieldOf("world_id").forGetter(state -> Optional.of(state.worldId)),
            Completion.CODEC.optionalFieldOf("completed_run").forGetter(state -> state.completedRun),
            Codec.BOOL.optionalFieldOf("linked_transfer_pending", false).forGetter(state -> state.linkedTransferPending),
            Codec.STRING.optionalFieldOf("linked_death_generation").forGetter(state -> state.linkedDeathGeneration),
            UUIDUtil.CODEC.listOf().optionalFieldOf("excluded_dragon_defeats", List.of())
                    .forGetter(state -> List.copyOf(state.excludedDragonDefeats)),
            UUIDUtil.CODEC.listOf().optionalFieldOf("pending_hunter_respawns", List.of())
                    .forGetter(state -> List.copyOf(state.pendingHunterRespawns))
    ).apply(instance, ManhuntState::new));
    private static final SavedDataType<ManhuntState> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath("manhunt", "state"), ManhuntState::new, CODEC, null);

    private Optional<Hunt> pendingStart;
    private Optional<Hunt> hunt;
    private Optional<Boolean> locatorBarBeforeHunt;
    private UUID worldId;
    private Optional<Completion> completedRun;
    private boolean linkedTransferPending;
    private Optional<String> linkedDeathGeneration;
    private boolean identityNeedsSave;
    // Reading a new/legacy state marks it dirty, but its generated UUID is still provisional.
    private boolean identityEstablished;
    private Set<UUID> excludedDragonDefeats;
    private final Set<UUID> pendingHunterRespawns;
    private int ticksUntilUpdate = UPDATE_INTERVAL_TICKS;

    ManhuntState() {
        this(0L, Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), Optional.empty(), false, Optional.empty(), List.of(), List.of());
    }

    private ManhuntState(long sampleRevision, Optional<Hunt> pendingStart, Optional<Hunt> hunt, Optional<Boolean> locatorBarBeforeHunt,
                         Optional<UUID> worldId, Optional<Completion> completedRun, boolean linkedTransferPending,
                         Optional<String> linkedDeathGeneration, List<UUID> excludedDragonDefeats,
                         List<UUID> pendingHunterRespawns) {
        this.pendingStart = pendingStart;
        // Older network saves stored the revision at the top level.
        this.hunt = hunt.map(h -> h.snapshot() >= sampleRevision ? h :
                new Hunt(h.runnerId(), h.runnerName(), h.lastKnown(), h.runId(), sampleRevision));
        this.locatorBarBeforeHunt = hunt.isPresent() ? locatorBarBeforeHunt : Optional.empty();
        this.worldId = worldId.orElseGet(UUID::randomUUID);
        this.completedRun = hunt.isEmpty() ? completedRun : Optional.empty();
        this.linkedTransferPending = linkedTransferPending;
        this.linkedDeathGeneration = linkedDeathGeneration;
        identityNeedsSave = worldId.isEmpty();
        identityEstablished = worldId.isPresent();
        this.excludedDragonDefeats = new HashSet<>(excludedDragonDefeats);
        this.pendingHunterRespawns = new HashSet<>(pendingHunterRespawns);
    }

    static ManhuntState get(MinecraftServer server) {
        var state = server.overworld().getDataStorage().computeIfAbsent(TYPE);
        if (state.identityNeedsSave) {
            state.setDirty();
            state.identityNeedsSave = false;
        }
        return state;
    }

    Optional<Hunt> hunt() {
        return hunt;
    }

    UUID worldId() { return worldId; }

    boolean hasEstablishedWorldIdentity() { return identityEstablished; }

    void confirmWorldIdentity() { identityEstablished = true; }

    void excludeDragonDefeat(UUID dragonId) {
        if (excludedDragonDefeats.add(dragonId)) setDirty();
    }

    boolean isDragonDefeatExcluded(UUID dragonId) { return excludedDragonDefeats.contains(dragonId); }

    Optional<Completion> completedRun() { return completedRun; }

    boolean linkedTransferPending() { return linkedTransferPending; }

    Optional<String> linkedDeathGeneration() { return linkedDeathGeneration; }

    void recordLinkedDeathGeneration(String generation) {
        linkedDeathGeneration = Optional.of(generation);
        setDirty();
    }

    void rememberHunterDeath(UUID player) {
        if (pendingHunterRespawns.add(player)) setDirty();
    }

    boolean consumeHunterDeath(UUID player) {
        if (!pendingHunterRespawns.remove(player)) return false;
        setDirty();
        return true;
    }

    void awaitLinkedTransfer() {
        pendingHunterRespawns.clear();
        linkedTransferPending = true;
        setDirty();
    }

    void restoreNetworkCheckpoint(ManhuntState saved) {
        pendingStart = saved.pendingStart;
        worldId = saved.worldId;
        // A successful native shutdown may follow a failed checkpoint write.
        if (hunt.isPresent() && saved.hunt.isPresent() && hunt.get().runId().equals(saved.hunt.get().runId())) {
            if (!hunt.get().runnerId().equals(saved.hunt.get().runnerId())) {
                throw new IllegalArgumentException("Checkpoint changed the runner for an active run");
            }
            if (saved.hunt.get().snapshot() >= hunt.get().snapshot()) hunt = saved.hunt;
        } else {
            hunt = saved.hunt;
        }
        completedRun = saved.completedRun;
        locatorBarBeforeHunt = saved.locatorBarBeforeHunt;
        linkedTransferPending = saved.linkedTransferPending;
        linkedDeathGeneration = saved.linkedDeathGeneration;
        ticksUntilUpdate = saved.ticksUntilUpdate;
        identityNeedsSave = false;
        identityEstablished = saved.hasEstablishedWorldIdentity();
        excludedDragonDefeats = new HashSet<>(saved.excludedDragonDefeats);
        pendingHunterRespawns.clear();
        pendingHunterRespawns.addAll(saved.pendingHunterRespawns);
        setDirty();
    }

    boolean isRunner(ServerPlayer player) {
        return hunt.map(active -> active.runnerId().equals(player.getUUID())).orElse(false);
    }

    long sampleRevision() { return hunt.map(Hunt::snapshot).orElse(0L); }

    Optional<Hunt> pendingStart() { return pendingStart; }

    void prepareStart(ServerPlayer runner, UUID runId) {
        pendingStart = Optional.of(new Hunt(runner.getUUID(), runner.getGameProfile().name(), positionOf(runner), runId, 0));
        setDirty();
    }

    void cancelStart() {
        pendingStart = Optional.empty();
        setDirty();
    }

    void start(ServerPlayer runner) {
        start(runner, UUID.randomUUID());
    }

    void start(ServerPlayer runner, UUID runId) {
        prepareStart(runner, runId);
        activateStart(runner.level().getServer());
    }

    void activateStart(MinecraftServer server) {
        excludedDragonDefeats.clear();
        hunt = Optional.of(pendingStart.orElseThrow());
        cancelStart();
        completedRun = Optional.empty();
        locatorBarBeforeHunt = Optional.empty();
        ticksUntilUpdate = UPDATE_INTERVAL_TICKS;
        disableLocatorBar(server);
        setDirty();
    }

    void stop(MinecraftServer server) {
        linkedDeathGeneration = Optional.empty();
        excludedDragonDefeats.clear();
        locatorBarBeforeHunt.ifPresent(previous -> setLocatorBar(server, previous));
        hunt = Optional.empty();
        completedRun = Optional.empty();
        locatorBarBeforeHunt = Optional.empty();
        ticksUntilUpdate = UPDATE_INTERVAL_TICKS;
        setDirty();
    }

    void complete(MinecraftServer server, String outcome) {
        Hunt finished = hunt.orElseThrow();
        stop(server);
        completedRun = Optional.of(new Completion(finished.runId(), finished.runnerId(), finished.runnerName(), outcome));
        setDirty();
    }

    /** Capture once, including for saved hunts created before locator-bar control existed. */
    void disableLocatorBar(MinecraftServer server) {
        if (hunt.isEmpty()) return;
        if (locatorBarBeforeHunt.isEmpty()) {
            locatorBarBeforeHunt = Optional.of(server.getGameRules().get(GameRules.LOCATOR_BAR));
            setDirty();
        }
        setLocatorBar(server, false);
    }

    private static void setLocatorBar(MinecraftServer server, boolean enabled) {
        if (server.getGameRules().get(GameRules.LOCATOR_BAR) != enabled) {
            // The vanilla callback immediately removes/rebuilds waypoint connections in every dimension.
            server.getGameRules().set(GameRules.LOCATOR_BAR, enabled, server);
        }
    }

    /** Returns true only at a snapshot boundary. Offline/dead runners keep the old snapshot. */
    boolean tick(ServerPlayer runner) {
        if (hunt.isEmpty()) return false;
        if (--ticksUntilUpdate > 0) return false;
        ticksUntilUpdate = UPDATE_INTERVAL_TICKS;
        if (runner != null && runner.isAlive() && isRunner(runner)) {
            Hunt active = hunt.orElseThrow();
            var position = positionOf(runner);
            var name = runner.getGameProfile().name();
            if (active.lastKnown().equals(position) && active.runnerName().equals(name)) return true;
            hunt = Optional.of(new Hunt(runner.getUUID(), name, position,
                    active.runId(), Math.incrementExact(active.snapshot())));
            setDirty();
        }
        return true;
    }

    int ticksUntilUpdate() {
        return ticksUntilUpdate;
    }

    private static GlobalPos positionOf(ServerPlayer runner) {
        return GlobalPos.of(runner.level().dimension(), runner.blockPosition().immutable());
    }

    record Hunt(UUID runnerId, String runnerName, GlobalPos lastKnown, UUID runId, long snapshot) {
        static final Codec<Hunt> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                UUIDUtil.CODEC.fieldOf("runner_id").forGetter(Hunt::runnerId),
                Codec.STRING.fieldOf("runner_name").forGetter(Hunt::runnerName),
                GlobalPos.CODEC.fieldOf("last_known").forGetter(Hunt::lastKnown),
                UUIDUtil.CODEC.optionalFieldOf("run_id").forGetter(hunt -> Optional.of(hunt.runId())),
                Codec.LONG.optionalFieldOf("snapshot", 0L).forGetter(Hunt::snapshot)
        ).apply(instance, (runnerId, name, position, runId, snapshot) ->
                new Hunt(runnerId, name, position, runId.orElseGet(UUID::randomUUID), snapshot)));
    }

    record Completion(UUID runId, UUID runnerId, String runnerName, String outcome) {
        static final Codec<Completion> CODEC = RecordCodecBuilder.create(instance -> instance.group(
                UUIDUtil.CODEC.fieldOf("run_id").forGetter(Completion::runId),
                UUIDUtil.CODEC.fieldOf("runner_id").forGetter(Completion::runnerId),
                Codec.STRING.fieldOf("runner_name").forGetter(Completion::runnerName),
                Codec.STRING.fieldOf("outcome").forGetter(Completion::outcome)
        ).apply(instance, Completion::new));
    }
}
