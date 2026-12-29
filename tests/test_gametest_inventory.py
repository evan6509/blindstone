"""Check isolated evidence without launching a world or relying on past reports."""
import sys
import unittest
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / 'scripts'))
try:
    from run_isolated_tests import check_inventory, required_cases
finally:
    sys.path.pop(0)


class GameTestInventory(unittest.TestCase):
    def test_full_source_inventory(self):
        expected = required_cases(ROOT)
        self.assertIn('blindstone_tests:packet_filter_game_tests_ordinary_edits_keep_cached_terrain_equal_to_afull_rescan', expected)
        report = ET.Element('testsuite')
        for case in sorted(expected):
            ET.SubElement(report, 'testcase', name=case)
        self.assertEqual(check_inventory(ROOT, report), expected)

    def test_missing_or_duplicate_test_is_rejected(self):
        report = ET.Element('testsuite')
        for name in required_cases(ROOT):
            ET.SubElement(report, 'testcase', name=name)
        removed = next(case for case in report if ':configuration_game_tests_' in case.get('name'))
        report.remove(removed)
        with self.assertRaises(ValueError):
            check_inventory(ROOT, report)
        report.extend([removed, removed])
        with self.assertRaises(ValueError):
            check_inventory(ROOT, report)
