"""Stress clients may skip materializing off-site blocks, but must consume their wire data."""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
try:
    from test_admission import Reader, palette, varint
finally:
    sys.path.pop(0)


class StressPaletteTests(unittest.TestCase):
    def test_fast_path_has_the_same_field_boundary_as_full_decoding(self):
        for bits, header, count in ((0, varint(6863), 0), (4, b"\x01\x01", 256), (15, b"", 1024)):
            data = bytes([bits]) + header + bytes(8 * count)
            for expand in (True, False):
                reader = Reader(data + b"X")
                states = palette(reader, 4096, 8, expand=expand)
                if expand:
                    self.assertEqual(4096, len(states))
                else:
                    self.assertIsNone(states)
                self.assertEqual(b"X", reader.read(1))
                reader.end()
            with self.assertRaisesRegex(AssertionError, "Truncated"):
                palette(Reader(data[:-1]), 4096, 8, expand=False)
