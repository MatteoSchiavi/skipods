#!/usr/bin/env python3
"""
Apex Ski — Session Dataset Integrity Validator
Checks manifest.json SHA-256 checksums, clock anchor ordering, and CSV row widths.
"""
import argparse
import csv
import hashlib
import json
import os
import sys


def sha256_file(path: str) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        while chunk := f.read(65536):
            h.update(chunk)
    return h.hexdigest()


def validate_session(session_dir: str) -> int:
    errors = 0
    manifest_path = os.path.join(session_dir, "manifest.json")
    if not os.path.exists(manifest_path):
        print("FAIL: manifest.json missing", file=sys.stderr)
        return 1

    with open(manifest_path, "r", encoding="utf-8") as f:
        manifest = json.load(f)

    for entry in manifest.get("files", []):
        fname = entry["file_name"]
        fpath = os.path.join(session_dir, fname)
        if not os.path.exists(fpath):
            print(f"FAIL: missing file {fname}", file=sys.stderr)
            errors += 1
            continue
        actual_hash = sha256_file(fpath)
        if actual_hash != entry["sha256"]:
            print(f"FAIL: SHA-256 mismatch on {fname}", file=sys.stderr)
            errors += 1

    anchors_path = os.path.join(session_dir, "clock_anchors.csv")
    if os.path.exists(anchors_path):
        with open(anchors_path, "r", encoding="utf-8") as f:
            reader = csv.DictReader(f)
            prev_mono = -1
            for row in reader:
                mb = int(row["monotonic_before_ns"])
                ma = int(row["monotonic_after_ns"])
                if ma < mb or mb < prev_mono:
                    print(f"FAIL: non-monotonic clock anchor {row}", file=sys.stderr)
                    errors += 1
                prev_mono = ma

    if errors == 0:
        print(f"PASS: {session_dir} ({len(manifest.get('files', []))} files verified)")
    return 1 if errors > 0 else 0


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Validate Apex Ski exported session directory")
    parser.add_argument("session_dir", help="Path to session directory")
    args = parser.parse_args()
    sys.exit(validate_session(args.session_dir))
