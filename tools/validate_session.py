#!/usr/bin/env python3
"""Validate a Skipods session directory or export ZIP without extracting it."""

import argparse
from collections import Counter
import csv
from contextlib import contextmanager
import hashlib
import io
import json
from pathlib import Path, PurePosixPath
import re
import sqlite3
import struct
import tempfile
import zipfile


PHONE_TYPES = {
    1: "accelerometer", 2: "magnetometer", 4: "gyroscope", 6: "barometer",
    9: "gravity", 10: "linear_acceleration", 11: "rotation_vector",
    14: "magnetometer_uncalibrated", 15: "game_rotation_vector",
    16: "gyroscope_uncalibrated", 35: "accelerometer_uncalibrated",
}


@contextmanager
def open_dataset(path):
    if path.is_dir():
        yield {f.name: f for f in path.iterdir() if f.is_file() and not f.name.startswith(".")}, lambda f: f.open("rb")
        return
    with zipfile.ZipFile(path) as archive:
        members = [i for i in archive.infolist() if not i.is_dir()]
        folders = {str(PurePosixPath(i.filename).parent) for i in members}
        files = {PurePosixPath(i.filename).name: i for i in members}
        if len(folders) != 1 or len(files) != len(members):
            raise ValueError("ZIP must contain one session with unique file names")
        yield files, archive.open


def exact(stream, size):
    data = stream.read(size)
    if len(data) != size:
        raise ValueError(f"Truncated binary record at byte {stream.tell()}")
    return data


def fields(stream, fmt):
    return struct.unpack(fmt, exact(stream, struct.calcsize(fmt)))


def header(stream, magic, versions=(1,), little=False):
    data = exact(stream, 8)
    if little:
        value, version, reserved = struct.unpack("<IHH", data)
        if reserved != 0:
            raise ValueError("Reserved raw capture header field is nonzero")
    else:
        value, version = struct.unpack(">II", data)
    if value != int.from_bytes(magic, "big") or version not in versions:
        raise ValueError(f"Unsupported {magic.decode()} header")
    return version


def records(stream, record_header):
    width = struct.calcsize(record_header)
    while first := stream.read(1):
        yield struct.unpack(record_header, first + exact(stream, width - 1))


def text_field(stream):
    width, = fields(stream, ">H")
    # Java modified UTF-8 is used by DataOutputStream. Protocol identifiers are ASCII.
    return exact(stream, width).decode("utf-8", errors="replace")


def phone_records(stream):
    header(stream, b"AXAS")
    for kind, _, sensor, host, width in records(stream, ">iiqqi"):
        if not 1 <= width <= 64:
            raise ValueError(f"Invalid Android sensor value count: {width}")
        exact(stream, width * 4)
        yield f"phone_{PHONE_TYPES.get(kind, kind)}.csv", sensor, host


def raw_records(stream):
    header(stream, b"AXPK", little=True)
    for width, _, direction, segment, id_len in records(stream, "<IqBiB"):
        transport = exact(stream, id_len)
        packet, payload_len = fields(stream, "<qI")
        if direction not in (0, 1) or width != 26 + id_len + payload_len or payload_len > 131072:
            raise ValueError(f"Invalid Bluetooth record at packet {packet}")
        yield packet, direction, segment, transport, exact(stream, payload_len)


def frame_records(stream):
    header(stream, b"AXRF")
    for _, first, last, fragmented, _, width in records(stream, ">qqq??I"):
        if width > 65536 or first > last:
            raise ValueError(f"Invalid reassembled frame referencing packet {last}")
        yield first, last, fragmented, exact(stream, width)


