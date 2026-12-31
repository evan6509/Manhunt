# Linked Hardcore run completion

Manhunt requires the Linked Hardcore durable death and victory APIs when that optional
companion is installed. Standalone mode still has no companion dependency and
keeps the network bridge disabled by default. The companion protocol is defined
in Linked Hardcore's `docs/PROTOCOL.md`. Protocol 5 carries world-scoped deaths
and acknowledgements (0x09/0x0a), dragon victories and acknowledgements
(0x0b/0x0c), and transfer reservations and replies (0x0d/0x0e). Update both
mods on every backend, the Linked Hardcore proxy and its executor together.
Keep Manhunt's separate world controller disabled.

## Selection

Linked Hardcore assigns the active modifier per generation. Manhunt queries
`LinkedHardcoreMod.isModifierActive("manhunt")` at runtime. The API is available
during server startup and a standby assignment may change before login.
When the assignment becomes Manhunt, the first join or tick initializes it.
Only an active Manhunt uses the death and transfer mixins or restores a hunt.
The selector fallback only enables Manhunt if no other known modifier is
installed. A compatible transfer implementation and the death and victory
APIs are still required. Without Linked Hardcore, ordinary standalone and
Manhunt network behavior is unchanged.

## Runner wins and manual aborts

A credited dragon defeat calls `prepareRunCompletion(runnerUuid, "dragon_victory")`
before committing the source latch. Linked Hardcore persists the first terminal event in
`config/linkedhardcore/death-outbox.json` and owns retries, acknowledgement,
transfer and reset. The existing `linked_death_generation` save field records
the source generation for both terminal outcomes. A missing or mismatched
generation blocks recovery. Victory never calls the death sender.
Current companions import matching legacy `run-completion.json` records on
startup. Preserve both journals during an upgrade. An acknowledgement closes
the pending delivery and leaves the terminal identity in the journal.

Manhunt immediately saves linked starts and local stops. A saved `stopped`
completion suppresses automatic starts until an explicit start or world
replacement. A manual stop leaves the Linked Hardcore timer running.
Runner history lives outside the world. A start first saves a pending run
in native world data. Replacing the shared history commits that run by world
and run UUID before activation and compass delivery. Recovery activates only
a matching intent. Replaying an older start leaves newer selections intact.
A busy history lock defers auto-start or recovery to a later tick. Operators
can retry a rejected manual start after restoring access to the history file.
Preserve the shared history directory across resets.

## Companion compatibility

The integration job builds a matching companion for each supported Minecraft
version from [Linked Hardcore revision ee85187](https://github.com/evan6509/linked-hardcore/commit/ee85187fdadc083777631da3a35f68ba47dd6fef).
A matching Minecraft version alone does not guarantee compatibility. Manhunt
rejects older companions that lack the durable death and victory methods at startup.

Manhunt saves a suppressed hunter death with the world. If an operator stops
the hunt while a hunter is on the death screen, the hunter can still respawn
into survival. A pending world transfer, including a dragon victory, keeps
respawned players in spectator mode on the source. A temporary companion
hold also cancels any queued return to survival, without ending the hunt.

Linked Hardcore validates the protocol, generation and run in `modifier.json`
against the backend's `world-generation.json`. Manhunt closes a source only
when the companion accepts the wait or transfer request. A stale reservation
cannot end the current hunt. The ready frame echoes the accepted UUID.

## Ordering and recovery

1. Either death listener may run first. Before changing the hunt, Manhunt calls
   `LinkedHardcoreMod.preparePlayerDeath(runnerUuid)`.
2. The companion atomically commits `(serverId, generationId, playerUuid)` to
   `config/linkedhardcore/death-outbox.json`, outside resettable worlds. Repeated
   preparation of that identity returns the same event. It sends nothing yet.
3. Manhunt saves the completion, transfer latch, and `linked_death_generation`
   with the world. While Manhunt is selected, current companions delegate
   eligibility to Manhunt and send the prepared event on the server tick.
   Manhunt also prepares idle deaths before locking new starts. Companions
   calling the immediate death sender still pass through the eligibility hook.
4. On backend restart, the companion reloads the journal and sends the same
   `WORLD_PLAYER_DIED` frame over a current connection. Without a carrier it waits without clearing
   or postponing retry eligibility. A different player can carry the runner's report.
5. The proxy journals the ended source generations, pending handoff, and absolute
   accepted death count before ACK. Its existing replay restores that record;
   duplicates ACK without counting twice or starting another handoff. After commit,
   source cleanup/reset identity and generation checks prevent changing a newer run.
6. Only `WORLD_ACK` matching the deceased UUID and current generation atomically
   ends retries while retaining the terminal identity. Legacy/unrelated ACKs cannot clear it. Reports for
   retired generations remain quarantined and cannot be replayed into a new world.

The event identity intentionally uses the existing world-scoped protocol: one
world generation has one accepted linked-run termination. It does not represent
multiple independent deaths for the same player/world. Outside a hunt, ordinary
Linked Hardcore deaths use this same durable path. Hunter suppression, source
spectator locks, local manual stops, and standalone behavior remain.

## Failure model and upgrades

The regression models a process crash exactly after the native Manhunt latch is
saved and before the companion send body executes. It reloads native disk state,
discards the old messenger, and requires a byte-identical recovered report without
a new death callback. Companion integration tests additionally reconstruct both
sender and proxy around acceptance/ACK loss, counters, and handoff commit.
All fixtures are disposable; these tests do not use connected remote players.

The guarantee covers JVM/process crashes with completed atomic file replacements
preserved, not power loss. The outbox closes the write before atomic rename and
refuses a filesystem without atomic replacement; there is no end-to-end fsync
contract across backend and proxy journals. Disk corruption, partial rollback,
manual journal deletion, and changing identity under a running JVM need operator
recovery. A crash before the death intent is committed is outside this window.

Manhunt rejects an older installed companion without the preparation API before
play. An old completed runner-death latch without `linked_death_generation`
cannot prove whether its event was lost or ACKed; startup fails closed and keeps
the source intact. A mismatched generation also fails closed. Drain outstanding
work on old versions before upgrading. If an old latch already exists, preserve
all world/outbox/proxy lifecycle/counter files and reconcile them explicitly; never
clear the latch, fabricate delivery proof, or reset a world to bypass the gate.
Standalone saves and linked sources closed by another backend's transfer remain
readable. Protocol 5 proxies reject unscoped v1 death reports without ACK,
count, transfer, or reset; world-scoped v2 layouts remain readable.
