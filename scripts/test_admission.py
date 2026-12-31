#!/usr/bin/env python3
"""Bounded, offline, loopback-only 26.3 admission test against the installed production JAR.

Run `./gradlew prepareAdmission` first. No client mod, shared in-process registries, development
flag, proxy, or existing server is used. This protocol client does not render or download packs.
"""
import argparse
from collections import Counter
from concurrent.futures import ThreadPoolExecutor
import hashlib
import io
import json
import math
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import threading
import time
import traceback
import uuid
import zlib

import guarded_java

ROOT = Path(__file__).resolve().parents[1]
MAX_FRAME = 8 * 1024 * 1024


def varint(value):
    value &= 0xffffffff
    out = bytearray()
    while value > 127:
        out.append((value & 127) | 128)
        value >>= 7
    return bytes(out) + bytes([value])


def string(value):
    data = value.encode()
    return varint(len(data)) + data


class Reader:
    def __init__(self, data):
        self.stream = io.BytesIO(data)

    def read(self, count):
        assert 0 <= count <= MAX_FRAME, f"Invalid field size: {count}"
        data = self.stream.read(count)
        assert len(data) == count, "Truncated packet"
        return data

    def number(self, fmt):
        return struct.unpack(">" + fmt, self.read(struct.calcsize(fmt)))[0]

    def vint(self):
        value = 0
        for shift in range(0, 35, 7):
            part = self.number("B")
            value |= (part & 127) << shift
            if not part & 128:
                return value
        raise AssertionError("Overlong VarInt")

    def text(self):
        return self.read(self.vint()).decode()

    def nbt(self, kind=None, depth=0):
        assert depth < 64, "NBT nesting exceeded"
        if kind is None:
            kind = self.number("B")
        formats = {1: "b", 2: "h", 3: "i", 4: "q", 5: "f", 6: "d"}
        if kind == 0:
            return None
        if kind in formats:
            return self.number(formats[kind])
        if kind == 7:
            return self.read(self.number("i"))
        if kind == 8:
            return self.read(self.number("H")).decode()
        if kind == 9:
            item, count = self.number("B"), self.number("i")
            assert 0 <= count <= 100000
            return [self.nbt(item, depth + 1) for _ in range(count)]
        if kind == 10:
            result = {}
            while (item := self.number("B")) != 0:
                name = self.read(self.number("H")).decode()
                result[name] = self.nbt(item, depth + 1)
            return result
        if kind in (11, 12):
            count = self.number("i")
            assert 0 <= count <= 100000
            return [self.number("i" if kind == 11 else "q") for _ in range(count)]
        raise AssertionError(f"Unknown NBT tag {kind}")

    def end(self):
        assert not self.stream.read(1), "Unconsumed audited packet fields"