def airpod_records(stream):
    version = header(stream, b"AXAP", (1, 2))
    while kind_field := stream.read(1):
        kind = kind_field[0]
        if kind not in (1, 2):
            raise ValueError(f"Unknown AirPods sample type {kind}")
        text_field(stream)
        source = text_field(stream)
        if kind == 2:
            text_field(stream)
        side = text_field(stream).lower()
        if side not in ("left", "right", "unknown"):
            raise ValueError(f"Invalid device side {side!r}")
        if version == 2:
            text_field(stream)
            connection, = fields(stream, ">i")
        else:
            connection = 1
        segment, sample_index, _ = fields(stream, ">iqq")
        if kind == 1:
            sensor, host, _ = fields(stream, ">qqq")
            exact(stream, 60)
            if version == 2:
                _, count = fields(stream, ">qI")
                if count > 16:
                    raise ValueError("Invalid fused counter byte count")
                exact(stream, count)
            exact(stream, 12)
        else:
            host, _ = fields(stream, ">qq")
            sensor = 0
            exact(stream, 12)
            if version == 2:
                count, = fields(stream, ">I")
                if count > 64:
                    raise ValueError("Invalid raw axis count")
                exact(stream, count * 4)
            exact(stream, 12)
            text_field(stream)
            if version == 2:
                exact(stream, 1)
                text_field(stream)
            exact(stream, 4)
        packet, = fields(stream, ">q")
        if version == 2:
            sub_packet, = fields(stream, ">i")
            exact(stream, 16 if kind == 1 else 8)
        else:
            sub_packet = 0
        name = f"imu_{side}_{'fused' if kind == 1 else 'raw'}.csv"
        yield name, (source, connection, segment), sensor, host, packet, sub_packet, sample_index


def check_diagnostics(files, open_file, status, session_id, warnings, errors):
    if not status and "diagnostics.ndjson" not in files:
        return
    status = status or {}
    outcome = status.get("status", "unknown")
    complete = outcome in ("complete", "complete_with_drops")
    if outcome != "complete":
        warnings.append(f"Diagnostic journal status: {outcome}")
    journal = files.get("diagnostics.ndjson")
    if journal is None:
        if status.get("file") or complete:
            errors.append("Diagnostic journal declared but absent")
        return
    if status.get("file") != "diagnostics.ndjson":
        errors.append("Diagnostic status does not identify the journal")
    first = last = capture_id = sequence = None
    lines = lost = 0
    markers = Counter()
    issues = errors if complete else warnings
    with open_file(journal) as stream:
        for line in stream:
            try:
                row = json.loads(line)
                kind = row["type"]
                data = row["data"]
                current = row["sequence"]
                if not isinstance(current, int) or current <= 0 or not isinstance(data, dict):
                    raise ValueError("invalid event fields")
                if sequence is not None and (current != sequence + 1 or row["capture_id"] != capture_id):
                    raise ValueError("journal sequence or capture changed")
                if sequence is None:
                    capture_id = row["capture_id"]
                    first = kind
                if kind in ("session_diagnostics_started", "session_diagnostics_ended"):
                    if session_id and data["session_id"] != session_id:
                        raise ValueError("journal belongs to a different session")
                if kind == "session_marker":
                    markers[data["marker"]] += 1
                if kind == "journal_drop":
                    lost += int(data["count"])
                last, sequence = kind, current
                lines += 1
            except (TypeError, ValueError, KeyError) as error:
                issues.append(f"Diagnostic journal, line {lines + 1}: {error}")
                break
    if complete:
        if first != "session_diagnostics_started" or last != "session_diagnostics_ended":
            errors.append("Diagnostic journal missing session bookends")
        if lines != status.get("events") or lost != status.get("dropped_events"):
            errors.append("Diagnostic journal count differs from the status file")
        if outcome == "complete" and (lost or markers["SESSION_START"] != 1 or markers["SESSION_END"] != 1):
            errors.append("Complete diagnostic journal has drops or lacks recording boundaries")
    print(f"  diagnostic journal                               {lines:>8} events, {lost} drops")


