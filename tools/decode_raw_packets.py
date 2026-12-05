#!/usr/bin/env python3
"""
Apex Ski — Offline Binary Decoder for raw_packets.bin (AXPK v1) & android_sensor_events.bin (AXAS v1)
Matches Addendum v2.1 / Spec v2.0 Section 18.2.
"""
import argparse
import os
import struct
from typing import Iterator, Tuple

MAGIC_AXPK = 0x4158504B  # "AXPK"
MAGIC_AXAS = 0x41584153  # "AXAS"


def iter_raw_packets(path: str) -> Iterator[Tuple[int, str, int, str, int, bytes]]:
    with open(path, "rb") as f:
        hdr = f.read(8)
        if len(hdr) < 8:
            raise ValueError("Truncated AXPK header")
        magic, version, _ = struct.unpack("<IHH", hdr)
        if magic != MAGIC_AXPK or version != 1:
            raise ValueError(f"Unexpected magic/version: {hex(magic)} v{version}")
        while True:
            len_bytes = f.read(4)
            if not len_bytes:
                break
            (record_len,) = struct.unpack("<I", len_bytes)
            rec = f.read(record_len)
            if len(rec) < record_len:
                raise EOFError("Truncated AXPK record")
            mono_ns, direction, segment_id, tid_len = struct.unpack_from("<QBI B", rec, 0)
            off = 14
            tid = rec[off : off + tid_len].decode("utf-8", errors="replace")
            off += tid_len
            pkt_index, payload_len = struct.unpack_from("<QI", rec, off)
            off += 12
            payload = rec[off : off + payload_len]
            yield mono_ns, ("RX" if direction == 0 else "TX"), segment_id, tid, pkt_index, payload


def iter_android_sensors(path: str) -> Iterator[Tuple[int, int, int, int, Tuple[float, ...]]]:
    with open(path, "rb") as f:
        hdr = f.read(8)
        if len(hdr) < 8:
            raise ValueError("Truncated AXAS header")
        # Android DataOutputStream writes big-endian
        magic, version = struct.unpack(">II", hdr)
        if magic != MAGIC_AXAS or version != 1:
            raise ValueError(f"Unexpected magic/version: {hex(magic)} v{version}")
        while True:
            fixed = f.read(28)
            if not fixed:
                break
            if len(fixed) < 28:
                raise EOFError("Truncated AXAS record header")
            s_type, accuracy, event_ts_ns, arrival_ts_ns, count = struct.unpack(">iiqqi", fixed)
            val_bytes = f.read(4 * count)
            if len(val_bytes) < 4 * count:
                raise EOFError("Truncated AXAS float values")
            vals = struct.unpack(f">{count}f", val_bytes)
            yield s_type, accuracy, event_ts_ns, arrival_ts_ns, vals


def main() -> None:
    parser = argparse.ArgumentParser(description="Decode Apex Ski binary logs")
    parser.add_argument("session_dir", help="Path to exported session directory")
    args = parser.parse_args()

    pkt_path = os.path.join(args.session_dir, "raw_packets.bin")
    if os.path.exists(pkt_path):
        count = sum(1 for _ in iter_raw_packets(pkt_path))
        print(f"raw_packets.bin: {count} packets decoded cleanly")

    as_path = os.path.join(args.session_dir, "android_sensor_events.bin")
    if os.path.exists(as_path):
        count = sum(1 for _ in iter_android_sensors(as_path))
        print(f"android_sensor_events.bin: {count} Android sensor events decoded cleanly")


if __name__ == "__main__":
    main()
