"""Saved terrain comparison for paired disposable server trials."""
from pathlib import Path
import json
import sys
import tempfile
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
try:
    import compare_trial_worlds as worlds
finally:
    sys.path.pop(0)


class TrialWorldTests(unittest.TestCase):
    def test_saved_content_keeps_state_and_scheduled_updates(self):
        chunk = dict(DataVersion=1, Heightmaps={}, structures={}, block_entities=[], block_ticks=[], fluid_ticks=[],
                     sections=[dict(Y=1, block_states={"palette": ["air"]}, biomes={})])
        expected = worlds.content(chunk)
        self.assertEqual(expected, worlds.content(dict(chunk, LastUpdate=20, InhabitedTime=11)))
        for key in ("block_ticks", "fluid_ticks", "block_entities"):
            self.assertNotEqual(expected, worlds.content({**chunk, key: [{"id": "fixture"}]}))
        chunk["sections"][0]["block_states"] = {"palette": ["stone"]}
        self.assertNotEqual(expected, worlds.content(chunk))

    def test_trials_require_matching_settings_destinations_and_terrain(self):
        with tempfile.TemporaryDirectory() as directory:
            paths = [Path(directory) / name for name in ("control", "protected")]
            for path in paths:
                path.mkdir()
                settings = dict(baseline=path == paths[0], viewers=8, view_distance=6, seed=984211)
                result = dict(status="PASS", server_exit=0, minecraft="26.3", trial=settings)
                (path / "result.json").write_text(json.dumps(result))
            terrain = {(0, 0): b"start", (24, 0): b"end"}
            with patch.object(worlds, "scan", side_effect=[terrain, terrain]):
                self.assertEqual(worlds.compare(*paths)["compared"], 2)
            for invalid in ({}, {(0, 0): b"start"}, {**terrain, (0, 0): b"changed"}):
                with patch.object(worlds, "scan", side_effect=[terrain, invalid]), self.assertRaises(ValueError):
                    worlds.compare(*paths)
            settings["seed"] += 1
            (paths[1] / "result.json").write_text(json.dumps(result))
            with self.assertRaisesRegex(ValueError, "Mismatched"):
                worlds.compare(*paths)