def validate_dataset(files, open_file, database):
    warnings = []
    errors = []

    def read_json(name, default=None):
        if name not in files:
            return default
        with open_file(files[name]) as stream:
            return json.load(stream)

    manifest = read_json("manifest.json")
    if manifest is None:
        raise ValueError("Missing manifest.json")
    listed = manifest["files"]
    declared = {entry["file_name"] for entry in listed}
    if len(declared) != len(listed) or len(declared) != manifest["file_count"]:
        errors.append("Manifest count or unique file names invalid")
    expected = set(files) - {"manifest.json", "active_session.lock"}
    if declared != expected:
        errors.append(f"Manifest membership differs: missing={sorted(declared - expected)} extra={sorted(expected - declared)}")
    for entry in listed:
        name = entry["file_name"]
        if name not in files:
            continue
        size = 0
        digest = hashlib.sha256()
        with open_file(files[name]) as inp:
            while chunk := inp.read(65536):
                size += len(chunk)
                digest.update(chunk)
        if size != entry["size_bytes"] or digest.hexdigest() != entry["sha256"]:
            errors.append(f"Manifest mismatch: {name}")

    metadata = read_json("metadata.json", {})
    if not metadata:
        warnings.append("Metadata missing. Session configuration unavailable.")
    version_prefix = re.match(r"^(\d+)\.(\d+)\.(\d+)", str(metadata.get("app_version", "")))
    app_version = tuple(map(int, version_prefix.groups())) if version_prefix else ()
    recovered = metadata.get("recovered_from_unclean_exit") or "interrupted_session.json" in files
    strict = app_version >= (2, 4, 0) and not recovered
    if recovered:
        warnings.append("Session recovered after an interruption. Checkpoint is the last verified write boundary.")
    checkpoint = read_json("writer_checkpoint.json", {})
    for name, durable_size in checkpoint.get("file_lengths", {}).items():
        if name not in declared:
            errors.append(f"Checkpoint file missing: {name}")
            continue
        size = next(entry["size_bytes"] for entry in listed if entry["file_name"] == name)
        if size < durable_size:
            errors.append(f"{name} is shorter than its checkpoint")
        elif size > durable_size:
            warnings.append(f"{name} has bytes beyond the last checkpoint")

    database.execute("CREATE TABLE chunks (id INTEGER PRIMARY KEY, segment INTEGER, transport BLOB, payload BLOB)")
    database.execute("CREATE TABLE frames (id INTEGER PRIMARY KEY)")
    rx = frames = missing_chunks = missing_frames = 0
    if "raw_packets.bin" in files:
        with open_file(files["raw_packets.bin"]) as inp:
            for packet, direction, segment, transport, payload in raw_records(inp):
                if direction == 0:
                    database.execute("INSERT INTO chunks VALUES (?,?,?,?)", (packet, segment, transport, payload))
                    rx += 1
    if "reassembled_frames.bin" in files:
        with open_file(files["reassembled_frames.bin"]) as inp:
            for first, last, _, frame in frame_records(inp):
                parts = database.execute(
                    "SELECT chunk.id, chunk.payload FROM chunks chunk JOIN chunks tail "
                    "ON tail.id = ? AND chunk.segment = tail.segment AND chunk.transport = tail.transport "
                    "WHERE chunk.id BETWEEN ? AND ? ORDER BY chunk.id",
                    (last, first, last),
                ).fetchall()
                if not parts or parts[0][0] != first or parts[-1][0] != last:
                    missing_chunks += 1
                elif frame not in b"".join(payload for _, payload in parts):
                    errors.append(f"Frame bytes disagree with raw capture ending at packet {last}")
                    break
                database.execute("INSERT OR IGNORE INTO frames VALUES (?)", (last,))
                frames += 1

    counts = Counter()
    capture_times = {}
    bad_time = Counter()
    fingerprints = {}

    def fingerprint(name, values):
        if name not in fingerprints:
            fingerprints[name] = hashlib.sha256()
        fingerprints[name].update(struct.pack(">" + "q" * len(values), *values))

    def observe(key, sensor):
        if sensor <= 0:
            return
        previous = capture_times.get(key, 0)
        if previous and sensor <= previous:
            bad_time[key[0]] += 1
        capture_times[key] = sensor

    if "android_sensor_events.bin" in files:
        with open_file(files["android_sensor_events.bin"]) as inp:
            for name, sensor, host in phone_records(inp):
                counts[name] += 1
                observe((name,), sensor)
                fingerprint(name, (counts[name], sensor, host))
    if "airpods_samples.bin" in files:
        with open_file(files["airpods_samples.bin"]) as inp:
            for name, source, sensor, host, packet, sub_packet, sample_index in airpod_records(inp):
                counts[name] += 1
                observe((name, *source), sensor)
                fingerprint(name, (sample_index, host, packet, sub_packet))
                if frames and not database.execute("SELECT 1 FROM frames WHERE id=?", (packet,)).fetchone():
                    missing_frames += 1
    if missing_frames or (strict and rx and not frames and any(name.startswith("imu_") for name in counts)):
        errors.append(f"{missing_frames or 'AirPods'} sample references missing reconstructed frames")
    if missing_chunks:
        (errors if strict and not read_json("quality_report.json", {}).get("frames_with_pre_session_or_missing_initial_packet")
         else warnings).append(f"{missing_chunks} frame(s) preserved without all original boundary chunks")
    if bad_time:
        warnings.append(f"Non-increasing positive sensor timestamps: {dict(bad_time)}")

    for name, expected_count in sorted(counts.items()):
        if name not in files:
            continue
        with io.TextIOWrapper(open_file(files[name]), encoding="utf-8", newline="") as inp:
            reader = csv.DictReader(inp)
            count = 0
            csv_digest = hashlib.sha256()
            keys = ("sample_index", "sensor_event_timestamp_ns", "host_arrival_elapsed_ns") if name.startswith("phone_") else (
                "sample_index", "host_monotonic_ns", "raw_packet_index", "sub_packet_index"
            )
            for row in reader:
                count += 1
                if None in row or None in row.values():
                    errors.append(f"{name}: malformed CSV width at sample {count}")
                    break
                csv_digest.update(struct.pack(">" + "q" * len(keys), *(int(row.get(key, "0")) for key in keys)))
            if count != expected_count:
                errors.append(f"{name}: CSV has {count} rows, binary has {expected_count}")
            elif csv_digest.digest() != fingerprints[name].digest():
                errors.append(f"{name}: CSV timestamps or packet references differ from the binary")

    if "clock_anchors.csv" in files:
        previous = -1
        with io.TextIOWrapper(open_file(files["clock_anchors.csv"]), encoding="utf-8", newline="") as inp:
            for row in csv.DictReader(inp):
                before = int(row["monotonic_before_ns"])
                after = int(row["monotonic_after_ns"])
                if before < previous or after < before:
                    errors.append("Clock anchor brackets are non-monotonic")
                    break
                previous = after
    event_types = Counter()
    if "events.jsonl" in files:
        with open_file(files["events.jsonl"]) as stream:
            event_types.update(json.loads(line)["type"] for line in stream if line.strip())
    for name in ("SESSION_START", "SESSION_END"):
        if event_types[name] != 1:
            (errors if strict else warnings).append(f"Expected one {name}, found {event_types[name]}")
    quality = read_json("quality_report.json", {})
    metrics = quality.get("pipeline_9_stage_metrics", {})
    accepted = metrics.get("stage_7_samples_accepted_by_recorder_queue")
    written = metrics.get("stage_8_samples_written_to_storage")
    if written is not None and written != sum(counts.values()):
        (errors if strict else warnings).append(f"Report has {written} written samples, binary has {sum(counts.values())}")
    if accepted is not None and written is not None and accepted != written:
        (errors if strict else warnings).append(f"Recorder accepted {accepted} samples and wrote {written}")
    if quality.get("streams"):
        reported = sum(stream["sample_count"] for stream in quality["streams"])
        if reported != sum(counts.values()):
            (errors if strict else warnings).append(f"Stream report has {reported} samples, binary has {sum(counts.values())}")
    if quality.get("queue_overflows", 0):
        warnings.append(f"Recorder reported {quality['queue_overflows']} queue overflows")
    print(f"{len(declared)} files in manifest, {sum(counts.values())} sensor records, {rx} RX chunks, {frames} frames")
    check_diagnostics(files, open_file, read_json("diagnostics_status.json"), manifest.get("session_id"), warnings, errors)
    for name, count in sorted(counts.items()):
        print(f"  {name:<42} {count:>8}")
    for message in warnings:
        print(f"WARN: {message}")
    for message in errors:
        print(f"FAIL: {message}")
    if not errors:
        print("PASS: verified available records and references")
    return int(bool(errors))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("session", type=Path)
    args = parser.parse_args()
    try:
        with open_dataset(args.session) as (files, open_file), tempfile.TemporaryDirectory() as work:
            database = sqlite3.connect(Path(work) / "provenance.sqlite")
            try:
                return validate_dataset(files, open_file, database)
            finally:
                database.close()
    except (OSError, ValueError, KeyError, zipfile.BadZipFile, sqlite3.Error) as error:
        print(f"FAIL: {error}")
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
