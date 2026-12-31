# Manhunt for Spigot, Paper, Purpur and Folia

One Java 25 plugin JAR targets Minecraft 26.2 and 26.3 on all four platforms.
It runs a single standalone hunt across the server's loaded worlds. Vanilla
clients can play. This directory has its own Gradle settings and uses the
repository wrapper. The release workflow sets `MANHUNT_VERSION` for the plugin
and checks the version in `plugin.yml` when combining artifacts.

## Build and install

With `JAVA_HOME` pointing to JDK 25, run from the repository root.

```sh
./gradlew -p server-plugin --no-daemon --max-workers=1 build
```

Copy **only** `server-plugin/build/libs/manhunt-server-<version>.jar` into the
stopped server's `plugins/` directory and start the server normally. No Fabric
API, proxy, client mod or companion plugin is required. Run `/manhunt status`
to check that the command registered. Run `/manhunt stop` before removing the
plugin during an active hunt so it can restore the locator bar.

## Commands

| Command | Permission | Default |
| --- | --- | --- |
| `/manhunt start <player>` | `manhunt.manage` | Operators |
| `/manhunt stop` | `manhunt.manage` | Operators |
| `/manhunt` or `/manhunt status` | `manhunt.status` | Everyone |
| `/manhunt compass` | `manhunt.compass` | Everyone, restricted to active hunters |

Start with an exact online name such as `/manhunt start Alex`. The runner must
be alive and can start alone. Everyone else hunts, including players who join
later. Hunters receive a compass at start, on join and after respawn. A carried
compass, including one in the offhand or on the cursor, prevents duplicates.
With full storage a new compass drops at the hunter's feet with pickup reserved
for that player. Repeated requests reuse nearby owned drops. There is no
replacement cooldown. Issued trackers are removed when retired. They cannot
be used as payment for trades or ingredients in crafting grids or crafters.

Runner death awards the hunters a win. An Ender Dragon defeat credited by
Bukkit to the runner awards the runner a win. The plugin records the hunt on
the dragon when its dying flight begins to prevent a late death event from
winning a different hunt. Hunter deaths leave the hunt running. Wins and
manual stops end the hunt in place.

## Tracking and recovery

- The first sample records the runner's block and world. Further samples occur
  every 1,200 server ticks. Joining, respawning, requesting a compass or
  changing dimensions reuses the recorded location. A missing or dead runner
  leaves the previous sample in place. The needle spins outside the target
  world. The tooltip gives the world key and coordinates.
- Only compasses carrying the plugin's persistent marker are updated. A sweep
  every 20 ticks checks player slots, cursors, ender chests and open containers.
  The runner's private compasses are cleared. Shared chests viewed by the
  runner are left alone. Dropped items, closed chests and offline inventories
  are processed when accessible again.
- The locator bar is disabled across loaded worlds for the hunt. Each world's
  original value is recorded before the change. A world unloaded at the end
  has its pending restoration applied when loaded again. The world also
  carries a marker with its original setting for crash recovery.
- Keep `plugins/Manhunt/<primary-world-UUID>.properties` with the world backup.
  Preserve any legacy `.properties.finished` receipt. The plugin retries
  pending writes at shutdown.
  The plugin writes via an atomic file replacement. It resumes an active hunt
  and its last snapshot after restart, starting a new 1,200-tick interval.
  A malformed save disables the plugin and is preserved for recovery.
- If saving a stop or win fails, the plugin reports the failure, blocks new
  hunts and retries every 20 ticks. Preserve the matching `.properties.ended`
  file with the save if present. This receipt prevents a completed run from
  resuming if the main save could not be replaced. If both writes fail, keep
  the server running and restore storage access so the retry can succeed.
- On Folia the global scheduler owns state, the clock and game rules. Player
  work follows the entity scheduler, so samples and delivery can take extra
  ticks while a region is delayed or a player is moving between regions.
  Retired tasks cannot commit a new hunt. Block inventory work checks region
  ownership, including both halves of a double chest. Moving inventories
  follow their entity. A container that cannot be safely accessed is skipped
  until a later sweep.

## Verification and scope

The build runs each API in a separate test process with the packaged JAR.
The common source compiles against Spigot 26.2. Only the Folia adapter compiles
against Folia. The API checks resolve referenced Bukkit and scheduler members,
verify Java 25 class files, and check the plugin descriptor and archive contents.
JUnit tests use simulated players, inventories, worlds and callbacks.

| Platform API | 26.2 | 26.3 |
| --- | --- | --- |
| Spigot | 26.2-R0.1-SNAPSHOT, build 13 | 26.3-R0.1-SNAPSHOT, build 12 |
| Paper | 26.2.build.135-stable | 26.3.build.278-stable |
| Purpur | 26.2.build.2633-stable | 26.3.build.2662-stable |
| Folia | 26.2.build.7-beta | 26.3.build.31-stable |

An additional local probe exercised the unmodified scheduler sources from both
Folia development bundles with simulated server objects, ownership checks and
chunk task queues. It checked 1,200 global ticks, queued and already-retired
entities, and region dispatch at negative chunk coordinates. This separate
probe is outside the Gradle test suite.

No Minecraft server was started and no connected-player gameplay was tested.
On a disposable server, verify operator permissions, full inventories, a
cross-dimension snapshot with two players, restarts, both win paths and
restoration of mixed locator settings. On Folia place the players in separate
regions and disconnect the selected runner while start is pending.

This port does not import Fabric saves or item markers. Velocity rotation,
Linked Hardcore, automated runner selection, world transfers, resets and
publication of this JAR are outside the standalone plugin.
