# Blindstone performance follow-up, 2026-12-24

## Latest build

The [latest measurements](evidence/performance-final-2026-12-24.json) cover the installed private alpha with SHA-256 `8aabf7ad7af4b633443f5f6547aec67851c0e560b6dde0b0a811e5967f3fd684`. The machine was otherwise idle. Every trial used eight local clients, view distance 6 and a 2 GiB server heap. Values are from one run each, so small differences between columns are not meaningful.

| Measurement | Flat, Fabric API | Flat, Blindstone | Natural, Fabric API | Natural, Blindstone |
| --- | ---: | ---: | ---: | ---: |
| First chunk, median | 1,301 ms | 1,555 ms | 1,380 ms | 2,138 ms |
| Room on return, median | 140 ms | 600 ms | 146 ms | 811 ms |
| Server tick at join, p95 | 11.1 ms | 21.2 ms | 47.5 ms | 53.7 ms |
| Server tick at idle, p95 | 7.6 ms | 8.3 ms | 9.9 ms | 10.8 ms |
| Server tick while traveling, p99 | 343.8 ms | 184.6 ms | 954.2 ms | 978.3 ms |
| Blindstone's charged work at join, p95 | None | 5.13 ms | None | 7.04 ms |
| Blindstone's charged work after join, highest p95 | None | 0.51 ms | None | 0.92 ms |
| Buried edits seen by each client, of 20 | 20 | 0 | 20 | 0 |
| Received bytes, all clients | 1,001,040 | 1,138,573 | 18,181,417 | 3,446,336 |

The long travel ticks also occur without Blindstone, so they come from world generation and loading.

In the mining trial, ore appeared after a median of 54.3 ms, p95 89.1 ms and worst 105.7 ms across 168 actions, all through single block updates. Walls opened at p95 88.4 ms, compared with 80.3 ms without the mod. Charged work was 5.09 and 5.01 ms p95 in the two rounds. The observer received none of the hidden edits.

The provisional 100 ms p95 reveal goal was met on this host. The provisional 5 ms goal for added work was slightly exceeded while mining and exceeded while eight players joined at once. Normal login with death, respawn, Nether travel and reload passed, and the development build refused a login with zero chunks. No trial reported movement corrections.

### Saved worlds

All 578 flat travel chunks and all 289 flat mining chunks matched their unfiltered controls. Natural worlds cannot be compared this way: two unfiltered runs already differed from each other in 576 of 867 chunks, because fluids, block ticks and generation order vary. Runs with Blindstone differed from unfiltered runs in 548 to 591 chunks, which is the same range. This shows no sign of world changes, but it does not prove their absence on natural terrain.

### Timing tests

Five consecutive full suites ran on the idle machine with the original limits. Four passed all 180 tests. The fifth failed one gate: the cold four-cell edit measured 10.03 ms against a 10 ms limit. That event has five active frames, so its p95 is its slowest frame, and that frame contained an 8 ms garbage collection and 2.2 ms of server-thread CPU time. The other four suites measured 3.5 to 3.8 ms for the same event. An occasional failure of this kind should still be expected, and more often on a busy machine.

Before these runs, simulated players were discarded without the cleanup Minecraft performs at logout. All 167 of them stayed in memory during the warm mountain test, which held about 140 MB of advancement data and lengthened garbage collections to 50 ms. The tests now perform that cleanup. The production JAR was not changed by this fix, and a heap histogram found no Blindstone session data retained after its viewers left.

### Changes in this build

- Light propagation runs on worker threads. The server thread still captures the world and assembles packets.
- A block change only restarts work it can affect. Machinery moving in view no longer delays a joining player until the client is disconnected.
- On a slow host, delayed deliveries take turns with sight checks, so every joining player receives lighting time.

