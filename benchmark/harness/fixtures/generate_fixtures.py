#!/usr/bin/env python3
"""Generate the small deterministic native fixtures.

Produces, under benchmark/harness/fixtures/data/:
  small_db/       checkpointed database (clean close)
  small_db_wal/   checkpointed database plus an un-checkpointed WAL commit
                  (the writer was SIGKILLed, exactly the pending-WAL state a
                  later W0 stage must read without recovering)
  manifest.json   generator metadata: toolchain, commands, per-file checksums,
                  and whether byte-generation was deterministic on this host

The fixtures are tiny and committed; this script is also the documented way
to regenerate them. Run it twice and compare manifests to re-verify
determinism on your host.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import shutil
import signal
import struct
import subprocess
import sys
import tempfile
import time
from pathlib import Path

REPO = Path(__file__).resolve().parents[3]
DATA_DIR = Path(__file__).resolve().parent / "data"

SETUP_STATEMENTS = [
    "CREATE NODE TABLE Person (id INT64 PRIMARY KEY, name STRING, age INT64)",
    "CREATE REL TABLE Knows (FROM Person TO Person, since DATE)",
    "CREATE (:Person {id: 0, name: 'Ada', age: 36})",
    "CREATE (:Person {id: 1, name: 'Bruno', age: 41})",
    "CREATE (:Person {id: 2, name: 'Chen', age: 28})",
    "CREATE (:Person {id: 3, name: 'Dana', age: 33})",
    "CREATE (:Person {id: 4, name: 'Elif', age: 47})",
    "MATCH (a:Person {id: 0}), (b:Person {id: 1}) CREATE (a)-[:Knows {since: date('2020-01-01')}]->(b)",
    "MATCH (a:Person {id: 1}), (b:Person {id: 2}) CREATE (a)-[:Knows {since: date('2021-02-02')}]->(b)",
    "MATCH (a:Person {id: 2}), (b:Person {id: 3}) CREATE (a)-[:Knows {since: date('2022-03-03')}]->(b)",
    "MATCH (a:Person {id: 3}), (b:Person {id: 4}) CREATE (a)-[:Knows {since: date('2023-04-04')}]->(b)",
    "MATCH (a:Person {id: 4}), (b:Person {id: 0}) CREATE (a)-[:Knows {since: date('2024-05-05')}]->(b)",
]

# Second write batch that stays un-checkpointed in small_db_wal.
WAL_APPEND_STATEMENTS = [
    "CREATE (:Person {id: 5, name: 'Faro', age: 19})",
    "CREATE (:Person {id: 6, name: 'Gina', age: 52})",
    "MATCH (a:Person {id: 5}), (b:Person {id: 6}) CREATE (a)-[:Knows {since: date('2025-06-06')}]->(b)",
]


def ensure_semicolon(statement: str) -> str:
    # The shell accumulates input until a semicolon; without one, an --init
    # script silently executes nothing.
    return statement if statement.rstrip().endswith(";") else statement.rstrip() + ";"


def shell_command(binary: Path, database: Path, *, readonly: bool, history_dir: str) -> list[str]:
    cmd = [str(binary), str(database), "-m", "jsonlines", "-s", "-b", "-p", history_dir]
    if readonly:
        cmd.append("-r")
    return ["stdbuf", "-oL", *cmd]


def run_shell(binary: Path, database: Path, statements: list[str], *, readonly: bool = False,
              timeout: int = 120) -> subprocess.CompletedProcess:
    # Queries and results flow through stdin: the --init script path of the
    # v0.21.1 shell prints errors but suppresses successful result output.
    batch = "\n".join(ensure_semicolon(s) for s in statements) + "\n:quit\n"
    with tempfile.TemporaryDirectory() as tmp:
        cmd = shell_command(binary, database, readonly=readonly, history_dir=tmp)
        return subprocess.run(cmd, input=batch, capture_output=True, text=True, timeout=timeout)


def run_shell_and_kill_after_sentinel(binary: Path, database: Path, statements: list[str],
                                      sentinel_query: str, timeout: int = 120) -> None:
    """Commit `statements`, then SIGKILL the writer so nothing checkpoints.

    Data statements print no output; the sentinel query emits one jsonlines
    row when every preceding statement has committed. Killing at that moment
    is deterministic (no sleeps). The un-checkpointed commit stays in
    <database>.wal.
    """
    with tempfile.TemporaryDirectory() as tmp:
        cmd = shell_command(binary, database, readonly=False, history_dir=tmp)
        proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                stderr=subprocess.PIPE, text=True)
        try:
            batch = "\n".join(ensure_semicolon(s) for s in statements) + "\n" + ensure_semicolon(sentinel_query) + "\n"
            # The native shell reads piped stdin in 4096-byte chunks and would
            # wait for more input before executing anything. Pad the batch past
            # one chunk so every statement executes while the shell keeps
            # waiting for the next chunk: stdin never closes, so the shell
            # cannot exit and checkpoint before we kill it.
            pad = "\n" * max(0, 4200 - len(batch))
            proc.stdin.write(batch + pad)
            proc.stdin.flush()
            deadline = time.time() + timeout
            while time.time() < deadline:
                line = proc.stdout.readline()
                if not line:
                    break
                upper = line.strip().upper()
                if upper.startswith("{") and "COUNT" in upper:
                    # Sentinel row observed: every prior statement is committed
                    # to the WAL. Kill now, before the shell can checkpoint.
                    proc.send_signal(signal.SIGKILL)
                    proc.wait(timeout=30)
                    return
            raise SystemExit("error: sentinel row never appeared; WAL fixture not produced")
        finally:
            if proc.poll() is None:
                proc.kill()
                proc.wait(timeout=30)


def require_success(result: subprocess.CompletedProcess, what: str) -> None:
    out = result.stdout or ""
    failed = (
        result.returncode != 0
        or "Error:" in out
        or bool((result.stderr or "").strip())
    )
    if failed:
        raise SystemExit(
            f"error while {what}: exit={result.returncode}\nstdout={out}\nstderr={result.stderr}"
        )


def fixture_checksums(names: list[str]) -> dict[str, str]:
    """Checksum every explicitly declared fixture artifact."""
    checksums = {}
    for name in names:
        path = DATA_DIR / name
        if not path.is_file():
            raise SystemExit(f"error: declared fixture artifact is missing: {path}")
        checksums[name] = hashlib.sha256(path.read_bytes()).hexdigest()
    return checksums


SENTINEL_QUERY = "MATCH (n:Person) RETURN count(n)"


def generate_one(binary: Path, name: str, *, wal: bool) -> None:
    target = DATA_DIR / name
    for stale in (target, DATA_DIR / (name + ".wal")):
        if stale.is_dir():
            shutil.rmtree(stale)
        elif stale.exists():
            stale.unlink()

    result = run_shell(binary, target, SETUP_STATEMENTS)
    require_success(result, f"creating {name}")
    if wal:
        # Reopen read-write, commit a second batch, then kill the writer so
        # the commit stays un-checkpointed in the WAL.
        run_shell_and_kill_after_sentinel(binary, target, WAL_APPEND_STATEMENTS, SENTINEL_QUERY)
        wal_file = DATA_DIR / (name + ".wal")
        if not wal_file.is_file() or wal_file.stat().st_size == 0:
            raise SystemExit(f"error: WAL fixture was not produced at {wal_file}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--binary", required=True, help="lbug shell binary (release or built)")
    parser.add_argument(
        "--binary-metadata",
        required=True,
        help="metadata.json emitted by build_native.py",
    )
    parser.add_argument(
        "--check-determinism",
        action="store_true",
        help="generate twice into temp dirs first and record whether bytes matched",
    )
    args = parser.parse_args()
    binary = Path(args.binary).resolve()
    binary_metadata = json.loads(Path(args.binary_metadata).read_text())
    if Path(binary_metadata["binary"]).resolve() != binary:
        raise SystemExit("error: binary metadata does not describe the requested binary")
    if binary_metadata.get("native-tag") != "v0.21.1":
        raise SystemExit("error: native binary metadata is not pinned to v0.21.1")

    DATA_DIR.mkdir(parents=True, exist_ok=True)

    deterministic = None
    semantic_deterministic = None
    determinism_note = None
    if args.check_determinism:
        with tempfile.TemporaryDirectory() as tmp:
            runs = []
            oracle_outputs = []
            for i in range(2):
                run_file = Path(tmp) / f"run{i}" / "small_db"
                run_file.parent.mkdir(parents=True, exist_ok=True)
                result = run_shell(binary, run_file, SETUP_STATEMENTS)
                require_success(result, f"determinism probe {i}")
                runs.append(run_file.read_bytes())
                oracle = run_shell(binary, run_file, [SENTINEL_QUERY], readonly=True)
                require_success(oracle, f"determinism oracle probe {i}")
                oracle_outputs.append(oracle.stdout)
        semantic_deterministic = oracle_outputs[0] == oracle_outputs[1]
        if not semantic_deterministic:
            raise SystemExit("error: repeated fixture generations produced different oracle results")
        a, b = runs
        diffs = [i for i in range(min(len(a), len(b))) if a[i] != b[i]]
        deterministic = not diffs and len(a) == len(b)
        if diffs:
            determinism_note = (
                f"{len(diffs)} bytes differ because v0.21.1 creates a random database UUID "
                "and checksums derived from it. Raw committed artifacts are checksum-pinned; "
                "the generator statements and oracle results are the reproducible contract."
            )

    generate_one(binary, "small_db", wal=False)
    generate_one(binary, "small_db_wal", wal=True)

    version = subprocess.run([str(binary), "-v"], capture_output=True, text=True, timeout=30).stdout.strip()
    manifest = {
        "schema": "ladybug4j.native-fixtures/1",
        "generator": "benchmark/harness/fixtures/generate_fixtures.py",
        "binary-version-output": version,
        "native-tag": "v0.21.1",
        "binary": {
            "source": binary_metadata["source"],
            "sha256": hashlib.sha256(binary.read_bytes()).hexdigest(),
            "asset-url": binary_metadata.get("asset-url"),
            "asset-sha256": binary_metadata.get("asset-sha256"),
            "compiler": binary_metadata.get("compiler", "unknown"),
            "binary-abi": binary_metadata.get("binary-abi", "unknown"),
            "cmake": binary_metadata.get("cmake"),
        },
        "platform": {
            "system": platform.system(),
            "machine": platform.machine(),
            "abi": f"LP{struct.calcsize('P') * 8}",
            "byte-order": sys.byteorder,
            "ladybug-page-size": 4096,
            "ladybug-vector-capacity": 2048,
            "storage-version": 47,
        },
        "semantic-deterministic": semantic_deterministic,
        "byte-deterministic": deterministic,
        "determinism-note": determinism_note,
        "fixtures": {
            "small_db": {
                "files": {p: h for p, h in fixture_checksums(["small_db"]).items()},
                "has-wal": False,
                "generator-statements": SETUP_STATEMENTS,
            },
            "small_db_wal": {
                "files": fixture_checksums(["small_db_wal", "small_db_wal.wal"]),
                "has-wal": True,
                "generator-statements": WAL_APPEND_STATEMENTS,
            },
        },
    }
    (DATA_DIR / "manifest.json").write_text(json.dumps(manifest, indent=2) + "\n")
    print(
        json.dumps(
            {
                "generated": ["small_db", "small_db_wal"],
                "semantic-deterministic": semantic_deterministic,
                "byte-deterministic": deterministic,
            },
            indent=2,
        )
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
