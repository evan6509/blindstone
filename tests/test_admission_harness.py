"""Wire samples for the local client. No test server is launched here."""
import struct
from pathlib import Path
import subprocess
import sys
import unittest
from unittest.mock import Mock

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "scripts"))
try:
    from test_admission import Bot, MiningProbe, Reader, mining_sites, start_mining, travel_destinations, varint
finally:
    sys.path.pop(0)


class AdmissionHarnessTests(unittest.TestCase):
    def setUp(self):
        self.bot = object.__new__(Bot)
        self.bot.phase = "play"
        self.bot.sample_updates = []
        self.bot.mining = None

    def test_server_modes_require_explicit_acceptance(self):
        for mode in ([], ["--development-denial"], ["--trial-viewers", "8", "--baseline"], ["--mining-viewers", "2"]):
            result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/test_admission.py"), *mode],
                                    capture_output=True, text=True)
            self.assertEqual(2, result.returncode)
            self.assertIn("required: --accept-eula", result.stderr)

    def test_generated_world_trials_split_viewers_and_preserve_flat_control(self):
        for count in (2, 4, 8):
            natural = travel_destinations(count, True)
            self.assertEqual(count // 2, natural.count(24))
            self.assertEqual(count // 2, natural.count(-24))
            self.assertEqual([24] * count, travel_destinations(count, False))
        for options in (["--natural"], ["--natural", "--development-denial"]):
            result = subprocess.run([sys.executable, "-B", str(ROOT / "scripts/test_admission.py"),
                                     "--accept-eula", *options], capture_output=True, text=True)
            self.assertEqual(2, result.returncode)
            self.assertIn("requires a travel or mining trial", result.stderr)

    def test_mining_sites_are_isolated_and_within_creative_reach(self):
        for y in range(5, 58, 4):
            sites = list(mining_sites(y))
            self.assertEqual(12, len(sites))
            self.assertEqual(24, len({pos for wall, ore, _ in sites for pos in (wall, ore)}))
            for (x, h, z), ore, face in sites:
                self.assertLess((x - 8) ** 2 + (z - 8) ** 2 + 0.12 ** 2, 25)
                dx, dz = {2: (0, -1), 3: (0, 1), 4: (-1, 0), 5: (1, 0)}[face]
                self.assertEqual((x - dx, h, z - dz), ore)

    def test_mining_packet_and_acknowledgment(self):
        self.bot.send = Mock()
        self.bot.mining = MiningProbe([])
        sent = start_mining(self.bot, (10, 53, 4), 3, 15)
        self.assertEqual("move_player_rot", self.bot.send.call_args_list[0].args[0])
        action, body = self.bot.send.call_args.args
        self.assertEqual("player_action", action)
        self.assertEqual(struct.pack(">BQBB", 0, (10 << 38) | (4 << 12) | 53, 3, 15), body)
        self.bot.handle("block_changed_ack", Reader(varint(15)))
        self.assertGreaterEqual(self.bot.mining.acks[15], sent)

    def test_mining_probe_merges_chunk_single_and_section_in_wire_order(self):
        wall, ore = (10, 53, 4), (10, 53, 3)
        self.bot.mining = probe = MiningProbe([wall, ore])
        probe.section(3, [1] * 4096)
        self.bot.handle("block_update", Reader(struct.pack(">Q", (10 << 38) | (4 << 12) | 53) + varint(0)))
        change = varint(1) + varint((6863 << 12) | 0xa35)
        self.bot.handle("section_blocks_update", Reader(struct.pack(">Q", (1 << 20) | 3) + change))
        self.assertEqual(1, probe.latest(ore), "Other chunks must not contaminate samples")
        self.bot.handle("section_blocks_update", Reader(struct.pack(">Q", 3) + change))
        self.assertEqual(0, probe.latest(wall))
        self.assertEqual(6863, probe.latest(ore))
        self.assertEqual(2, probe.deltas)
        states = [1] * 4096
        states[0x54a], states[0x53a] = 0, 6863
        probe.section(3, states)
        self.assertEqual(["chunk", "section_blocks_update"], [s for _, _, s in probe.events[ore]])
        self.assertEqual(["chunk", "block_update"], [s for _, _, s in probe.events[wall]])

    def test_duplicate_hidden_delta_is_observable_even_if_state_is_unchanged(self):
        self.bot.mining = probe = MiningProbe([(10, 53, 4)])
        probe.section(3, [1] * 4096)
        self.bot.handle("block_update", Reader(struct.pack(">Q", (10 << 38) | (4 << 12) | 53) + varint(1)))
        self.assertEqual(1, probe.deltas)
        self.assertEqual(1, len(probe.events[(10, 53, 4)]))

    def test_single_update_matches_only_the_buried_cell(self):
        for x, state in [(8, 6863), (7, 1)]:
            packed = (x << 38) | (8 << 12) | 20
            self.bot.handle("block_update", Reader(struct.pack(">Q", packed) + varint(state)))
        self.assertEqual([6863], [value for _, value in self.bot.sample_updates])

    def test_section_update_matches_only_the_buried_cell(self):
        entries = varint(2) + varint((6863 << 12) | 0x884) + varint((1 << 12) | 0x885)
        for section in [0, 1, 2]:
            self.bot.handle("section_blocks_update", Reader(struct.pack(">Q", section) + entries))
        self.assertEqual([6863], [value for _, value in self.bot.sample_updates])

    def test_reject_truncated_section_update(self):
        with self.assertRaisesRegex(AssertionError, "Truncated"):
            self.bot.handle("section_blocks_update", Reader(struct.pack(">Q", 1) + varint(1)))
