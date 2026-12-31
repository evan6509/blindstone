"""Exercise the 20-player schedule, client packets and leakage checks without a JVM."""
import json
from pathlib import Path
import struct
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import Mock, patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
try:
    import compare_trial_worlds as worlds
    import test_admission as harness
    import summarize_stress as summary
finally:
    sys.path.pop(0)


class StressTests(unittest.TestCase):
    def test_disposable_server_options(self):
        for options, message in (
                ([], "--accept-eula"),
                (["--accept-eula", "--natural"], "requires a travel or mining trial"),
                (["--accept-eula", "--mining-viewers", "2"], "not allowed"),
                (["--accept-eula", "--development-denial"], "exclude the development denial")):
            process = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/test_admission.py"),
                                      "--stress", *options], capture_output=True, text=True)
            self.assertEqual(2, process.returncode)
            self.assertIn(message, process.stderr)

    def test_rotation_covers_every_role_once_per_player(self):
        players = list(range(20))
        rounds = [harness.stress_groups(players, stage) for stage in range(4)]
        for groups in rounds:
            self.assertEqual([5] * 4, list(map(len, groups)))
            self.assertCountEqual(players, sum(groups, []))
            floors = sorted(harness.stress_floor(i) for i in groups[0])
            self.assertTrue(all(b - a >= 12 for a, b in zip(floors, floors[1:])))
        for role in zip(*rounds):
            self.assertCountEqual(players, sum(role, []))

    def test_every_mine_has_a_unique_sealed_room(self):
        floors = [harness.stress_floor(i) for i in range(20)]
        self.assertTrue(all(y + 3 <= next_y for y, next_y in zip(floors, floors[1:])))
        cells = {(8, y + 1, 8) for y in floors}
        for y in floors:
            for wall, ore, _ in harness.mining_sites(y + 1):
                cells.update([wall, ore])
        self.assertEqual(500, len(harness.MiningProbe(cells).events))

    def test_hidden_delta_and_transient_chunk_leak_cannot_be_masked(self):
        own, other = (8, 2, 8), (8, 5, 8)
        for source in ("block_update", "section_blocks_update", "chunk"):
            probe = harness.MiningProbe([own, other])
            probe.record(own, 0, "block_update")
            probe.record(other, 1, "chunk")
            harness.check_private_rooms(probe, 1, 1)
            probe.record(other, 0 if source == "chunk" else 1, source)
            probe.record(other, 1, "chunk")
            with self.assertRaises(AssertionError):
                harness.check_private_rooms(probe, 1, 1)

    def test_explorers_send_grounded_positions_in_separate_lanes(self):
        walkers = [Mock() for _ in range(5)]
        with patch.object(harness.time, "sleep"):
            harness.walk(walkers, 512.5)
        for lane, bot in enumerate(walkers):
            self.assertEqual(360, bot.send.call_count)
            for i, call in enumerate(bot.send.call_args_list[::2], 1):
                self.assertEqual(("client_tick_end",), bot.send.call_args_list[2 * i - 1].args)
                packet, payload = call.args
                self.assertEqual("move_player_pos", packet)
                self.assertEqual((512.5 + i * .2, 80, 2.5 + 2 * lane, 1), struct.unpack(">dddB", payload))

    def test_saved_world_comparison_requires_every_stress_destination(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / name for name in ("control", "protected")]
            for path in paths:
                path.mkdir()
                settings = dict(baseline=path == paths[0], viewers=20, view_distance=6, seed=984211,
                                destination_chunks_x=[-32, 34])
                result = dict(status="PASS", server_exit=0, minecraft="26.3", stress=settings)
                (path / "result.json").write_text(json.dumps(result))
            terrain = {(0, 0): b"spawn", (-32, 0): b"teleport", (34, 0): b"walk"}
            with patch.object(worlds, "scan", return_value=terrain):
                self.assertEqual(worlds.compare(*paths)["compared"], 3)
            for missing in terrain:
                incomplete = {key: state for key, state in terrain.items() if key != missing}
                with patch.object(worlds, "scan", side_effect=[terrain, incomplete]):
                    with self.assertRaisesRegex(ValueError, "Missing full chunks"):
                        worlds.compare(*paths)


class StressSummaryTests(unittest.TestCase):
    def fixture(self, baseline):
        clients = [dict(name=f"Stress{i}", error=None, received_bytes=50, keepalives=1) for i in range(20)]
        samples = [dict(miner=c["name"], sequence=n, ack_ms=1, open_ms=2) for c in clients for n in range(1, 13)]
        if not baseline:
            for sample in samples:
                sample.update(reveal_ms=3, source="block_update")
        rounds = [dict(seconds=9, teleports=[[100] * 5] * 3, observer_updates=[60 if baseline else 0] * 5)
                  for _ in range(4)]
        trial = dict(viewers=20, baseline=baseline, view_distance=6, seed=984211, destination_chunks_x=[-32, 34],
                     samples=samples, rounds=rounds)
        for key in ("join", "idle", "mixed_1", "mixed_2", "mixed_3", "mixed_4", "settled"):
            trial[key] = ["P95: 15.3 ms, P99: 17.1 ms"]
            if not baseline:
                trial[key + "_runtime"] = dict(activeViewers=20, backlog=1, timings={
                    "TICK_WORK": dict(recentP95Nanos=4200000, recentSamples=100)})
        return dict(status="PASS", server_exit=0, movement_corrections=0, terrain="flat", clients=clients,
                    minecraft="26.3", java="25", loader="0.19.5", fabric_api="0.163.0+26.3", observation_seconds=20,
                    artifact_sha256=None if baseline else "a" * 64, stress=trial, checks=[])

    def test_separates_control_wall_timings_from_reveals(self):
        report = summary.compare(self.fixture(True), self.fixture(False))
        self.assertNotIn("reveal_ms", report["control"])
        self.assertEqual(240, report["protected"]["reveal_packets"]["block_update"])
        self.assertEqual(4.2, report["protected"]["server_tick_ms"]["mixed_2"]["charged_p95"])
        self.assertEqual(19, summary.percentiles(range(1, 21))["p95"])

    def test_rejects_incomplete_or_mismatched_results(self):
        control = self.fixture(True)
        for change in (dict(status="FAIL"), dict(server_exit=1), dict(network_failure="denied"),
                       dict(observation_seconds=30), dict(movement_corrections=1)):
            with self.assertRaises(ValueError):
                summary.compare(control, {**self.fixture(False), **change})
        protected = self.fixture(False)
        protected["stress"]["samples"][0]["sequence"] = 2
        with self.assertRaises(ValueError):
            summary.compare(control, protected)
