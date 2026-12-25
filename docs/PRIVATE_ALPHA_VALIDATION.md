# Blindstone private-alpha validation

The [performance follow-up](PERFORMANCE_FOLLOWUP.md) covers the latest build, the mining benchmark and saved-world comparisons. The measurements below describe the earlier development build tested on 2026-12-24. The goal is to keep undiscovered room geometry, contents and activity out of each unauthorized viewer's world data while preserving ordinary exploration. The following checks support that goal for the tested paths. Public release still needs gameplay, client profiler and multiplayer performance evidence.

## Earlier baseline verification

Run the [build and test commands](../README.md#build-and-test) first. The standalone and isolated production JARs matched byte for byte. The artifact audit verified the server metadata, pins, entrypoints and required hooks. All 113 Python tests and all 157 Minecraft GameTests passed with no skipped cases in the final run. These include two independent PLAY connections, partial and empty section updates, an exterior-to-interior transition of one block, swimming into concealed water, unavailable destination chunks, a saturated one-slot queue across reload and simultaneous Overworld and Nether delivery.

The eight-viewer synthetic mountain workloads measured their highest active p95 during ore exposure at 6.93 ms cold and 7.07 ms warm. An earlier build missed the 50 ms setup gate once at 58.12 ms during the fifteenth repeated warm setup. The retry and final run passed with the same thresholds. Setup now records player construction and send times separately. These are manually stepped server workloads. Timing variability remains a release risk.

### Installed server

The following commands each start a separate local world under `build/admission/<uuid>` after metadata preparation. Only use the acceptance flag when authorized to accept the Minecraft EULA for these disposable servers.

```sh
./gradlew --no-daemon --max-workers=2 prepareAdmission
python3 -B scripts/test_admission.py --accept-eula
python3 -B scripts/test_admission.py --accept-eula --development-denial
python3 -B scripts/test_admission.py --accept-eula --trial-viewers 8 --view-distance 6 --baseline
python3 -B scripts/test_admission.py --accept-eula --trial-viewers 8 --view-distance 6
python3 -B scripts/test_admission.py --accept-eula --trial-viewers 8 --view-distance 6 --natural --baseline
python3 -B scripts/test_admission.py --accept-eula --trial-viewers 8 --view-distance 6 --natural
python3 -B scripts/test_admission.py --accept-eula --mining-viewers 8 --view-distance 6 --baseline
python3 -B scripts/test_admission.py --accept-eula --mining-viewers 8 --view-distance 6
```

For each matching pair, use the two evidence directories printed by the harness. After both servers stop, run `python3 -B scripts/compare_trial_worlds.py CONTROL_DIRECTORY PROTECTED_DIRECTORY`. Keep the generated worlds until the comparison completes. The comparison is only meaningful for the flat worlds. Two unfiltered natural worlds already differ from each other.

The server uses Java 25, Minecraft 26.3, Loader 0.19.5 and Fabric API 0.163.0+26.3. The control omits Blindstone. Each headless TCP client uses the vanilla protocol, requests registry data, decodes chunk palettes and light array framing, declines the optional pack and acknowledges teleports, batches and keepalives. It does no rendering. Each run retains a local result, server log and network audit under its own directory. Raw results include local paths and launch arguments.

The two-client scenario checks independent views of the same ore and room air, post effects, death and respawn, Nether travel and return, active reload, 20 seconds of keepalives and a fresh join under the same identity. The development control requires the specific login rejection with zero chunks. Both passed. The ordinary clients observed 400 game ticks in the keepalive interval and the denial client received zero chunks. Both tests wait for a server command tick after vanilla readiness.

### Eight simultaneous clients

The comparison uses a flat Overworld with seed 984211, view distance 6, simulation distance 2 and a 2 GiB JVM heap limit on an Intel Core i5-9400F with 16 GiB of system memory. The Python clients and JVM share the host. Each server is instrumented with the same syscall tracing. Clients share the spawn area above a 3×3×3 room. The harness checks the source block after 20 alternating edits, teleports everyone 384 blocks away and then returns them directly into the room.

Every protected client received stone at both the buried diamond ore and the air sample. The control sent all 20 edit coordinates to each of eight clients. Blindstone sent zero across the same eight connections, including the section-update decoder. The source still contained ore and air after travel. All eight clients received the real cells when entering the room. Each client decoded 426 distinct chunk coordinates in each run. The measured Blindstone backlog went from 32 at the join checkpoint to zero at idle and remained zero at the edits and settled checkpoints.

| Measurement | Fabric API control | With Blindstone |
| --- | ---: | ---: |
| First chunk after connection, median | 1,432 ms | 2,476 ms |
| Join, p95 server tick | 14.8 ms | 23.1 ms |
| Idle, p95 server tick | 7.7 ms | 7.7 ms |
| Buried edits, p95 server tick | 12.7 ms | 12.5 ms |
| Travel, p95 server tick | 17.1 ms | 21.9 ms |
| Travel, p99 server tick | 249.6 ms | 178.6 ms |
| Settled, p95 server tick | 6.3 ms | 6.0 ms |
| Return command to decoded room chunk, median | 145 ms | 1,041 ms |
| Bytes received across all eight clients | 1,008,268 | 1,141,604 |

The first pair showed substantial join and return delays. The follow-up includes profiling and repeated trials. Each tick query covers the last 100 server ticks, so windows can overlap. Differences between percentiles cannot isolate the mod's per-tick cost. The return includes command scheduling, repositioning, chunk generation or loading, packet processing and client decoding. The follow-up measures local mining separately. Total traffic includes different elapsed durations and harness commands. The initial harness reported loading too early and provoked repeated movement corrections. These measurements use the corrected sequence with zero such warnings in both runs.

The [sanitized local results](evidence/local-validation-2026-12-24.json) include the artifact hash, individual client samples, queue and timing snapshots and the eight-viewer synthetic measurements.

## Network scope

The JavaExec interlock permits only the pinned GameTest and admission metadata entry points. The isolated runner uses a private copy and holds the GameTest configuration lock through execution. The GameTest-only Authlib fixture stays out of the production JAR. Ordinary tests use offline authentication. An unavailable services-discovery warning is expected because the JVM hosts file only resolves localhost.

The Linux launcher preloads the loopback guard, restricts AF_UNIX socket creation and checks the JVM process tree's recorded bind, listen, connect and send calls after exit. GameTests require a real listener and client connection on 127.0.0.1 port 25467. Installed servers bind a fresh loopback port. A guard denial, wrong endpoint or missing execution evidence fails the audit. This is a check on trusted test processes. It does not provide full kernel network isolation or constrain Gradle dependency downloads. No persistent server or remote workflow was launched.

## Remaining acceptance work

| Check | Evidence needed before claiming support |
| --- | --- |
| Graphical gameplay | With two ordinary 26.3 clients, cross a shaft lip, a mountain seam and the Y=64 water boundary. Mine, place blocks, open doors, use boats and minecarts and approach mobs at speed. Record visible stalls, fake collisions, lighting delays and invisible hazards alongside decoded packets. |
| Modified-client and profiler comparison | Use fresh profiles and equivalent sealed, empty and solid regions. Compare the cave map, freecam, X-ray, entity overlays and profiler with matching distance and camera settings, then enter the room as a positive control. Record client versions and residual signals. |
| Sustained multiplayer load | The natural-terrain trial covers eight synchronized clients. Repeat with independently moving groups, active storage, fluids and redstone. Capture per-tick added work, memory per player, network traffic, queue drain and the interval from an accepted local edit to a decoded reveal. The specification calls for p95 under 5 ms added work and under 100 ms local reveal at a chosen representative load. |
| Server compatibility | Validate authenticated joins, the intended proxy and each advertised mod stack on dedicated test infrastructure. Compare saved blocks, entity data and simulation against the same pre-existing world without filtering. |

Player tracking, ordinary sounds, surface clues, previously downloaded data, nearby prediction corrections and packet timing can still disclose information. The strict default below Y=64 can make unseen surface water appear solid. A client that enters the water should receive nearby real water. The graphical transition remains to be checked.
