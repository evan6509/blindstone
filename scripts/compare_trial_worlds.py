"""Compare saved terrain from paired, stopped, local test_admission.py load trials."""
import argparse
import hashlib
import json
from pathlib import Path
import zlib

from test_admission import MAX_FRAME, Reader


def content(chunk):
    # Exclude clocks, residency and asynchronously maintained lighting.
    result = {key: chunk[key] for key in (
        "DataVersion", "Heightmaps", "structures", "block_entities", "block_ticks", "fluid_ticks")}
    result["sections"] = sorted(
        (section["Y"], section["block_states"], section["biomes"])
        for section in chunk["sections"] if "block_states" in section or "biomes" in section)
    if not result["sections"]:
        raise ValueError("Full chunk has no terrain")
    return result


def scan(run):
    region = run / "world/dimensions/minecraft/overworld/region"
    chunks = {}
    for path in region.glob("r.*.*.mca"):
        _, rx, rz, _ = path.name.split(".")
        with path.open("rb") as file:
            locations = Reader(file.read(4096))
            for slot in range(1024):
                sector = int.from_bytes(locations.read(3), "big")
                capacity = locations.number("B") * 4096
                if not sector and not capacity:
                    continue
                file.seek(sector * 4096)
                length = int.from_bytes(file.read(4), "big")
                if sector < 2 or not 1 < length <= capacity - 4 or file.read(1) != b"\x02":
                    raise ValueError(f"Expected an inline zlib chunk at {path.name} slot {slot}")
                decoder = zlib.decompressobj()
                data = decoder.decompress(file.read(length - 1), MAX_FRAME)
                if not decoder.eof or decoder.unused_data:
                    raise ValueError("Malformed or oversized region payload")
                reader = Reader(data)
                if reader.read(3) != b"\x0a\x00\x00":
                    raise ValueError("Expected an unnamed root compound")
                chunk = reader.nbt(10)
                reader.end()
                pos = (32 * int(rx) + slot % 32, 32 * int(rz) + slot // 32)
                if pos != (chunk["xPos"], chunk["zPos"]):
                    raise ValueError(f"Misplaced chunk at {pos}")
                if chunk["Status"] == "minecraft:full":
                    encoded = json.dumps(content(chunk), sort_keys=True, default=bytes.hex).encode()
                    chunks[pos] = hashlib.sha256(encoded).digest()
    return chunks


def compare(control, protected):
    a, b = (json.loads((path / "result.json").read_text()) for path in (control, protected))
    scenario = next((key for key in ("stress", "mining") if key in a), "trial")
    for run, baseline in ((a, True), (b, False)):
        if (run["status"] != "PASS" or run["server_exit"] != 0 or scenario not in run
                or run[scenario]["baseline"] is not baseline):
            raise ValueError("Expected a passing control and a passing protected run of the same scenario")
    def destinations(run):
        return run[scenario].get("destination_chunks_x", [24] * run[scenario]["viewers"])

    if (a.get("terrain", "flat") != b.get("terrain", "flat") or destinations(a) != destinations(b) or
            a["minecraft"] != b["minecraft"] or any(a[scenario][key] != b[scenario][key]
            for key in ("viewers", "seed", "view_distance"))):
        raise ValueError("Mismatched trial settings")
    original, filtered = scan(control), scan(protected)
    shared = original.keys() & filtered.keys()
    required = {(0, 0)}
    if scenario in ("trial", "stress"):
        required.update((cx, 0) for cx in a[scenario].get("destination_chunks_x", [24]))
    if not required <= shared:
        raise ValueError("Missing full chunks at trial destinations")
    changed = sorted(pos for pos in shared if original[pos] != filtered[pos])
    if changed:
        raise ValueError(f"Saved terrain differs in {len(changed)} full chunks, first at {changed[0]}")
    return {"scenario": scenario, "control_full": len(original), "protected_full": len(filtered),
            "compared": len(shared), "differences": 0}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("control", type=Path)
    parser.add_argument("protected", type=Path)
    args = parser.parse_args()
    print(json.dumps(compare(args.control, args.protected)))
