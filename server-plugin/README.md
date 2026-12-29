# Blindstone server plugin

This partial Java 25 port filters **nearby non-player entities per viewer** in
Overworld-type worlds. It uses Bukkit visibility APIs. It never edits blocks,
changes entity properties, or rewrites packets. Clients need no mod.

**Terrain is fully exposed.** The plugin does not conceal ores, caves, air,
blocks, inventories, block entities, lighting, heightmaps, biomes or seeds.
It does not implement the Fabric packet filter or prevent a client from
remembering anything it has received.

## Build and install

Set `JAVA_HOME` and `PATH` to a JDK 25. From the repository root run

```sh
./gradlew -p server-plugin --no-daemon --max-workers=1 build
```

The standalone build uses the repository's Gradle wrapper. It runs all
platform tests. The first build needs the declared Maven repositories,
including the Folia development bundles for scheduler tests. With a populated
cache, add `--offline`.

1. Stop a Java 25 Spigot, Paper, Purpur or Folia server for Minecraft 26.2 or 26.3.
2. Copy only `server-plugin/build/libs/blindstone-server-0.1.0.jar` to its
   `plugins/` directory. No Fabric or packet library is required.
3. Start the server normally. Check the enable log and run `/blindstone status`.
   Use a full restart for upgrades and removal. Avoid hot reloads.

The policy is fixed in this version. Players and console with
`blindstone.admin` (operators by default) can use these commands.

| Command | Effect |
| --- | --- |
| `/blindstone` or `/blindstone status` | Print the static scope of filtering. |
| `/blindstone reset` | Forget recent sight and restart the search cursor for all viewers on their next scan. Existing hides stay in place pending a new check. |

Commands provide no location queries, terrain data, target lists or counts.
There is no operator viewing bypass.

## Visibility policy

- In worlds with environment `NORMAL`, each viewer gets a scan starting one
  tick after scheduling and then every five ticks. A target must be a Bukkit
  mob, armor stand, item frame, boat or minecart. Players, dropped items,
  projectiles, displays, passengers and occupied vehicles are excluded.
- The normal radius is 32 blocks in three dimensions, measured between entity
  locations. Within four blocks, even through walls, Blindstone releases its
  own hide for safety. It also releases eligible hides outside the active radius.
  Nether and End worlds are outside scope.
- A clear `Player.hasLineOfSight` reveals the target to that viewer. This is
  server line of sight in any direction. Transparent blocks, partial cover,
  third-person views and client rendering may disagree with the server check.
  After a sighting, two further scan passes allow brief occlusion. The next
  blocked check after that hides the target again. Proximity alone grants no
  lasting sight. Sightings are in memory only.
- Each pass visits up to 32 entries in the server's nearby list on a rotating
  basis and separately reviews up to 16 hidden entries for rediscovery. Each
  viewer has at most 128 recent sight records and 128 hides. New hides are
  skipped at capacity. The server still constructs the whole nearby list,
  so query cost depends on local density. Crowds can delay both hiding and
  revealing entities, including hostile mobs and close targets.
- Blindstone skips default-hidden entities and does not take over an existing
  hide from another plugin. It pairs its own `hideEntity` calls with
  plugin-scoped `showEntity` calls so another plugin's hide remains effective.

## Scheduling and limits

Spigot runs on the main thread. Paper, Purpur and Folia use the viewer's
entity scheduler. A task follows the player across regions. Before a nearby
query the plugin checks ownership of the padded area, reducing the radius to
16 or 8 blocks or skipping the query if necessary. It checks target ownership
before reading an entity and checks loaded chunks around the sight path
before tracing. Missing chunks defer that check. The plugin requests no chunk
loads or tickets.

Teleport and respawn discard recent sight. Long teleports over 64 blocks and
world transfers attempt to release local hides before departure. A remote
target can stay hidden and occupy a slot until both entities are owned
together again or the reference expires. Quit and shutdown cancel tasks and
release accessible hides. Retirement drops the session without touching
world state. A stale callback cannot act for a new connection. During Folia
disable, off-region hides cannot safely be released synchronously and may
persist until disconnect. A fresh connection starts with no saved state.

**This is best-effort visibility control.** An entity can be sent on initial
tracking, between scans, during travel, when out of scope or when budgets
are exhausted. Sounds, particles, relationships, other plugins' packets and
other clues can reveal activity. Server AI, damage, collisions and interactions
continue normally. There is no protection against packet recording or player ESP.

## Verification

The common code compiles against Spigot 26.2 and the isolated scheduler
adapter against Folia 26.2. The packaged JAR was tested in separate JVMs
with the following individual APIs, using Temurin 25.0.3+9 and Gradle 9.6.1.

| Platform | Minecraft 26.2 | Minecraft 26.3 |
| --- | --- | --- |
| Spigot | 26.2-R0.1-20260915.151451-13 | 26.3-R0.1-20261208.093510-12 |
| Paper | 26.2.build.135-stable | 26.3.build.278-stable |
| Purpur | 26.2.build.2633-stable | 26.3.build.2662-stable |
| Folia | 26.2.build.7-beta | 26.3.build.31-stable |

The build pins timestamped Spigot snapshots and checks their SHA-256 digests before compilation and tests.

- 26.2 — `8c7bd2071d8fb85afa1331b3aa240a8507a73b5f661fa7084edcd06a2d9725f8`
- 26.3 — `41f378819cdcac9cdb773d5573e6cac5f2ad4db93bdd14a4ba9f4575ac0cd4d5`

Tests inspect the descriptor, bytecode and API references, then exercise
independent viewers, occlusion, rediscovery, capacity, safety, unload checks,
plugin-scoped hides, reset and session changes with simulated server objects.
Both Spigot JavaPluginLoaders load and enable the JAR on mocked servers.
Both Folia tests compile the matching development bundle's entity scheduler
and run it on simulated region threads with test handles for migration,
ownership, cancellation and retirement. Test fixtures stay out of the JAR.

No live server, world or client was used. Actual tracking, collision-based
sight, plugin interactions, visual behavior and production performance remain
unverified in gameplay.
