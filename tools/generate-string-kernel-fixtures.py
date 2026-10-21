#!/usr/bin/env python3
"""Generate/check the bounded v0.21.1 string-kernel oracle fixture."""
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
ROOT = REPO / "fixtures/native-v47/string-kernels"
MANIFEST = ROOT / "string-kernel-manifest.json"
IDENTITY = REPO / ".build-cache/oracle-v0.21.1/oracle-identity.json"
SCHEMA = "ladybug4j.string-kernel-fixture-manifest/2"
ANSI = re.compile(r"\x1b\[[0-9;?]*[A-Za-z]|\x1b\[[0-9;]*[Hf]|\x1b\[[0-9;]*[ABCDJKsu]|\x1b\][^\x07]*(?:\x07|$)")
EDGE_VALUES = ["", "ascii", "café", "漢字", "🙂", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab", "a" * 400, None]
RESULT_FILES = {
    "equals": "oracle-equals.jsonl",
    "contains": "oracle-contains.jsonl",
    "hashRows": "oracle-row-hashes.jsonl",
    "hashConstants": "oracle-constant-hashes.jsonl",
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


def generate():
    identity = json.loads(IDENTITY.read_text())
    binary = REPO / identity["binaryPath"]
    if run([str(binary), "--version"], timeout=10).strip() != "Lbug 0.21.1":
        raise SystemExit("wrong oracle version")
    if ROOT.exists():
        shutil.rmtree(ROOT)
    ROOT.mkdir(parents=True)
    database = ROOT / "string-kernel-db"
    with tempfile.TemporaryDirectory() as temporary:
        temporary = Path(temporary)
        history = temporary / "history"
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
        run([str(binary), str(database), "-p", str(history)], stdin=create, timeout=180)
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
        }
        for name, statement in statements.items():
            (ROOT / RESULT_FILES[name]).write_text(query(binary, database, history, statement))

    files = {
        path.name: {"sha256": sha(path), "size": path.stat().st_size}
        for path in sorted(ROOT.iterdir())
        if path.is_file() and path != MANIFEST
    }
    manifest = {
        "schema": SCHEMA,
        "nativeTarget": {
            "tag": "v0.21.1",
            "commit": "17a70e51c31b50d30231da32154d9ff4bef0d95f",
            "storageVersion": 47,
        },
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "assetSha256": identity["assetSha256"],
            "reportedVersion": identity["reportedVersion"],
        },
        "database": {
            "path": "string-kernel-db",
            "rows": len(rows),
            "sha256": files["string-kernel-db"]["sha256"],
        },
        "corpus": {
            "edgeRows": [
                {"id": row, "kind": kind}
                for row, kind in enumerate(
                    ["empty", "ascii", "multibyte-latin", "multibyte-cjk", "multibyte-emoji", "adversarial-repeated-prefix", "long", "null"]
                )
            ],
            "dictionary": {"firstId": 8, "lastId": 5007, "distinctEntries": 5000, "minimumEntryBytes": 81},
            "pureJvmCases": ["invalid-utf8"],
        },
        "captures": [
            {"case": name, "path": path, "sha256": files[path]["sha256"], "format": "jsonlines"}
            for name, path in RESULT_FILES.items()
        ],
        "nativeSemanticResolution": {
            "emptyNeedleContained": False,
            "reason": "Pinned v0.21.1 Find::operation overwrites its initial empty-needle result; captured native output is authoritative.",
        },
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
        "tag": "v0.21.1",
        "commit": "17a70e51c31b50d30231da32154d9ff4bef0d95f",
        "storageVersion": 47,
    }
    assert manifest["oracle"]["reportedVersion"] == "Lbug 0.21.1"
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

    corpus = manifest["corpus"]
    assert [row["id"] for row in corpus["edgeRows"]] == list(range(8))
    assert {row["kind"] for row in corpus["edgeRows"]} == {
        "empty", "ascii", "multibyte-latin", "multibyte-cjk", "multibyte-emoji", "adversarial-repeated-prefix", "long", "null"
    }
    dictionary = corpus["dictionary"]
    assert dictionary["lastId"] - dictionary["firstId"] + 1 == dictionary["distinctEntries"] == 5000
    assert dictionary["distinctEntries"] * dictionary["minimumEntryBytes"] > 4096
    assert corpus["pureJvmCases"] == ["invalid-utf8"]
    assert manifest["nativeSemanticResolution"]["emptyNeedleContained"] is False
    print("string-kernel fixtures OK")


if __name__ == "__main__":
    check() if sys.argv[1:] == ["--check"] else generate()
