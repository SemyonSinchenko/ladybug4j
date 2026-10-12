#!/usr/bin/env python3
"""Verify the committed native fixtures against their manifest.

Checks every file recorded in fixtures/data/manifest.json: existence and
SHA-256. Also verifies the committed oracle results match the recorded oracle
scripts (same ids, same queries). Stdlib-only.
"""

from __future__ import annotations

import hashlib
import json
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
DATA = HERE / "fixtures" / "data"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main() -> int:
    manifest_path = DATA / "manifest.json"
    if not manifest_path.is_file():
        print("FAIL: fixtures/data/manifest.json is missing")
        return 1
    manifest = json.loads(manifest_path.read_text())
    failures = 0
    checked = 0
    for name, entry in sorted(manifest["fixtures"].items()):
        for rel, expected in sorted(entry["files"].items()):
            p = DATA / rel
            checked += 1
            if not p.is_file():
                print(f"FAIL {name}/{rel}: missing")
                failures += 1
                continue
            actual = sha256(p)
            if actual != expected:
                print(f"FAIL {name}/{rel}: sha256 {actual} != recorded {expected}")
                failures += 1
    expected_fixtures = {"small_db", "small_db_wal"}
    if set(manifest["fixtures"]) != expected_fixtures:
        print(f"FAIL: manifest fixtures {sorted(manifest['fixtures'])} != {sorted(expected_fixtures)}")
        failures += 1
    recorded_files = {
        rel for entry in manifest["fixtures"].values() for rel in entry["files"]
    }
    actual_files = {
        str(path.relative_to(DATA))
        for path in DATA.rglob("*")
        if path.is_file() and path.name != "manifest.json"
    }
    for rel in sorted(actual_files - recorded_files):
        print(f"FAIL {rel}: fixture artifact is not recorded in the manifest")
        failures += 1
    for name, entry in manifest["fixtures"].items():
        wal_name = f"{name}.wal"
        if entry["has-wal"] != (wal_name in entry["files"]):
            print(f"FAIL {name}: has-wal does not match the recorded artifacts")
            failures += 1
    if manifest.get("semantic-deterministic") is not True:
        print("FAIL: fixture generator did not establish semantic determinism")
        failures += 1
    binary_metadata = manifest.get("binary", {})
    missing_binary_metadata = {"source", "sha256", "compiler", "binary-abi"} - set(binary_metadata)
    if missing_binary_metadata:
        print(f"FAIL: fixture binary metadata is missing {sorted(missing_binary_metadata)}")
        failures += 1
    platform_metadata = manifest.get("platform", {})
    required_metadata = {
        "abi", "byte-order", "ladybug-page-size", "ladybug-vector-capacity", "storage-version"
    }
    missing_metadata = required_metadata - set(platform_metadata)
    if missing_metadata:
        print(f"FAIL: fixture platform metadata is missing {sorted(missing_metadata)}")
        failures += 1
    # Size guard: committed fixtures stay tiny; larger databases are
    # regenerated on demand, never committed.
    max_fixture_bytes = 1024 * 1024
    for rel, expected in sorted(
        (rel, e) for name, entry in manifest["fixtures"].items() for rel, e in entry["files"].items()
    ):
        p = DATA / rel
        if p.is_file() and p.stat().st_size > max_fixture_bytes:
            print(f"FAIL {rel}: {p.stat().st_size} bytes exceeds the {max_fixture_bytes}-byte fixture threshold")
            failures += 1
    scripts_path = HERE / "fixtures" / "oracle" / "small_db.jsonl"
    results_path = HERE / "fixtures" / "oracle" / "small_db.results.jsonl"
    scripts = [json.loads(line) for line in scripts_path.read_text().splitlines() if line.strip()]
    results = [json.loads(line) for line in results_path.read_text().splitlines() if line.strip()]
    if len(scripts) != len(results):
        print(f"FAIL: {len(scripts)} oracle scripts but {len(results)} committed results")
        failures += 1
    else:
        for script, result in zip(scripts, results):
            for field in ("id", "fixture", "query", "parameters", "schema", "ordering"):
                if script.get(field) != result.get(field):
                    print(f"FAIL oracle {script.get('id')}: committed {field} is stale")
                    failures += 1

    if failures:
        print(f"{failures} failures across {checked} fixture checksum checks")
        return 1
    print(f"fixtures OK: {checked} files and {len(results)} oracle results match their manifests")
    return 0


if __name__ == "__main__":
    sys.exit(main())
