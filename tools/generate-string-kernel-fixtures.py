#!/usr/bin/env python3
"""Generate/check the bounded v0.22.1 string-kernel oracle fixture.

Usage:
    python3 tools/generate-string-kernel-fixtures.py                      # rerun the oracle (lbug_cli)
    python3 tools/generate-string-kernel-fixtures.py --rebuild-database   # rebuild the database first
    python3 tools/generate-string-kernel-fixtures.py --check              # verify (no oracle)
    python3 tools/generate-string-kernel-fixtures.py --rewrite-resolution # manifest resolution only (no oracle)

The captures stay native evidence. Where Ladybug4j departs from them on purpose, the manifest's
`nativeSemanticResolution` names the native result and the Ladybug4j result (`beyond-native`).
"""
from __future__ import annotations

import hashlib
import json
import re
import shutil
import subprocess
import sys
import tempfile
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ROOT = REPO / "fixtures/native-v49/string-kernels"
MANIFEST = ROOT / "string-kernel-manifest.json"
IDENTITY = REPO / ".build-cache/oracle-v0.22.1/oracle-identity.json"
SCHEMA = "ladybug4j.string-kernel-fixture-manifest/2"
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\[[0-9;]*[Hf]|\x1b\[[0-9;]*[ABCDJKsu]|\x1b\][^\x07]*(?:\x07|$)")
EDGE_VALUES = ["", "ascii", "café", "漢字", "🙂", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab", "a" * 400, None]
ALPHABET = "abcdefghijklmnopqrstuvwxyz"
# Native `v0.22.1` Find::operation overwrites its initial empty-needle result, so the captured
# `empty` column is false; Ladybug4j returns true for every non-null value (change 135.17 D4).
NATIVE_SEMANTIC_RESOLUTION = {
    "emptyNeedleContained": False,
    "reason": "Pinned v0.22.1 Find::operation overwrites its initial empty-needle result; the captured native output records it.",
    "ladybug4jEmptyNeedleContained": True,
    "intent": "beyond-native",
    "divergence": (
        "Ladybug4j returns true for CONTAINS with an empty needle over every non-null value, as "
        "upstream b786c7ea4 does after the tag; null operands stay null (change 135.17, D4). The "
        "captured `empty` column stays native evidence."
    ),
}
RESULT_FILES = {
    "equals": "oracle-equals.jsonl",
    "contains": "oracle-contains.jsonl",
    "hashRows": "oracle-row-hashes.jsonl",
    "hashConstants": "oracle-constant-hashes.jsonl",
    "prefixHashes": "oracle-prefix-hashes.jsonl",
    "storageLayout": "oracle-storage-layout.jsonl",
}


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def run(command, *, stdin=None, timeout=120):
    result = subprocess.run(
        command,
        input=stdin,
        text=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=timeout,
    )
    if result.returncode:
        raise SystemExit(
            f"command failed ({result.returncode}): {' '.join(map(str, command))}\n{result.stdout}"
        )
    return result.stdout


def normalize_jsonlines(text, database):
    text = ANSI.sub("", text.replace("\r\n", "\n")).replace(str(database), "<db>")
    lines = []
    for raw in text.splitlines():
        line = raw.strip()
        if not line or line.startswith(("Opening the database", "Enter \":help\"", "Time:")):
            continue
        parsed = json.loads(line)
        lines.append(json.dumps(parsed, ensure_ascii=False, separators=(",", ":")))
    return "\n".join(lines) + "\n"


def query(binary, database, history, statement):
    raw = run(
        [str(binary), str(database), "-r", "-p", str(history), "-m", "jsonlines", "-s", "-b"],
        stdin=statement + "\n:quit\n",
        timeout=60,
    )
    return normalize_jsonlines(raw, database)


def build_database(binary, database, temporary):
    """Build the string-kernel database with the oracle: 8 edge rows, then 5000 distinct values."""
    history = temporary / "build-history"
    history.mkdir()
    csv = temporary / "values.csv"
    rows = list(enumerate(EDGE_VALUES))
    rows += [(row, f"dictionary-{row:05d}-" + "x" * 64) for row in range(8, 5008)]
    with csv.open("w") as output:
        for row, value in rows:
            output.write(f"{row},\n" if value is None else f'{row},"{value}"\n')
    create = (
        "CREATE NODE TABLE strings(id INT64 PRIMARY KEY, value STRING);\n"
        f"COPY strings FROM '{csv}';\nCHECKPOINT;\n:quit\n"
    )
    database.unlink(missing_ok=True)
    run([str(binary), str(database), "-p", str(history)], stdin=create, timeout=180)
    leftovers = [path.name for path in database.parent.iterdir() if path.name.startswith(database.name + ".")]
    if leftovers:
        raise SystemExit(f"oracle left WAL or shadow files next to the database: {leftovers}")


def generate(rebuild_database=False):
    identity = json.loads(IDENTITY.read_text())
    binary = REPO / identity["binaryPath"]
    if run([str(binary), "--version"], timeout=10).strip() != "Lbug 0.22.1":
        raise SystemExit("wrong oracle version")
    ROOT.mkdir(parents=True, exist_ok=True)
    database = ROOT / "string-kernel-db"
    if rebuild_database:
        with tempfile.TemporaryDirectory() as temporary:
            build_database(binary, database, Path(temporary))
    if not database.is_file():
        raise SystemExit(
            "missing committed string-kernel-db; v0.22.1 creates random database IDs and "
            "wall-clock metadata, so database bytes cannot be reproduced; rerun with "
            "--rebuild-database to build a new one"
        )
    for result_file in RESULT_FILES.values():
        (ROOT / result_file).unlink(missing_ok=True)
    with tempfile.TemporaryDirectory() as temporary:
        temporary = Path(temporary)
        history = temporary / "history"
        history.mkdir()
        rows = 5008
        statements = {
            "equals": "MATCH (n:strings) WHERE n.id < 8 RETURN n.id AS id, n.value = 'ascii' AS eq ORDER BY n.id;",
            "contains": (
                "MATCH (n:strings) WHERE n.id < 8 RETURN n.id AS id, "
                "contains(n.value, 'aaaaab') AS repeated, contains(n.value, '') AS empty, "
                "contains(n.value, 'this needle is deliberately longer than every short value') AS over "
                "ORDER BY n.id;"
            ),
            "hashRows": "MATCH (n:strings) WHERE n.id < 8 RETURN n.id AS id, hash(n.value) AS hash ORDER BY n.id;",
            "hashConstants": (
                "RETURN hash('') AS emptyHash, hash('a') AS aHash, hash('é') AS accentHash, "
                "hash('🙂') AS emojiHash, hash('abcdefghijklmnopqrstuvwxyz') AS alphabetHash;"
            ),
            "prefixHashes": (
                "RETURN "
                + ", ".join(f"hash('{ALPHABET[:length]}') AS h{length}" for length in range(26))
                + ";"
            ),
            "storageLayout": (
                "CALL storage_info('strings') WHERE table_type = 'NODE' "
                "RETURN column_name, data_type, start_page_idx, num_pages, num_values, compression "
                "ORDER BY column_name;"
            ),
        }
        for name, statement in statements.items():
            text = query(binary, database, history, statement)
            if name == "prefixHashes":
                row = json.loads(text.strip())
                text = (
                    "\n".join(
                        json.dumps({"length": length, "hash": row[f"h{length}"]}, separators=(",", ":"))
                        for length in range(26)
                    )
                    + "\n"
                )
            (ROOT / RESULT_FILES[name]).write_text(text)

    files = {
        path.name: {"sha256": sha(path), "size": path.stat().st_size}
        for path in sorted(ROOT.iterdir())
        if path.is_file() and path != MANIFEST
    }
    manifest = {
        "schema": SCHEMA,
        "nativeTarget": {
            "tag": "v0.22.1",
            "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
            "storageVersion": 49,
        },
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "reportedVersion": identity["reportedVersion"],
        },
        "database": {
            "path": "string-kernel-db",
            "rows": rows,
            "sha256": files["string-kernel-db"]["sha256"],
        },
        "corpus": {
            "edgeRows": [
                {"id": row, "kind": kind}
                for row, kind in enumerate(
                    ["empty", "ascii", "multibyte-latin", "multibyte-cjk", "multibyte-emoji", "adversarial-repeated-prefix", "long", "null"]
                )
            ],
            "generatedDistinctRows": {
                "firstId": 8,
                "lastId": 5007,
                "distinctValues": 5000,
                "minimumValueBytes": 81,
            },
            "nativeDictionaryEvidence": {
                "source": "oracle-storage-layout.jsonl from v0.22.1 storage_info('strings')",
                "representation": ["value_index", "value_offset", "value_data"],
                "dictionaryEntries": 5007,
                "dataBytes": 405450,
                "dataStartPage": 9,
                "dataPages": 99,
                "pageSizeBytes": 4096,
                "crossesPageBoundary": True,
                "sourceCrossCheck": (
                    "v0.22.1 StringColumn::writeSegment stores DictionaryColumn::append results "
                    "in the index chunk; DictionaryChunk owns offset and string-data chunks."
                ),
            },
            "pureJvmCases": ["invalid-utf8"],
        },
        "captures": [
            {"case": name, "path": path, "sha256": files[path]["sha256"], "format": "jsonlines"}
            for name, path in RESULT_FILES.items()
        ],
        "reproducibility": {
            "databaseBytes": "committed-oracle-artifact",
            "reason": (
                "The v0.22.1 oracle writes a random databaseID UUID and wall-clock metadata. "
                "Generation therefore preserves the committed database and deterministically "
                "recaptures normalized query and storage_info output from it; "
                "--rebuild-database rebuilds it first from the fixed CSV corpus."
            ),
        },
        "nativeSemanticResolution": NATIVE_SEMANTIC_RESOLUTION,
        "files": files,
    }
    MANIFEST.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
    print("wrote", MANIFEST.relative_to(REPO))


def read_rows(path):
    return [json.loads(line) for line in path.read_text().splitlines()]


def check():
    manifest = json.loads(MANIFEST.read_text())
    assert manifest["schema"] == SCHEMA
    assert manifest["nativeTarget"] == {
        "tag": "v0.22.1",
        "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
        "storageVersion": 49,
    }
    assert manifest["oracle"]["reportedVersion"] == "Lbug 0.22.1"
    assert manifest["reproducibility"]["databaseBytes"] == "committed-oracle-artifact"
    assert "random databaseID UUID" in manifest["reproducibility"]["reason"]
    actual = {path.name for path in ROOT.iterdir() if path.is_file() and path != MANIFEST}
    assert actual == set(manifest["files"])
    for name, fact in manifest["files"].items():
        path = ROOT / name
        assert sha(path) == fact["sha256"] and path.stat().st_size == fact["size"], name
    assert manifest["database"]["sha256"] == manifest["files"][manifest["database"]["path"]]["sha256"]
    captures = {capture["case"]: capture for capture in manifest["captures"]}
    assert set(captures) == set(RESULT_FILES)
    for case, expected_path in RESULT_FILES.items():
        capture = captures[case]
        assert capture == {
            "case": case,
            "path": expected_path,
            "sha256": manifest["files"][expected_path]["sha256"],
            "format": "jsonlines",
        }

    equals = read_rows(ROOT / RESULT_FILES["equals"])
    contains = read_rows(ROOT / RESULT_FILES["contains"])
    row_hashes = read_rows(ROOT / RESULT_FILES["hashRows"])
    constants = read_rows(ROOT / RESULT_FILES["hashConstants"])
    prefix_hashes = read_rows(ROOT / RESULT_FILES["prefixHashes"])
    storage_layout = read_rows(ROOT / RESULT_FILES["storageLayout"])
    assert len(equals) == len(contains) == len(row_hashes) == 8
    assert [row["id"] for row in equals] == [row["id"] for row in contains] == [row["id"] for row in row_hashes] == list(range(8))
    assert all(set(row) == {"id", "eq"} for row in equals)
    assert all(set(row) == {"id", "repeated", "empty", "over"} for row in contains)
    assert all(set(row) == {"id", "hash"} for row in row_hashes)
    assert [row["eq"] for row in equals] == [False, True, False, False, False, False, False, None]
    assert [row["repeated"] for row in contains] == [False, False, False, False, False, True, False, None]
    assert [row["empty"] for row in contains] == [False] * 7 + [None]
    assert [row["over"] for row in contains] == [False] * 7 + [None]
    assert len(constants) == 1 and set(constants[0]) == {"emptyHash", "aHash", "accentHash", "emojiHash", "alphabetHash"}
    assert constants[0]["emptyHash"] == 0 and constants[0]["alphabetHash"] == 9104084928602851009
    assert len(prefix_hashes) == 26
    assert all(set(row) == {"length", "hash"} for row in prefix_hashes)
    assert [row["length"] for row in prefix_hashes] == list(range(26))
    assert prefix_hashes[0]["hash"] == 0
    assert prefix_hashes[1]["hash"] == 7227736731350186196
    assert prefix_hashes[25]["hash"] == 14412328958183710534

    corpus = manifest["corpus"]
    assert [row["id"] for row in corpus["edgeRows"]] == list(range(8))
    assert {row["kind"] for row in corpus["edgeRows"]} == {
        "empty", "ascii", "multibyte-latin", "multibyte-cjk", "multibyte-emoji", "adversarial-repeated-prefix", "long", "null"
    }
    generated = corpus["generatedDistinctRows"]
    assert generated["lastId"] - generated["firstId"] + 1 == generated["distinctValues"] == 5000
    assert generated["minimumValueBytes"] == 81
    by_column = {row["column_name"]: row for row in storage_layout}
    assert set(by_column) == {"id", "id_null", "value", "value_null", "value_index", "value_data", "value_offset"}
    evidence = corpus["nativeDictionaryEvidence"]
    data = by_column["value_data"]
    offsets = by_column["value_offset"]
    indexes = by_column["value_index"]
    assert evidence["representation"] == ["value_index", "value_offset", "value_data"]
    assert evidence["dictionaryEntries"] == offsets["num_values"] == 5007
    assert evidence["dataBytes"] == data["num_values"] == 405450
    assert evidence["dataStartPage"] == data["start_page_idx"] == 9
    assert evidence["dataPages"] == data["num_pages"] == 99
    assert evidence["pageSizeBytes"] == 4096
    assert evidence["crossesPageBoundary"] is True and data["num_pages"] > 1
    assert indexes["num_values"] == 5008
    assert corpus["pureJvmCases"] == ["invalid-utf8"]
    assert manifest["nativeSemanticResolution"] == NATIVE_SEMANTIC_RESOLUTION
    print("string-kernel fixtures OK")


def rewrite_resolution():
    """Rewrites only the manifest's `nativeSemanticResolution`, without the oracle: for a change
    to how Ladybug4j departs from a capture, never to the captures."""
    manifest = json.loads(MANIFEST.read_text())
    manifest["nativeSemanticResolution"] = NATIVE_SEMANTIC_RESOLUTION
    MANIFEST.write_text(json.dumps(manifest, indent=2, ensure_ascii=False) + "\n")
    print("rewrote", MANIFEST.relative_to(REPO))


if __name__ == "__main__":
    if sys.argv[1:] == ["--check"]:
        check()
    elif sys.argv[1:] == ["--rewrite-resolution"]:
        rewrite_resolution()
    elif sys.argv[1:] in ([], ["--rebuild-database"]):
        generate(rebuild_database=sys.argv[1:] == ["--rebuild-database"])
    else:
        raise SystemExit(
            "usage: generate-string-kernel-fixtures.py [--check | --rebuild-database | --rewrite-resolution]"
        )
