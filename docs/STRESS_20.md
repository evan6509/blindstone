# Twenty-player mixed load

This test uses two fresh flat worlds with seed 984211. Both run on the same Linux host with the same loopback guard, Java 25, Minecraft 26.3, Fabric API, simulation distance 2 and a 2 GiB server heap. The control omits Blindstone. Each run has a separate directory under `build/admission`. Leave both directories in place until the comparison finishes.

## Reproduce

Use the Linux prerequisites in the README. Run the two servers in sequence on an otherwise idle machine. Only pass `--accept-eula` if authorized to accept the Minecraft EULA for that disposable server.

```sh
./gradlew --no-daemon --max-workers=2 prepareAdmission
python3 -B -m unittest discover -s tests -p 'test_stress*.py'
python3 -B scripts/test_admission.py --accept-eula --stress --view-distance 6 --baseline
python3 -B scripts/test_admission.py --accept-eula --stress --view-distance 6
```

Substitute the two printed evidence directories in run order.

```sh
python3 -B scripts/summarize_stress.py CONTROL_DIR PROTECTED_DIR
python3 -B scripts/compare_trial_worlds.py CONTROL_DIR PROTECTED_DIR
```

## Workload

Twenty headless TCP clients rotate through four groups of five. Each group spends one round in each role.

- Each creative miner starts in a separate room and opens 12 walls. Simultaneous miners occupy every fourth floor, 12 blocks apart, outside the range for prediction corrections to another miner's edits. Every action needs a server acknowledgement, a decoded opening and visible diamond ore.
- Walkers send 180 grounded positions along parallel 36-block paths, each followed by `client_tick_end`. Server-side selectors check the endpoints. Clients must decode the leading edge of the new view.
- Travelers teleport to three previously unseen destinations. The timing ends at receipt of the destination chunk.
- Surface observers watch the mining area. The unfiltered control must show all openings. Blindstone must conceal every other player's monitored room cells from each client, including repeated updates that leave replacement stone unchanged.

Each round runs 12 bursts of five mining actions. A slow reply delays the next burst, so compare durations alongside the latency distribution. Walkers target one step every 50 ms, accounting for time spent sending packets. After a long stall they resume from the current time. Check `walk_seconds` in each round against the nine-second target. Travel, walking and mining overlap, but their completion times may differ. The harness allows up to 120 seconds for the server to save and stop after the trial.

Stress clients fully decode the fixture chunk at (0, 0). In other chunks they parse packet framing and palette headers, then consume the packed block and biome data without expanding individual indices. This reduces the work shared by the 20 clients in one Python process.

## Interpretation

`tick query` reports a rolling 100-tick window at each checkpoint. The protected runtime records its own recent p95 of charged work. Differences between server percentiles cannot isolate that cost. Mining latency starts just before the action packet is sent and includes scheduling, transport and packet decoding. Compare wall-opening times across both runs. Only the protected run has a delayed ore reveal because the control sends real ore initially.

Saved-world comparison covers shared full chunks, including the fixture and travel destinations. It checks saved block states, biomes, structures, heightmaps, block entities and scheduled ticks. It excludes clocks, lighting, player state and moving entities. These tests exercise a controlled flat world with simulated clients. Graphical transitions, natural terrain, client rendering and longer sessions still need separate checks.
