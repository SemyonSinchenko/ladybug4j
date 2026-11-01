#!/usr/bin/env python3
"""Decode a Ladybug v0.22.1 CSR relationship database without the native oracle.

The reference decoder reads the catalog and storage-metadata CSR header chunks and relationship
data columns with `tools/generate-csr-scan-fixtures.py`, then emits exact per-node adjacency lists
`[neighborOffset, relationshipOffset]`. It is the independent check that the Java reader must match:
the stage-09 generator cross-checks every captured oracle list against this decoder before the Java
scan exists.

Usage:
    python3 tools/csr-scan-reference-decoder.py <db> [--table knows] [--direction fwd]
                                                 [--nodes 1,2,8] [--json]
    python3 tools/csr-scan-reference-decoder.py --verify   # re-check all manifest captures
"""

from __future__ import annotations

import argparse
import importlib.util
import json
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
GENERATOR = REPO / "tools/generate-csr-scan-fixtures.py"


def load_generator():
    spec = importlib.util.spec_from_file_location("ladybug_csr_fixtures", GENERATOR)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


g = load_generator()


def parse_nodes(raw):
    if not raw:
        return None
    return {int(part) for part in raw.split(",") if part.strip()}


def decode(path, table, direction_name, nodes, limit):
    db = g.decode_database(path)
    groups = [group for group in db["relGroups"] if table in (None, group["name"])]
    if not groups:
        raise SystemExit(f"no relationship group named {table!r}")
    direction = {"fwd": 0, "bwd": 1, "0": 0, "1": 1}[direction_name]
    output = {"database": str(path), "sha256": db["header"]["sha256"], "tables": {}}
    for group in groups:
        group_out = {
            "groupId": group["groupId"],
            "name": group["name"],
            "storageDirection": group["storageDirection"],
            "directions": {},
        }
        for decoded_direction in group["inners"][0]["directions"]:
            if decoded_direction["direction"] != direction:
                continue
            group_out["directions"][str(direction)] = {
                "nodeGroups": [],
            }
            listed = 0
            for group_index, group_decode in enumerate(decoded_direction["groups"]):
                group_entry = {
                    "groupIndex": group_index,
                    "offsetCount": group_decode["offsetCount"],
                    "lengthCount": group_decode["lengthCount"],
                    "dataRows": group_decode["dataRows"],
                    "gaps": group_decode["gaps"],
                    "maxOffset": group_decode["maxOffset"],
                    "offsetCodec": group_decode["offsetCodec"],
                    "lengthCodec": group_decode["lengthCodec"],
                    "adjacency": [],
                }
                for node, entries in sorted(group_decode["adjacency"].items()):
                    if nodes is not None and node not in nodes:
                        continue
                    if list_nodes_only(limit, listed):
                        break
                    group_entry["adjacency"].append(
                        [node, [[neighbor, rel] for neighbor, rel in entries]])
                    listed += 1
                group_out["directions"][str(direction)]["nodeGroups"].append(group_entry)
        output["tables"][group["name"]] = group_out
    return output


def list_nodes_only(limit, listed):
    return limit is not None and listed >= limit


def verify():
    if not g.MANIFEST.is_file():
        raise SystemExit(f"missing manifest {g.MANIFEST}")
    manifest = json.loads(g.MANIFEST.read_text())
    failures = []
    checked = 0
    for name in g.DB_NAMES:
        db = g.decode_database(g.FIXTURE_ROOT / name / name)
        captures = manifest["databases"][name].get("captures")
        if not captures:
            continue
        captured = captures if isinstance(captures, list) else captures.get("captures", [])
        for capture in captured:
            label = capture["label"]
            if "fwd-list-" in label:
                table = label.split("-fwd-list-")[0]
                direction = 0
            elif "bwd-list-" in label:
                table = label.split("-bwd-list-")[0]
                direction = 1
            else:
                continue
            property_columns = ([(3, 2), (4, 3)]
                                if table == "knows" and direction == 0
                                else [(3, 2)])
            try:
                checked += g.cross_check_oracle_lists(
                    [capture], db, table, direction, label, property_columns)
            except AssertionError as error:
                failures.append(str(error))
    if failures:
        for failure in failures:
            print(f"error: {failure}", file=sys.stderr)
        return 1
    print(f"reference decoder reproduced {checked} captured oracle lists")
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("database", nargs="?", help="path to a v0.22.1 database file")
    parser.add_argument("--table", help="relationship table name")
    parser.add_argument("--direction", default="fwd", choices=["fwd", "bwd", "0", "1"])
    parser.add_argument("--nodes", help="comma-separated bound node offsets")
    parser.add_argument("--limit", type=int, default=None,
                        help="emit at most this many non-empty adjacency lists")
    parser.add_argument("--json", action="store_true", help="pretty-print JSON")
    parser.add_argument("--verify", action="store_true",
                        help="verify every manifest capture against the decoder")
    args = parser.parse_args()
    if args.verify:
        return verify()
    if not args.database:
        parser.error("a database path is required unless --verify is used")
    decoded = decode(Path(args.database), args.table, args.direction,
                     parse_nodes(args.nodes), args.limit)
    if args.json:
        print(json.dumps(decoded, indent=1))
        return 0
    for name, table in decoded["tables"].items():
        print(f"{name} (group {table['groupId']}, storage direction "
              f"{table['storageDirection']})")
        for direction, values in table["directions"].items():
            for group in values["nodeGroups"]:
                print(f"  direction {direction} group {group['groupIndex']}: "
                      f"{group['offsetCount']} header values, {group['dataRows']} data rows, "
                      f"{group['gaps']} gap rows, codecs {group['offsetCodec']}/"
                      f"{group['lengthCodec']}")
                for node, entries in group["adjacency"]:
                    print(f"    node {node}: {entries}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
