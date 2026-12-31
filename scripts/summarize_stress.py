"""Extract comparable, path-free measurements from two successful --stress runs."""
import argparse
from collections import Counter
import json
import math
from pathlib import Path
import re


def percentiles(values):
    ordered = sorted(values)
    return {f"p{p}": ordered[math.ceil(len(ordered) * p / 100) - 1] for p in (50, 95, 99, 100)}


def summarize(run, baseline):
    trial = run["stress"]
    if (run["status"] != "PASS" or run["server_exit"] != 0 or run.get("network_failure")
            or run["movement_corrections"] or trial["baseline"] is not baseline
            or bool(run["artifact_sha256"]) == baseline or run["terrain"] != "flat"
            or trial["viewers"] != 20 or len(run["clients"]) != 20):
        raise ValueError("Expected clean control and protected runs in that order")
    clients = run["clients"]
    names = {c["name"] for c in clients}
    samples = trial["samples"]
    expected = {(name, seq) for name in names for seq in range(1, 13)}
    if (len(names) != 20 or any(c["error"] or not c["keepalives"] for c in clients)
            or len(samples) != 240 or {(s["miner"], s["sequence"]) for s in samples} != expected
            or len(trial["rounds"]) != 4):
        raise ValueError("Incomplete client or mining evidence")
    teleports = [ms for r in trial["rounds"] for batch in r["teleports"] for ms in batch]
    observers = [count for r in trial["rounds"] for count in r["observer_updates"]]
    if len(teleports) != 60 or len(observers) != 20 or (not baseline and any(observers)):
        raise ValueError("Incomplete travel or unexpected observer updates")
    ticks = {}
    for key in ("join", "idle", "mixed_1", "mixed_2", "mixed_3", "mixed_4", "settled"):
        line = " ".join(trial[key])
        ticks[key] = {f"p{p}": float(re.search(rf"P{p}:\s*([\d.]+)", line)[1]) for p in (95, 99)}
        if not baseline:
            report = trial[key + "_runtime"]
            if report["activeViewers"] != 20:
                raise ValueError(f"Expected 20 viewers at {key}")
            timing = report["timings"]["TICK_WORK"]
            ticks[key].update(charged_p95=round(timing["recentP95Nanos"] / 1e6, 3),
                              backlog=report["backlog"], samples=timing["recentSamples"])
    metrics = ["ack_ms", "open_ms"] if baseline else ["ack_ms", "open_ms", "reveal_ms"]
    return {
        "artifact_sha256": run["artifact_sha256"], "actions": len(samples),
        "server_tick_ms": ticks, "observer_wall_updates": observers,
        "travel_ms": percentiles(teleports), "mixed_seconds": [r["seconds"] for r in trial["rounds"]],
        "received_bytes": sum(c["received_bytes"] for c in clients),
        "checks": run["checks"], **{metric: percentiles([s[metric] for s in samples]) for metric in metrics},
        "reveal_packets": dict(Counter(s["source"] for s in samples if "source" in s)),
    }


def compare(control, protected):
    common = {key: control[key] for key in ("minecraft", "java", "loader", "fabric_api", "terrain", "observation_seconds")}
    settings = {key: control["stress"][key] for key in ("seed", "viewers", "view_distance", "destination_chunks_x")}
    if (any(protected[k] != v for k, v in common.items())
            or any(protected["stress"][k] != v for k, v in settings.items())):
        raise ValueError("Mismatched stress parameters")
    return {**common, **settings, "control": summarize(control, True), "protected": summarize(protected, False)}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("control", type=Path)
    parser.add_argument("protected", type=Path)
    args = parser.parse_args()
    print(json.dumps(compare(*(json.loads((d / "result.json").read_text()) for d in
                               (args.control, args.protected))), indent=2))