[Implementation details](IMPLEMENTATION.md#what-a-block-change-invalidates) describe the rules and the remaining slow-host limit.

## Earlier build

The rest of this page describes the previous build and is kept for comparison.

The [recorded measurements](evidence/performance-followup-2026-12-24.json) cover the installed private alpha with SHA-256 `73792a66d55ccfa71c576941652233a52516eab91592c5549bb3ff4e0e207960`. The [earlier local build](PRIVATE_ALPHA_VALIDATION.md) is the protected comparison. Each trial used a disposable offline server and eight local TCP clients on the same host. The flat world used seed 984211, view distance 6, simulation distance 2 and a 2 GiB JVM heap limit. See the [reproduction commands](PRIVATE_ALPHA_VALIDATION.md#installed-server).

## Mining

Seven creative players each opened 12 walls in each of two fresh underground rooms. An eighth player watched from the surface. The clients waited for a quiet chunk stream before each round. Each burst waited for all seven acknowledgements, open walls and visible ores. A slow response lengthens the trial. These timings start at the client action and end when the client decodes the relevant packet. They include network and server scheduling and exclude rendering.

| Mining metric | Fabric API | Earlier Blindstone | Previous build |
| --- | ---: | ---: | ---: |
| Wall opens, p95 | 88.2 ms | 81.1 ms | 75.9 ms |
| Ore appears, median | Already visible | 1,787.6 ms | 46.2 ms |
| Ore appears, p95 | Already visible | 9,457.0 ms | 76.2 ms |
| Ore appears, worst | Already visible | 9,687.1 ms | 84.2 ms |

All 168 reveals arrived through individual block updates. At the two checkpoints, p95 time charged to Blindstone was 5.32 ms and 4.79 ms. The queue was empty at both checkpoints.

The final mining run met the provisional 100 ms p95 goal on this host. The first round exceeded the 5 ms work target. The Fabric API control sent every buried wall change to the observer. The ore was already visible in that control. With Blindstone, the observer saw replacement stone across both rooms and received zero monitored edit coordinates. No run reported movement corrections.

## Joining and returning underground

The clients joined above a sealed room, observed 20 buried edits, traveled 384 blocks away and returned into the room. All eight received the true room air and ore on return. Filtering prevented all 160 distant edit notifications. The unfiltered clients received all 160.

| Travel metric | Fabric API | Earlier Blindstone | Previous build |
| --- | ---: | ---: | ---: |
| First chunk, median | 1,285 ms | 2,476 ms | 1,447 ms |
| Room on return, median | 128 ms | 1,041 ms | 506 ms |
| Server tick at join, p95 | 11.6 ms | 23.1 ms | 25.4 ms |
| Server tick at idle, p95 | 7.1 ms | 7.7 ms | 9.6 ms |
| Total chunk packets | 3,440 | 3,470 | 3,637 |
| Received bytes | 1,011,348 | 1,141,604 | 1,170,599 |

An intermediate run delivered 4,111 chunk packets. After adding the check for redundant public packets, the next run delivered 3,637. At join, p95 charged work was 7.30 ms. The backlog went from 16 chunks at join to 0 at idle.

The new travel run delivered 167 more chunk packets than the earlier build. It improved cold return time, while whole-server p95 at join rose from 23.1 to 25.4 ms. Join work and total traffic remain optimization priorities. These are separate server starts. The cold return includes command execution, chunk availability, travel and decoding. Its timing is distinct from mining in an already delivered room. Whole-server tick percentiles come from the last 100 ticks at each checkpoint. The mod reports time charged to its own work budget over the last 100 completed ticks. The two measurements cover different work and can have slightly different end times.

## What changed

- A Java Flight Recorder profile of the earlier build found lighting preparation in 171 of 203 sampled server-thread stacks involving Blindstone. This counts sampled stacks. Nested methods can appear in the same sample.
- Terrain classification reuses directional extrema and smaller passes over the same columns. A direct reference implementation checks the results. Visibility snapshots copy loaded section rows and enumerate reachable candidates in the existing order.
- A verified flat roof with full sky above and no potential private light sources can skip propagation. Sloped or open roofs, uncertain light and authorized emitters use the general solver. Same-dimension corrections keep settled chunks only when their contents and lighting are independent of old discoveries.
- Newly exposed ore can use a filtered block update after a per-viewer eye check. The first center-only experiment delivered 56 of 168 directly. Reusing the normal face samples covered angled breaks as well. The scheduler also avoids beginning a large snapshot near the end of a tick. See [implementation details](IMPLEMENTATION.md#mining-through-a-new-opening).

## Earlier regression coverage and limits

The production JAR passed the metadata audit and matched the isolated build byte for byte. All 166 GameTests and 119 Python tests passed. Normal admission, death, respawn, Nether travel, reload, 420 server ticks during the keepalive check and reconnect passed. Development admission was denied with zero chunks. The loopback audit passed. The automated workshop fixture compared serialized chunk and light data for solid rock, an empty room and concealed storage across chunk and section boundaries. Replaying packets into a client chunk also checked that storage and sign data disappear when a concealed chunk replaces a revealed one.

After shutdown, all 578 full travel chunks and all 289 full mining chunks matched the corresponding control across block states, biomes, heightmaps, structures, block entities and pending block and fluid ticks. The comparison excludes clocks, player records, entities stored separately and asynchronous light arrays. This flat fixture offers limited coverage of block entities and scheduled activity.

An earlier attempt on the same production build missed the warm eight-viewer four-cell edit threshold. The slow frame spent 25.14 ms in wall time and 1.34 ms on the server thread’s CPU. A 24 ms garbage collection overlapped it. With 14 active samples the nearest-rank p95 was the maximum. The same run also identified a test that incorrectly expected the player’s own private chunk to qualify as public. The corrected test uses a separate chunk beyond the player’s lighting halo and checks both an explicit resend and a public glowstone edit.

The synthetic eight-viewer mountain suite passed its existing thresholds on the rerun. In the cold run, active-frame p95 was 3.42 ms during ore exposure and peaked at 5.70 ms during initial delivery. With a shared warm cache, active-frame p95 was 3.49 ms during ore exposure and peaked at 5.45 ms during the four-block edit burst. Synthetic refreshes do not measure player-visible latency.

The provisional 5 ms added-work and 100 ms reveal targets require representative multiplayer evidence. These local trials exercise a fixed flat world and synchronized players. Independent movement, sustained redstone and fluid activity, graphical play, client profiler signals, authenticated login, proxies and additional mod stacks still need the [remaining acceptance checks](PRIVATE_ALPHA_VALIDATION.md#remaining-acceptance-work).
