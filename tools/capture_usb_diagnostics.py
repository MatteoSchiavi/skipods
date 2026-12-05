#!/usr/bin/env python3
"""Capture the Skipods diagnostic journal and relevant Android Logcat buffers over ADB."""

import argparse
import json
import re
import subprocess
import time
from datetime import datetime, timezone
from pathlib import Path


PACKAGE = "com.aistudio.apexski.kxzqmv.diagnostic"
REMOTE_JOURNAL = "files/usb-diagnostics.ndjson"
TAGS = (
    "SkipodsUsb", "AndroidRuntime:E", "ActivityManager:I", "ActivityTaskManager:I",
    "BluetoothManagerService", "BluetoothAdapter", "BluetoothSocket", "BluetoothServiceJni",
    "AdapterService", "BluetoothGatt", "GattService", "bt_stack", "bt_btif", "btif_dm", "bluetooth",
)


def follow(command, target, errors):
    with target.open("ab") as stdout, errors.open("ab") as stderr:
        return subprocess.Popen(command, stdout=stdout, stderr=stderr)


def last_logcat_time(path):
    if not path.is_file():
        return "1"
    with path.open("rb") as stream:
        stream.seek(max(0, path.stat().st_size - 65536))
        timestamps = re.findall(rb"(?m)^(\d+\.\d+)\s", stream.read())
    return timestamps[-1].decode("ascii") if timestamps else "1"


def terminate(child):
    if child is None or child.poll() is not None:
        return
    child.terminate()
    try:
        child.wait(timeout=3)
    except subprocess.TimeoutExpired:
        child.kill()
        child.wait(timeout=3)


def capture(adb, output):
    output.mkdir(parents=True, exist_ok=False)
    control = output / "capture-events.ndjson"
    journal = output / "skipods.ndjson"
    logcat = output / "android.log"
    journal_errors = output / "adb-journal.stderr.log"
    logcat_errors = output / "logcat.stderr.log"
    stop_file = output / "stop.capture"
    journal_child = logcat_child = None
    generation = 1
    connected = False

    def event(kind, **fields):
        message = json.dumps({"utc": datetime.now(timezone.utc).isoformat(), "type": kind, **fields})
        with control.open("a", encoding="utf-8") as stream:
            print(message, file=stream)
        print(message, flush=True)

    def query(*args):
        try:
            return subprocess.run([*adb, *args], capture_output=True, timeout=5, check=False)
        except subprocess.TimeoutExpired:
            return None

    def start_journal():
        nonlocal journal, generation
        size = query("shell", "run-as", PACKAGE, "stat", "-c", "%s", REMOTE_JOURNAL)
        if size is None or size.returncode:
            return None
        remote_length = int(size.stdout.strip())
        offset = journal.stat().st_size if journal.is_file() else 0
        if remote_length < offset:
            generation += 1
            journal = output / f"skipods-{generation}.ndjson"
            event("journal_replaced", remote_bytes=remote_length, previous_local_bytes=offset, file=journal.name)
            offset = 0
        child = follow(
            [*adb, "exec-out", "run-as", PACKAGE, "tail", "-c", f"+{offset + 1}", "-F", REMOTE_JOURNAL],
            journal, journal_errors,
        )
        event("journal_follow", offset=offset, file=journal.name)
        return child

    event("capture_started", package=PACKAGE)
    try:
        while not stop_file.exists():
            state = query("get-state")
            online = state is not None and state.returncode == 0 and state.stdout.strip() == b"device"
            if online != connected:
                connected = online
                event("usb_connected" if online else "usb_disconnected")
            if online:
                if logcat_child is None or logcat_child.poll() is not None:
                    since = last_logcat_time(logcat)
                    logcat_child = follow(
                        [*adb, "logcat", "-v", "epoch", "-b", "main", "-b", "system", "-b", "crash",
                         "-T", since, *TAGS, "*:S"], logcat, logcat_errors,
                    )
                    event("logcat_follow", since=since)
                if journal_child is None or journal_child.poll() is not None:
                    journal_child = start_journal()
            else:
                terminate(journal_child)
                terminate(logcat_child)
                journal_child = logcat_child = None
            time.sleep(2)
    except KeyboardInterrupt:
        pass
    finally:
        # Allow the app journal's 250 ms buffered writer to finish before the final byte copy.
        time.sleep(0.5)
        terminate(journal_child)
        terminate(logcat_child)
        if connected:
            offset = journal.stat().st_size if journal.is_file() else 0
            remaining = follow(
                [*adb, "exec-out", "run-as", PACKAGE, "tail", "-c", f"+{offset + 1}", REMOTE_JOURNAL],
                journal, journal_errors,
            )
            try:
                if remaining.wait(timeout=30):
                    event("final_journal_read_failed")
            except subprocess.TimeoutExpired:
                terminate(remaining)
                event("final_journal_read_timed_out")
        event("capture_stopped", journal=journal.name)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--adb", type=Path, required=True)
    parser.add_argument("--serial", required=True)
    parser.add_argument("--output", type=Path, required=True, help="New directory for capture files")
    args = parser.parse_args()
    capture([str(args.adb), "-s", args.serial], args.output)


if __name__ == "__main__":
    main()