def palette(reader, entries, local_max, *, expand=True):
    bits = reader.number("B")
    assert bits <= 32
    if bits == 0:
        value = reader.vint()
        return [value] * entries if expand else None
    values = [reader.vint() for _ in range(reader.vint())] if bits <= local_max else None
    per_long = 64 // bits
    size = math.ceil(entries / per_long)
    if not expand:
        reader.read(size * 8)
        return None
    words = [reader.number("Q") for _ in range(size)]
    indices = [(words[i // per_long] >> ((i % per_long) * bits)) & ((1 << bits) - 1) for i in range(entries)]
    return [values[i] for i in indices] if values is not None else indices


class MiningProbe:
    """Record the first decoded transition at each watched cell in chunk (0, 0)."""
    def __init__(self, cells):
        self.events = {pos: [] for pos in cells}
        self.acks = {}
        self.deltas = 0
        self.delta_counts = Counter()
        self.last_chunk = None
        self.sections = {}
        for x, y, z in self.events:
            assert 0 <= x < 16 and 0 <= z < 16 and 0 <= y < 64
            index = ((y & 15) << 8) | (z << 4) | x
            self.sections.setdefault(y >> 4, {})[index] = (x, y, z)

    def record(self, pos, state, source):
        history = self.events.get(pos)
        if history is None:
            return
        if source != "chunk":
            self.deltas += 1
            self.delta_counts[pos] += 1
        if not history or history[-1][1] != state:
            history.append((time.monotonic(), state, source))

    def latest(self, pos):
        history = self.events[pos]
        return history[-1][1] if history else None

    def section(self, section_y, states):
        for index, pos in self.sections.get(section_y, {}).items():
            self.record(pos, states[index], "chunk")


class Bot:
    def __init__(self, port, name, metadata, view_distance=2, mining=None, *, stress=False):
        self.stress = stress
        self.name, self.meta = name, metadata
        self.mining = mining
        self.view_distance = view_distance
        self.received_bytes = 0
        self.first_chunk_ms = None
        self.sample_updates = []
        self.sample_history = []
        self.visited_chunks = set()
        self.chunk_arrivals = {}
        self.phase = "login"
        self.counts = Counter()
        self.registries = {}
        self.samples = {}
        self.effects = []
        self.payloads = set()
        self.respawns = []
        self.dimension = None
        self.position = (0.0, 0.0, 0.0)
        self.rotation = (0.0, 0.0)
        self.keepalives = 0
        self.chunks = 0
        self.game_time = None
        self.pack_responses = []
        self.server_links = []
        self.batch_chunks = None
        self.bundle_open = False
        self.error = None
        self.closed = False
        self.compression = -1
        self.started = time.monotonic()
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=5)
        if mining:
            # Rotation and action are back-to-back. Delayed ACKs on the first
            # write should not hold the second one in the client TCP buffer.
            self.sock.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.sock.settimeout(1)
        self.lock = threading.Lock()
        self.send_raw(0, varint(metadata["protocol"]) + string("localhost") + struct.pack(">H", port) + varint(2))
        self.send("hello", string(name) + uuid.uuid4().bytes)
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def send_raw(self, packet_id, body=b""):
        data = varint(packet_id) + body
        if self.compression >= 0:
            data = varint(len(data)) + zlib.compress(data) if len(data) >= self.compression else b"\x00" + data
        with self.lock:
            self.sock.sendall(varint(len(data)) + data)

    def send(self, name, body=b""):
        self.send_raw(self.meta[self.phase + "_serverbound"][name], body)

    def receive_exact(self, count):
        data = bytearray()
        while len(data) < count:
            try:
                part = self.sock.recv(count - len(data))
            except socket.timeout:
                if self.closed:
                    raise EOFError("Fixture closed")
                continue
            if not part:
                raise EOFError("Server closed socket")
            self.received_bytes += len(part)
            data.extend(part)
        return bytes(data)

    def frame(self):
        length = 0
        for shift in range(0, 21, 7):
            part = self.receive_exact(1)[0]
            length |= (part & 127) << shift
            if not part & 128:
                break
        else:
            raise AssertionError("Overlong frame length")
        assert 0 < length <= MAX_FRAME
        data = self.receive_exact(length)
        if self.compression >= 0:
            r = Reader(data)
            expected = r.vint()
            data = r.stream.read()
            if expected:
                assert self.compression <= expected <= MAX_FRAME
                inflater = zlib.decompressobj()
                data = inflater.decompress(data, MAX_FRAME + 1)
                assert inflater.eof and len(data) == expected
        return Reader(data)

    def run(self):
        try:
            while not self.closed:
                r = self.frame()
                packet_id = r.vint()
                names = self.meta[self.phase + "_clientbound"]
                name = next((n for n, i in names.items() if i == packet_id), None)
                assert name is not None, f"Unknown {self.phase} wire ID {packet_id}"
                self.counts[self.phase + ":" + name] += 1
                self.handle(name, r)
        except Exception as error:
            if not self.closed:
                self.error = f"{type(error).__name__}: {error}"
                self.error_traceback = traceback.format_exc()

    def handle(self, name, r):
        if name in ("disconnect", "login_disconnect"):
            reason = r.text() if self.phase == "login" else r.nbt()
            raise AssertionError(f"Disconnect in {self.phase}: {reason}")
        if name == "keep_alive":
            self.send("keep_alive", r.read(8))
            self.keepalives += 1
        elif name == "ping":
            self.send("pong", r.read(4))
        elif name == "cookie_request":
            self.send("cookie_response", string(r.text()) + b"\x00")
        elif name == "custom_payload":
            self.payloads.add(self.phase + ":" + r.text())
        elif name == "server_links":
            for _ in range(r.vint()):
                label = r.vint() if r.number("B") else r.nbt()
                self.server_links.append({"phase": self.phase, "label": label, "url": r.text()})
            r.end()
        elif name == "resource_pack_push":
            pack_id = r.read(16)
            url, digest, required = r.text(), r.text(), r.number("B")
            if r.number("B"):
                r.nbt()  # Optional authored prompt.
            r.end()
            assert not required, "Fixture only declines optional packs; required pack retrieval needs a real client"
            self.send("resource_pack", pack_id + varint(1))  # DECLINED, a real terminal response.
            self.pack_responses.append({"phase": self.phase, "url": url, "hash": digest, "action": "DECLINED"})
        elif self.phase == "login":
            if name == "login_compression":
                self.compression = r.vint()
            elif name == "custom_query":
                self.send("custom_query_answer", varint(r.vint()) + b"\x00")
            elif name == "hello":
                raise AssertionError("Online authentication unexpectedly enabled")
            elif name == "login_finished":
                self.send("login_acknowledged")
                self.phase = "configuration"
                self.send("client_information", string("en_us") + bytes([self.view_distance]) + b"\x00\x01\x00\x01\x00\x01\x00")
        elif self.phase == "configuration":
            if name == "select_known_packs":
                # Claim no local packs: require complete network registry entries, not shared server state.
                self.send("select_known_packs", varint(0))
            elif name == "registry_data":
                registry = r.text()
                entries = []
                for _ in range(r.vint()):
                    key = r.text()
                    assert r.number("B") == 1, "Server omitted data for a pack the client does not have"
                    entries.append((key, r.nbt()))
                r.end()
                self.registries[registry] = entries
            elif name == "finish_configuration":
                assert len(self.registries) >= 10 and "minecraft:dimension_type" in self.registries
                self.send("finish_configuration")
                self.phase = "play"
            elif name == "code_of_conduct":
                self.send("accept_code_of_conduct")
        elif self.phase == "play":
            if name == "login":
                r.read(5)
                for _ in range(r.vint()):
                    r.text()
                for _ in range(3):
                    r.vint()
                r.read(3)
                self.spawn_info(r)
            elif name == "respawn":
                self.spawn_info(r)
                self.respawns.append(self.dimension)
            elif name == "player_position":
                teleport = r.vint()
                position = tuple(r.number("d") for _ in range(3))
                r.read(24)  # Delta movement.
                rotation = tuple(r.number("f") for _ in range(2))
                flags = r.number("i")
                self.position = tuple(value + self.position[i] if flags & (1 << i) else value for i, value in enumerate(position))
                self.rotation = tuple(value + self.rotation[i] if flags & (1 << (3 + i)) else value for i, value in enumerate(rotation))
                response = varint(teleport) + struct.pack(">dddff", *self.position, *self.rotation)
                if self.loading:
                    # A loopback client can otherwise acknowledge initial placement repeatedly
                    # before the server has even ticked this connection once.
                    self.spawn_ack = response
                else:
                    self.send("accept_teleportation", response)
            elif name == "post_effects":
                self.effects.append([r.text() for _ in range(r.vint())])
                r.end()
            elif name == "set_time":
                self.game_time = r.number("q")
            elif name == "block_changed_ack" and self.mining:
                self.mining.acks[r.vint()] = time.monotonic()
                r.end()
            elif name == "block_update":
                pos = r.number("Q")
                state = r.vint()
                r.end()
                if pos == (8 << 38 | 8 << 12 | 20):
                    self.sample_updates.append((time.monotonic(), state))
                if self.mining:
                    self.mining.record((pos >> 38, pos & 4095, (pos >> 12) & 0x3ffffff), state, name)
            elif name == "section_blocks_update":
                section = r.number("Q")
                count = r.vint()
                assert 0 <= count <= 4096
                for _ in range(count):
                    entry = r.vint()  # Positive packed state/local position fits in 32 bits on this pin.
                    if section == 1 and (entry & 4095) == (8 << 8 | 8 << 4 | 4):
                        self.sample_updates.append((time.monotonic(), entry >> 12))
                    if self.mining and section in self.mining.sections:
                        self.mining.record(((entry >> 8) & 15, (section << 4) | (entry & 15),
                                            (entry >> 4) & 15), entry >> 12, name)
                r.end()
            elif name == "chunk_batch_start":
                assert self.batch_chunks is None, "Nested chunk batch"
                self.batch_chunks = 0
            elif name == "level_chunk_with_light":
                self.chunk(r)
                if self.batch_chunks is not None:
                    self.batch_chunks += 1
            elif name == "chunk_batch_finished":
                assert r.vint() == self.batch_chunks, "Chunk batch size mismatch"
                self.batch_chunks = None
                self.send("chunk_batch_received", struct.pack(">f", 4.0))
            elif name == "bundle_delimiter":
                self.bundle_open = not self.bundle_open
            elif name == "start_configuration":
                self.send("configuration_acknowledged")
                self.phase = "configuration"

    def spawn_info(self, r):
        type_id = r.vint()
        self.dimension = r.text()
        _, data = self.registries["minecraft:dimension_type"][type_id]
        self.min_y, self.height = data["min_y"], data["height"]
        self.samples = {}
        self.loading = True
        self.spawn_ack = None

    def chunk(self, r):
        x, z = r.number("i"), r.number("i")
        for _ in range(r.vint()):
            r.vint()  # Heightmap type.
            r.read(r.vint() * 8)
        sections = Reader(r.read(r.vint()))
        sample = {}
        # A single Python process serves 20 connections. Parse all framing, but
        # avoid expanding 98,304 unused block indices per off-site stress chunk.
        expand = not self.stress or (x, z) == (0, 0)
        for y in range(self.min_y, self.min_y + self.height, 16):
            sections.read(4)  # Non-air and fluid counts, separately in 26.3.
            states = palette(sections, 4096, 8, expand=expand)
            palette(sections, 64, 3, expand=expand)
            if x == 0 and z == 0:
                if self.mining:
                    self.mining.section(y >> 4, states)
                for sample_y in (20, 22):
                    if y <= sample_y < y + 16:
                        sample[sample_y] = states[((sample_y & 15) << 8) | (8 << 4) | 8]
        sections.end()
        for _ in range(r.vint()):
            r.read(3)  # Packed XZ and signed Y.
            r.vint()  # Block entity type.
            r.nbt()
        masks = [r.read(r.vint()) for _ in range(4)]  # ByteBufCodecs.BIT_SET uses byte arrays in 26.3.
        for mask in masks[:2]:
            count = r.vint()
            assert sum(byte.bit_count() for byte in mask) == count, "Light mask/array mismatch"
            for _ in range(count):
                assert r.vint() == 2048, "Invalid light array"
                r.read(2048)
        r.end()
        if self.loading:
            if self.spawn_ack is not None:
                self.send("accept_teleportation", self.spawn_ack)
                self.spawn_ack = None
            self.send("player_loaded")
            self.loading = False
        if self.mining:
            self.mining.last_chunk = time.monotonic()
        self.chunk_arrivals.setdefault((x, z), time.monotonic())
        self.visited_chunks.add((x, z))
        if self.first_chunk_ms is None:
            self.first_chunk_ms = round(1000 * (time.monotonic() - self.started), 2)
        self.chunks += 1
        if sample:
            self.sample_history.append((time.monotonic(), sample[20], sample[22]))
            self.samples = sample

    def check(self):
        assert self.error is None, f"{self.name}: {self.error}\n{getattr(self, 'error_traceback', '')}"

    def close(self):
        self.closed = True
        self.sock.close()
        self.thread.join(2)

    def report(self):
        return {"name": self.name, "seconds": round(time.monotonic() - self.started, 3),
                "received_bytes": self.received_bytes, "first_chunk_ms": self.first_chunk_ms,
                "sample_updates": len(self.sample_updates), "unique_xz_chunks": len(self.visited_chunks),
                "packets": dict(sorted(self.counts.items())), "registry_entries": {k: len(v) for k, v in self.registries.items()},
                "custom_payload_ids": sorted(self.payloads), "chunks": self.chunks, "keepalives": self.keepalives,
                "effects": self.effects, "respawn_dimensions": self.respawns, "pack_responses": self.pack_responses,
                "server_links": self.server_links, "error": self.error}


def until(predicate, bots=(), timeout=40):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        for bot in bots:
            bot.check()
        if predicate():
            return
        time.sleep(0.05)
    raise AssertionError("Admission fixture condition timed out")


def checkpoint(label, trial, console, lines, run):
    start = len(lines)
    console("tick query")
    trial[label] = [line.split("]: ", 1)[-1].strip() for line in lines[start:]
                    if "ms" in line and "HARNESS_" not in line]
    assert any("P95:" in line for line in trial[label]), "Missing server tick sample"
    if not trial["baseline"]:
        console("blindstone report")
        report = json.loads((run / "config/blindstone-reports/latest.json").read_text())
        trial[label + "_runtime"] = {k: report[k] for k in ("activeViewers", "trackedChunks", "backlog", "timings")}


def travel_destinations(count, natural):
    # Separate the two fronts by 48 chunks so they share no lighting or view halos.
    return [24 if not natural or index % 2 == 0 else -24 for index in range(count)]


def mining_sites(y):
    # Three separated openings on each wall of a 7x7 room, within creative reach.
    # The direction byte identifies the side of the wall facing the player.
    for lateral in (8, 6, 10):
        yield (lateral, y, 4), (lateral, y, 3), 3
        yield (12, y, lateral), (13, y, lateral), 4
        yield (lateral, y, 12), (lateral, y, 13), 2
        yield (4, y, lateral), (3, y, lateral), 5


def start_mining(bot, wall, face, sequence):
    x, y, z = wall
    # Creative START_DESTROY_BLOCK. Include rotation toward the clicked block,
    # but leave the actual break and synchronization to the server.
    yaw = math.degrees(math.atan2(8 - x, z - 8))
    pitch = math.degrees(math.atan2(0.12, math.hypot(x - 8, z - 8)))
    bot.send("move_player_rot", struct.pack(">ffB", yaw, pitch, 1))
    body = varint(0) + struct.pack(">QB", x << 38 | z << 12 | y, face) + varint(sequence)
    sent = time.monotonic()
    bot.send("player_action", body)
    return sent


def mining_trial(args, port, meta, run, result, bots, console, lines):
    count = args.mining_viewers
    stone, air, diamond = (meta["blocks"][block] for block in ("stone", "air", "diamond_ore"))
    expected = diamond if args.baseline else stone
    result["mining"] = trial = {
        "viewers": count, "miners": count - 1, "view_distance": args.view_distance,
        "seed": 984211, "baseline": args.baseline, "samples": [],
        "timing": "monotonic client action send to decoded PLAY packets, including TCP and server scheduling",
    }
    # Fresh rooms avoid measuring repeated edits to an ore already known to the miner.
    floors = range(4, 4 + 8 * (count - 1), 4)
    sites = {y: list(mining_sites(y + 1)) for y in floors}
    cells = {(8, y + 1, 8) for y in floors}
    for y, targets in sites.items():
        commands = [f"fill 5 {y} 5 11 {y+2} 11 minecraft:air"]
        verify = "execute"
        for wall, ore, _ in targets:
            cells.update((wall, ore))
            xyz = " ".join(map(str, ore))
            commands.append(f"setblock {xyz} minecraft:diamond_ore")
            verify += f" if block {xyz} minecraft:diamond_ore"
        marker = f"ROOM_{y}_READY"
        console("\n".join(commands + [verify + " run say " + marker]))
        assert any(marker in line for line in lines), f"Missing ore fixture at floor {y}"
    for i in range(count):
        bots.append(Bot(port, f"Mine{i}", meta, args.view_distance, MiningProbe(cells)))
    observer, *miners = bots
    until(lambda: all((0, 0) in b.visited_chunks and not b.loading for b in bots), bots, timeout=90)
    if not args.baseline:
        assert all(all(len(h) == 1 and h[0][1] == stone for h in b.mining.events.values()) for b in bots), \
            "A sealed cell was not stone on initial delivery"
    result["checks"].append("all rooms verified on server and fixture chunk decoded by each client")

    for stage in range(2):
        rooms = floors[stage::2]
        console("\n".join(f"tp {b.name} 8.5 {y} 8.5" for b, y in zip(miners, rooms)))
        until(lambda: all(b.position == (8.5, y, 8.5) and b.mining.latest((8, y + 1, 8)) == air
                          for b, y in zip(miners, rooms)), bots, timeout=60)
        # A client can have the central area while still decoding a full stream
        # of outer chunks. Wait for a quiet interval before starting the timer.
        label = f"round_{stage + 1}"
        warmup = time.monotonic()
        until(lambda: all(len(b.visited_chunks) >= (2 * args.view_distance - 1) ** 2
                          and b.mining.last_chunk is not None
                          and time.monotonic() - max(warmup, b.mining.last_chunk) >= 3 for b in bots),
              bots, timeout=90)
        started = time.monotonic()
        trial[label + "_warmup_seconds"] = round(started - warmup, 3)
        trial[label + "_warmup_unique_chunks"] = [len(b.visited_chunks) for b in bots]
        start_bytes = [b.received_bytes for b in bots]
        for index in range(12):
            sequence = 12 * stage + index + 1
            burst = time.monotonic()
            actions = []
            for b, y in zip(miners, rooms):
                wall, ore, face = sites[y][index]
                assert b.mining.latest(wall) == stone
                assert [s for _, s, _ in b.mining.events[ore]] == [expected], \
                    f"{b.name} had unexpected ore data before action {sequence}"
                actions.append((b, wall, ore, start_mining(b, wall, face, sequence)))

            def ready():
                return all(sequence in b.mining.acks and b.mining.latest(wall) == air
                           and b.mining.latest(ore) == diamond for b, wall, ore, _ in actions)

            try:
                until(ready, bots, timeout=15)
            except AssertionError:
                trial["incomplete"] = [{"miner": b.name, "sequence": sequence, "ack": sequence in b.mining.acks,
                                        "wall": b.mining.latest(wall), "ore": b.mining.latest(ore)}
                                       for b, wall, ore, _ in actions]
                raise
            for b, wall, ore, sent in actions:
                ack = b.mining.acks[sequence]
                opened = next(t for t, state, _ in b.mining.events[wall] if state == air)
                assert min(ack, opened) >= sent
                sample = {"miner": b.name, "sequence": sequence, "ack_ms": round(1000 * (ack - sent), 3),
                          "open_ms": round(1000 * (opened - sent), 3)}
                if not args.baseline:
                    revealed, source = next((t, kind) for t, state, kind in b.mining.events[ore] if state == diamond)
                    assert revealed >= sent
                    sample.update(reveal_ms=round(1000 * (revealed - sent), 3), source=source)
                trial["samples"].append(sample)
            # Closed-loop load. Slow reveals extend the run and never get dropped.
            time.sleep(max(0, args.observe_seconds / 24 - (time.monotonic() - burst)))
        trial[label + "_seconds"] = round(time.monotonic() - started, 3)
        trial[label + "_bytes"] = [b.received_bytes - old for b, old in zip(bots, start_bytes)]
        checkpoint(label, trial, console, lines, run)

    until(lambda: all(b.keepalives for b in bots), bots, timeout=40)
    trial["observer_deltas"] = observer.mining.deltas
    if args.baseline:
        for targets in sites.values():
            for wall, ore, _ in targets:
                assert observer.mining.latest(wall) == air and observer.mining.latest(ore) == diamond
        result["checks"].append("unfiltered observer received every excavated opening and the real ore")
    else:
        assert not observer.mining.deltas, "Distant observer received buried edit coordinates"
        assert all([state for _, state, _ in h] == [stone] for h in observer.mining.events.values()), \
            "Distant observer learned hidden content in a chunk"
        result["checks"].append("distant observer received neither ore, room air nor buried updates")
    result["checks"].append("all miners received acknowledgments, opened walls and real ore at fresh sites")
    for metric in (["ack_ms", "open_ms"] if args.baseline else ["ack_ms", "open_ms", "reveal_ms"]):
        values = sorted(sample[metric] for sample in trial["samples"])
        trial[metric] = {f"p{p}": values[math.ceil(len(values) * p / 100) - 1] for p in (50, 95, 99, 100)}


STRESS_PLAYERS = 20
GROUP_SIZE = 5
WALK_STEPS = 180


def stress_groups(bots, stage):
    assert len(bots) == STRESS_PLAYERS
    # Keep simultaneous miners 12 blocks apart, beyond prediction correction range.
    groups = STRESS_PLAYERS // GROUP_SIZE
    return [bots[(stage + role) % groups::groups] for role in range(groups)]


def stress_floor(index):
    # Two air blocks and a solid separator. All probes fit in chunk zero at 0 <= y < 64.
    return 1 + 3 * index


def walk(bots, origin):
    deadline = time.monotonic()
    for step in range(1, WALK_STEPS + 1):
        # Compensate for write time, but never replay a long stall as a burst.
        deadline = max(deadline + 0.05, time.monotonic())
        time.sleep(max(0, deadline - time.monotonic()))
        for lane, bot in enumerate(bots):
            bot.send("move_player_pos", struct.pack(">dddB", origin + step * 0.2, 80, 2.5 + 2 * lane, 1))
            # 26.3 rejects a second position before the client ends its tick.
            bot.send("client_tick_end")
    return time.monotonic()


def check_private_rooms(probe, own_floor, stone):
    for pos, history in probe.events.items():
        if pos[1] != own_floor + 1:
            assert [state for _, state, _ in history] == [stone], f"Other room visible at {pos}"
            assert not probe.delta_counts[pos], f"Hidden update at {pos}"


def stress_trial(args, port, meta, run, result, bots, console, lines):
    stone, air, diamond = (meta["blocks"][key] for key in ("stone", "air", "diamond_ore"))
    trial = result["stress"] = {
        "viewers": STRESS_PLAYERS, "view_distance": args.view_distance, "seed": 984211,
        "baseline": args.baseline, "samples": [], "rounds": [], "destination_chunks_x": [],
        "timing": "monotonic client send to decoded packet, including scheduling and TCP",
    }
    cells, rooms = {}, {}
    for i in range(STRESS_PLAYERS):
        y = stress_floor(i)
        rooms[y] = list(mining_sites(y + 1))
        cells[8, y + 1, 8] = air
        commands = [f"fill 5 {y} 5 11 {y+1} 11 minecraft:air"]
        verify = f"execute if block 8 {y+1} 8 minecraft:air"
        for wall, ore, _ in rooms[y]:
            cells[wall], cells[ore] = stone, diamond
            xyz = " ".join(map(str, ore))
            commands.append(f"setblock {xyz} minecraft:diamond_ore")
            verify += f" if block {xyz} minecraft:diamond_ore"
        marker = f"STRESS_ROOM_{i}_READY"
        console("\n".join(commands + [verify + " run say " + marker]))
        assert any(marker in line for line in lines), marker

    for i in range(STRESS_PLAYERS):
        bots.append(Bot(port, f"Stress{i}", meta, args.view_distance, MiningProbe(cells), stress=True))
    floors = {b: stress_floor(i) for i, b in enumerate(bots)}
    until(lambda: all(b.samples and not b.loading for b in bots), bots, timeout=120)
    for b in bots:
        for pos, expected in cells.items():
            assert [s for _, s, _ in b.mining.events[pos]] == [expected if args.baseline else stone], (b.name, pos)
    result["checks"].append("all 20 clients decoded all 500 initial room cells")
    checkpoint("join", trial, console, lines, run)
    until(lambda: all(len(b.visited_chunks) >= (2 * args.view_distance - 1) ** 2 for b in bots), bots, timeout=120)
    time.sleep(6)
    checkpoint("idle", trial, console, lines, run)

    for stage in range(4):
        miners, walkers, travelers, observers = stress_groups(bots, stage)
        label = f"mixed_{stage + 1}"
        origin = 512 * (stage + 1) + 0.5
        setup = {b: (8.5, floors[b], 8.5) for b in miners}
        setup.update({b: (origin, 80, 2.5 + 2 * i) for i, b in enumerate(walkers)})
        setup.update({b: (8.5, 80, 8.5) for b in observers + travelers})
        console("\n".join(f"tp {b.name} {x} {y} {z}" for b, (x, y, z) in setup.items()))
        until(lambda: all(b.position == pos for b, pos in setup.items())
              and all(b.mining.latest((8, floors[b] + 1, 8)) == air for b in miners)
              and all((int(origin) // 16, 0) in b.visited_chunks for b in walkers), bots, timeout=90)
        summary = {"miners": [b.name for b in miners], "teleports": [], "observer_updates": []}
        trial["rounds"].append(summary)
        walls = [wall for b in miners for wall, _, _ in rooms[floors[b]]]
        started = time.monotonic()
        with ThreadPoolExecutor(max_workers=1) as pool:
            walking = pool.submit(walk, walkers, origin)
            for index in range(12):
                burst = time.monotonic()
                sequence = index + 1
                actions = []
                for b in miners:
                    wall, ore, face = rooms[floors[b]][index]
                    assert b.mining.latest(wall) == stone
                    assert [s for _, s, _ in b.mining.events[ore]] == [diamond if args.baseline else stone], (b.name, ore)
                    actions.append((b, wall, ore, start_mining(b, wall, face, sequence)))

                if index % 4 == 0:
                    cx = -32 * (stage * 3 + index // 4 + 1)
                    trial["destination_chunks_x"].append(cx)
                    assert all((cx, 0) not in b.visited_chunks for b in travelers)
                    launch = time.monotonic()
                    console("\n".join(f"tp {b.name} {cx * 16 + 0.5} 80 8.5" for b in travelers))
                    until(lambda: all(b.position == (cx * 16 + 0.5, 80, 8.5) and (cx, 0) in b.visited_chunks
                                      for b in travelers), bots, timeout=90)
                    summary["teleports"].append([round(1000 * (b.chunk_arrivals[cx, 0] - launch), 3) for b in travelers])

                until(lambda: all(sequence in b.mining.acks and b.mining.latest(wall) == air
                                  and b.mining.latest(ore) == diamond for b, wall, ore, _ in actions), bots, timeout=30)
                for b, wall, ore, sent in actions:
                    ack = b.mining.acks[sequence]
                    opened = next(t for t, s, _ in b.mining.events[wall] if s == air)
                    assert min(ack, opened) >= sent
                    sample = {"miner": b.name, "sequence": sequence, "ack_ms": round(1000 * (ack - sent), 3),
                              "open_ms": round(1000 * (opened - sent), 3)}
                    if not args.baseline:
                        revealed, source = next((t, k) for t, s, k in b.mining.events[ore] if s == diamond)
                        assert revealed >= sent
                        sample.update(reveal_ms=round(1000 * (revealed - sent), 3), source=source)
                    trial["samples"].append(sample)
                time.sleep(max(0, max(0.75, args.observe_seconds / 48) - (time.monotonic() - burst)))
            summary["walk_seconds"] = round(walking.result() - started, 3)
        summary["seconds"] = round(time.monotonic() - started, 3)
        checkpoint(label, trial, console, lines, run)
        end = origin + WALK_STEPS * 0.2
        trial["destination_chunks_x"].append(int(end) // 16)
        verify = "execute"
        for lane, b in enumerate(walkers):
            verify += f" positioned {end} 80 {2.5 + 2 * lane} if entity @a[name={b.name},distance=..0.1]"
        marker = f"STRESS_WALK_{stage}_OK"
        console(verify + " run say " + marker)
        assert any(marker in line for line in lines), "Server did not accept all walk endpoints"
        until(lambda: all((int(end) // 16 + args.view_distance, 0) in b.visited_chunks for b in walkers),
              bots, timeout=60)
        if args.baseline:
            until(lambda: all(b.mining.latest(pos) == air for b in observers for pos in walls), bots)
        for b in observers:
            count = sum(b.mining.delta_counts[pos] for pos in walls)
            summary["observer_updates"].append(count)
            if not args.baseline:
                assert count == 0, (b.name, count)
        if not args.baseline:
            for b in bots:
                check_private_rooms(b.mining, floors[b], stone)

    time.sleep(6)
    checkpoint("settled", trial, console, lines, run)
    for b in bots:
        b.check()
        assert b.keepalives
        if not args.baseline:
            check_private_rooms(b.mining, floors[b], stone)
    assert not any("moved too quickly!" in line or "moved wrongly!" in line for line in lines)
    result["checks"].append("all 20 players mined 12 walls, walked 36 blocks, teleported to three fresh chunks and observed")
    result["checks"].append("control observers saw all openings" if args.baseline else
                            "no other room air, ore, openings or monitored edit coordinates exposed")
    for metric in (["ack_ms", "open_ms"] if args.baseline else ["ack_ms", "open_ms", "reveal_ms"]):
        values = sorted(sample[metric] for sample in trial["samples"])
        trial[metric] = {f"p{p}": values[math.ceil(len(values) * p / 100) - 1] for p in (50, 95, 99, 100)}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--accept-eula", required=True, action="store_true",
                        help="Accept the Minecraft EULA for this disposable local server only")
    parser.add_argument("--observe-seconds", type=int, default=20)
    parser.add_argument("--artifact", type=Path, help="Optional production artifact, e.g. a recorded pre-fix JAR for RED verification")
    parser.add_argument("--development-denial", action="store_true", help="Negative control: verify isolated development mode still denies outside clients")
    trials = parser.add_mutually_exclusive_group()
    trials.add_argument("--stress", action="store_true", help="20 clients rotate through four concurrent roles on flat terrain")
    trials.add_argument("--trial-viewers", type=int, choices=(2, 4, 8), help="Separate travel and return trial")
    trials.add_argument("--mining-viewers", type=int, choices=(2, 4, 8),
                        help="One distant observer plus creative miners, 24 actions each over at least --observe-seconds")
    parser.add_argument("--view-distance", type=int, default=6, choices=range(2, 11))
    parser.add_argument("--natural", action="store_true",
                        help="Use normal Overworld generation and split the travel trial into two groups")
    parser.add_argument("--baseline", action="store_true", help="Omit Blindstone only for a disposable load control")
    args = parser.parse_args()
    if not __debug__:
        parser.error("Assertions must be enabled for admission tests")
    load_test = args.trial_viewers or args.mining_viewers
    if args.natural and not load_test:
        parser.error("--natural requires a travel or mining trial")
    load_test = load_test or args.stress
    if (args.baseline and not load_test) or (load_test and args.development_denial):
        parser.error("Baseline requires a load trial and trials exclude the development denial control")
    distance = args.view_distance if load_test else 2
    assert 16 <= args.observe_seconds <= 120
    meta = json.loads((ROOT / "build/admission-metadata.json").read_text())
    launch = json.loads((ROOT / "build/admission-launch.json").read_text())
    if args.artifact:
        launch["artifact"] = str(args.artifact.resolve(strict=True))
    assert meta["minecraft"] == "26.3"
    run = ROOT / "build/admission" / str(uuid.uuid4())
    (run / "mods").mkdir(parents=True)
    for path in ([launch["fabricApi"]] if args.baseline else [launch["artifact"], launch["fabricApi"]]):
        shutil.copy2(path, run / "mods")
    (run / "eula.txt").write_text("eula=true\n")
    # Reserve an ephemeral loopback address. The short close/bind race is detected by readiness failure.
    with socket.socket() as reserved:
        reserved.bind(("127.0.0.1", 0))
        port = reserved.getsockname()[1]
    flat = {"biome": "minecraft:plains", "layers": [{"block": "minecraft:stone", "height": 144}], "structure_overrides": []}
    terrain = "normal" if args.natural else "flat"
    generator = {} if args.natural else flat
    (run / "server.properties").write_text(
        f"use-native-transport=false\nserver-ip=127.0.0.1\nserver-port={port}\nonline-mode=false\nenforce-secure-profile=false\n"
        f"level-type=minecraft:{terrain}\nlevel-seed=984211\ngamemode=creative\nview-distance={distance}\nsimulation-distance=2\n"
        f"spawn-protection=0\nmax-players={STRESS_PLAYERS if args.stress else 10}\nallow-flight=true\nnetwork-compression-threshold=256\nwhite-list=false\n"
        "enable-query=false\nenable-rcon=false\naccepts-transfers=false\n"
        "resource-pack=https://example.invalid/blindstone-fixture.zip\nrequire-resource-pack=false\n"
        "bug-report-link=https://example.invalid/bugs\n"
        "generator-settings=" + json.dumps(generator) + "\n")
    command = [launch["java"], "-Xms256M", "-Xmx2G", "-Dfabric.development=false",
               "-Dfabric.gameJarPath=" + launch["serverJar"], "-cp", launch["classpath"],
               "net.fabricmc.loader.impl.launch.knot.KnotServer", "nogui"]
    if args.development_denial:
        command.insert(3, "-Dblindstone.development=true")
    print(f"Evidence directory: {run}", flush=True)
    lines, bots, checks = [], [], []
    result = {"minecraft": "26.3", "java": "25", "loader": "0.19.5", "fabric_api": "0.163.0+26.3",
              "mode": "installed production JAR; loopback TCP; offline authentication; no proxy; headless",
              "artifact_sha256": hashlib.sha256(Path(launch["artifact"]).read_bytes()).hexdigest(),
              "command": command, "port": port, "observation_seconds": args.observe_seconds, "checks": checks}
    result["terrain"] = terrain
    result["development_denial_control"] = args.development_denial
    guard = run / "guard"
    if args.baseline:
        result["mode"] = f"Fabric API only, disposable {terrain} world control"
        result["artifact_sha256"] = None
    process = subprocess.Popen(guarded_java.command(command[0], command[1:], port, guard), cwd=run, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                               stderr=subprocess.STDOUT, text=True, bufsize=1)

    def read_log():
        with (run / "server.log").open("w") as output:
            for line in process.stdout:
                output.write(line)
                output.flush()
                lines.append(line)

    logger = threading.Thread(target=read_log, daemon=True)
    logger.start()

    def console(text):
        assert process.poll() is None, "Disposable server exited"
        marker = "HARNESS_" + uuid.uuid4().hex
        process.stdin.write(text + "\nsay " + marker + "\n")
        process.stdin.flush()
        until(lambda: any(marker in line for line in lines), bots, timeout=20)

    def concealed(bot):
        return bot.dimension == "minecraft:overworld" and bot.samples == {20: meta["blocks"]["stone"], 22: meta["blocks"]["stone"]}

    try:
        until(lambda: any("Done (" in line for line in lines) or process.poll() is not None, timeout=90)
        assert process.poll() is None, "Server failed to reach readiness; see server.log"
        if not args.development_denial:
            console("setworldspawn 0 160 0" if args.natural else "setworldspawn 0 80 0")
            console("gamerule minecraft:respawn_radius 0")
            console("gamerule minecraft:spawn_mobs false")
            console("forceload add 0 0")
            for _ in range(100):
                console("execute if loaded 8 79 8 run say HARNESS_CHUNK_READY")
                if any("HARNESS_CHUNK_READY" in line for line in lines):
                    break
            assert any("HARNESS_CHUNK_READY" in line for line in lines), "Fixture chunk did not load"
        if args.natural:
            # Keep spawn safe and seal only the test site. Surrounding terrain, caves,
            # structures, biomes and lighting come from the normal world generator.
            console("setblock 0 159 0 minecraft:stone")
            if args.mining_viewers:
                console(f"fill 2 3 2 14 {8 * (args.mining_viewers - 1) + 3} 14 minecraft:stone")
            else:
                console("fill 6 19 6 10 24 10 minecraft:stone")
        if args.stress:
            stress_trial(args, port, meta, run, result, bots, console, lines)
        elif args.mining_viewers:
            mining_trial(args, port, meta, run, result, bots, console, lines)
        elif args.trial_viewers:
            result["trial"] = trial = {"viewers": args.trial_viewers, "view_distance": distance,
                                       "seed": 984211, "baseline": args.baseline}
            console("fill 7 21 7 9 23 9 minecraft:air")
            console("setblock 8 20 8 minecraft:diamond_ore")
            for i in range(args.trial_viewers):
                bots.append(Bot(port, f"Trial{i}", meta, distance))
            expected = meta["blocks"]["diamond_ore" if args.baseline else "stone"]
            until(lambda: all(b.samples.get(20) == expected for b in bots), bots, timeout=90)
            expected_air = meta["blocks"]["air" if args.baseline else "stone"]
            assert all(b.samples.get(22) == expected_air for b in bots)
            checks.append("all trial clients received the expected buried ore and room representation")

            until(lambda: all(len(b.visited_chunks) >= (2 * distance - 1) ** 2 for b in bots), bots, timeout=90)
            checkpoint("join", trial, console, lines, run)
            # Let the outer view finish streaming before measuring hidden changes.
            time.sleep(12)
            checkpoint("idle", trial, console, lines, run)
            # Independent distant edits with a real unfiltered positive control.
            edits_start = len(lines)
            for i in range(20):
                block = "redstone_block" if i % 2 == 0 else "diamond_ore"
                console(f"setblock 8 20 8 minecraft:{block}")
                time.sleep(0.2)
            assert sum("Changed the block at 8, 20, 8" in line for line in lines[edits_start:]) == 20
            checkpoint("edits", trial, console, lines, run)
            if args.baseline:
                until(lambda: all(len(b.sample_updates) == 20 for b in bots), bots)
            else:
                assert all(not b.sample_updates for b in bots), "Unexpected hidden edit coordinates"
            checks.append("twenty hidden edits checked on every TCP connection")
            destinations = travel_destinations(len(bots), args.natural)
            trial["destination_chunks_x"] = destinations
            if args.natural:
                console("\n".join(f"tp {b.name} {cx * 16 + 0.5} 160 0.5" for b, cx in zip(bots, destinations)))
            else:
                console("tp @a 384.5 80 0.5")
            until(lambda: all((cx, 0) in b.visited_chunks for b, cx in zip(bots, destinations)), bots, timeout=90)
            checkpoint("travel", trial, console, lines, run)
            until(lambda: all(b.keepalives for b in bots), bots, timeout=40)
            until(lambda: all(sum(abs(x - cx) <= distance + 1 for x, z in b.visited_chunks) >= (2 * distance - 1) ** 2
                              for b, cx in zip(bots, destinations)), bots, timeout=90)
            time.sleep(12)
            checkpoint("settled", trial, console, lines, run)
            for b in bots:
                b.check()
                assert len(b.sample_updates) == (20 if args.baseline else 0)
                if not args.baseline:
                    assert all((ore, air) == (expected, expected_air) for _, ore, air in b.sample_history)
            trial["distant_updates"] = [len(b.sample_updates) for b in bots]
            checks.append("all trial clients traveled to new chunks and answered keepalives")
            console("execute if block 8 20 8 minecraft:diamond_ore if block 8 22 8 minecraft:air run say SOURCE_INTACT")
            assert any("SOURCE_INTACT" in line for line in lines)
            checks.append("server still has diamond ore and air after travel")
            # Includes command scheduling, teleport, cold chunk delivery, TCP and client decoding.
            started = time.monotonic()
            console("tp @a 8.5 21 8.5")

            def first_reveal(bot):
                return next((t for t, ore, air in bot.sample_history if t >= started and
                             (ore, air) == (meta["blocks"]["diamond_ore"], meta["blocks"]["air"])), None)

            until(lambda: all(first_reveal(b) is not None for b in bots), bots, timeout=90)
            trial["return_to_room_ms"] = [round((first_reveal(b) - started) * 1000, 2) for b in bots]
            checks.append("all clients received real ore and air after entering the room")
        elif args.development_denial:
            # Vanilla prints "Done" before the server-started hooks and first command tick.
            console("blindstone status")
            assert any("DEVELOPMENT_ONLY" in line and "DENIED" in line for line in lines)
            bot = Bot(port, "BlindstoneDenied", meta)
            bots.append(bot)
            until(lambda: bot.error is not None, timeout=20)
            assert "Blindstone isolated development tests" in bot.error and bot.chunks == 0, bot.error
            checks.append("isolated development mode rejects ordinary external login before world delivery")
        else:
            console("blindstone status")
            assert any("ENFORCING" in line and "OPEN" in line for line in lines), "Normal protection/admission not active"
            console("fill 7 20 7 9 23 9 minecraft:air")
            console("setblock 8 20 8 minecraft:diamond_ore")
            console("execute if block 8 20 8 minecraft:diamond_ore run say HARNESS_ORE_READY")
            assert any("HARNESS_ORE_READY" in line for line in lines), "Source ore fixture was not installed"
            for name in ("BlindstoneOne", "BlindstoneTwo"):
                bot = Bot(port, name, meta)
                bots.append(bot)
                until(lambda: concealed(bot) and [] in bot.effects, bots)
            checks.append("two ordinary handshake/login/configuration/registry/placement joins with empty post effects and concealed ore/air")
            first, second = bots
            console("posteffect add BlindstoneOne minecraft:creeper")
            until(lambda: ["minecraft:creeper"] in first.effects, bots)
            console("posteffect clear BlindstoneOne")
            until(lambda: first.effects[-1] == [], bots)
            checks.append("nonempty and cleared vanilla post-effect command state decoded in PLAY")
            console("tp BlindstoneOne 8.5 21 8.5")
            until(lambda: first.samples == {20: meta["blocks"]["diamond_ore"], 22: meta["blocks"]["air"]}, bots)
            assert concealed(second), "Independent surface viewer learned the underground chamber"
            checks.append("first viewer receives real body cells while second retains stone for the same ore and air")
            console("tp BlindstoneOne 0.5 80 0.5")
            console("spawnpoint BlindstoneOne 0 80 0")
            console("gamemode survival BlindstoneOne")
            before = len(first.respawns)
            console("kill BlindstoneOne")
            first.send("client_command", varint(0))
            until(lambda: len(first.respawns) > before and concealed(first), bots)
            checks.append("death and serverbound respawn request return to concealed Overworld chunks")
            console("gamemode creative BlindstoneOne")
            for dimension in ("the_nether", "overworld"):
                before_chunks = first.chunks
                console(f"execute in minecraft:{dimension} run tp BlindstoneOne 0.5 80 0.5")
                until(lambda: first.dimension == "minecraft:" + dimension and first.chunks > before_chunks, bots)
            until(lambda: concealed(first), bots)
            checks.append("travel to the ore-protected Nether and return through real respawn/teleport placement")
            before_chunks = (first.chunks, second.chunks)
            console("blindstone reload")
            until(lambda: first.chunks > before_chunks[0] and second.chunks > before_chunks[1], bots)
            until(lambda: concealed(first) and concealed(second), bots)
            checks.append("active-viewer reload retains concealment")
            started = time.monotonic()
            before_game_time = first.game_time
            until(lambda: time.monotonic() - started >= args.observe_seconds, bots, timeout=args.observe_seconds + 5)
            assert all(bot.counts["play:keep_alive"] > 0 for bot in bots), "No normal PLAY keepalive roundtrip observed"
            result["observation_ticks"] = first.game_time - before_game_time
            assert all(not bot.bundle_open for bot in bots), "Unterminated vanilla bundle"
            checks.append(f"both independent viewers remain connected for {args.observe_seconds}s observation and answer normal keepalives")
            assert all(bot.pack_responses and bot.counts["configuration:server_links"] > 0 for bot in bots)
            checks.append("optional configuration pack is explicitly declined and server-information links received; no pack download/render claim")
            first.close()
            console("list")
            until(lambda: any("BlindstoneOne lost connection" in line for line in lines), bots[1:])
            rejoined = Bot(port, "BlindstoneOne", meta)
            bots.append(rejoined)
            until(lambda: concealed(rejoined) and [] in rejoined.effects, bots[1:])
            checks.append("same identity disconnect/rejoin performs a new full admission and conceals the former underground view")
            console("blindstone status")
            console("blindstone report")
        result["movement_corrections"] = sum("moved too quickly!" in line for line in lines)
        result["status"] = "PASS"
    except Exception as error:
        result["status"] = "FAIL"
        result["failure"] = f"{type(error).__name__}: {error}"
        traceback.print_exc()
    finally:
        result["clients"] = [bot.report() for bot in bots]
        for bot in bots:
            bot.close()
        if process.poll() is None:
            process.stdin.write("stop\n")
            process.stdin.flush()
            try:
                process.wait(timeout=120 if args.natural or args.stress else 20)
            except subprocess.TimeoutExpired:
                process.terminate()
                process.wait(timeout=10)
        logger.join(3)
        result["server_exit"] = process.returncode
        try:
            guarded_java.audit(guard, port, require_bind=True)
        except (OSError, ValueError) as failure:
            result["status"] = "FAIL"
            result["network_failure"] = str(failure)
        (run / "result.json").write_text(json.dumps(result, indent=2) + "\n")
        print(json.dumps({"status": result["status"], "checks": checks, "result": str(run / "result.json")}, indent=2), flush=True)
    return 0 if result["status"] == "PASS" and result["server_exit"] == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
