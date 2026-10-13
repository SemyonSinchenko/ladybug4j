#!/usr/bin/env python3
"""Generate the version-47 WAL fixture corpus, manifest, and format ledger.

Stdlib-only. Every oracle-produced fixture is captured from the released
Ladybug v0.21.1 CLI (identity-verified, killed with SIGKILL to preserve the
active WAL); every other fixture is a deterministic byte edit or construction
validated by the embedded frame walker. The WAL checksum port is byte-verified
against oracle output before any fixture is accepted.

Usage:
    python3 tools/generate-wal-fixtures.py           # (re)generate corpus + manifest + ledger
    python3 tools/generate-wal-fixtures.py --check   # verify oracle identity, hashes, coverage
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import pty
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ORACLE_DIR = REPO / ".build-cache/oracle-v0.21.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
ORACLE_BINARY = ORACLE_DIR / "cli/lbug"
FIXTURE_ROOT = REPO / "fixtures/native-v47"
WAL_ROOT = FIXTURE_ROOT / "wal"
MANIFEST = WAL_ROOT / "wal-manifest.json"
LEDGER = WAL_ROOT / "wal-ledger.json"
FORMAT_MANIFEST = FIXTURE_ROOT / "manifest.json"

DB_SMALL = FIXTURE_ROOT / "databases/fixture-db"
DB_MULTI = FIXTURE_ROOT / "databases/fixture-db-multi"

SESSION_OPEN_WAIT = 6.0
SESSION_STATEMENT_WAIT = 3.0
SESSION_TAIL_WAIT = 3.0
ORACLE_TIMEOUT = 120.0
CAPTURE_ATTEMPTS = 3

# --- pinned source symbols cited by the ledger (tag v0.21.1) ----------------
PINNED_COMMIT = "17a70e51c31b50d30231da32154d9ff4bef0d95f"
GENERATED_AT = "2026-10-13"


def sha256(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def die(message: str) -> None:
    print(f"error: {message}", file=sys.stderr)
    sys.exit(1)


def check_oracle() -> dict:
    """Load and verify the recorded oracle identity; never trust an unpinned binary."""
    if not IDENTITY.is_file():
        die(f"missing oracle identity record: {IDENTITY}")
    identity = json.loads(IDENTITY.read_text())
    target = identity["target"]
    if target["tag"] != "v0.21.1" or target["expectedStorageVersion"] != 47:
        die(f"oracle identity names an unexpected target: {target}")
    tarball = ORACLE_DIR / Path(identity["assetUrl"]).name
    if not tarball.is_file():
        die(f"recorded release asset not present: {tarball}")
    actual = sha256(tarball)
    if actual != identity["assetSha256"]:
        die(f"release asset hash mismatch: {tarball} is {actual}, recorded "
            f"{identity['assetSha256']}")
    if not ORACLE_BINARY.is_file():
        die(f"oracle binary missing: {ORACLE_BINARY}")
    reported = subprocess.run(
        [str(ORACLE_BINARY), "--version"], capture_output=True, text=True, timeout=60
    )
    reported = (reported.stdout + reported.stderr).strip().splitlines()[0]
    if reported != identity["reportedVersion"]:
        die(f"oracle binary reports {reported!r}, recorded {identity['reportedVersion']!r}")
    if not DB_SMALL.is_file() or not DB_MULTI.is_file():
        die("paired database fixtures are missing; run tools/generate-format-fixtures.py first")
    for db in (DB_SMALL, DB_MULTI):
        recorded = {entry["sha256"] for entry in
                    identity["databases"][db.name]["files"]}
        if sha256(db) not in recorded:
            die(f"paired database hash mismatch: {db}")
    return identity


# --- native checksum port (src/common/checksum.cpp at v0.21.1) --------------

MASK = 0xFFFFFFFFFFFFFFFF


def checksum(data: bytes) -> int:
    M = 0xc6a4a7935bd1e995
    result = 5381
    n = len(data) // 8
    for i in range(n):
        word = int.from_bytes(data[i * 8:(i + 1) * 8], "little")
        result ^= (word * 0xbf58476d1ce4e5b9) & MASK
    rem = data[n * 8:]
    if rem:
        h = (0xE17A1465 ^ (len(rem) * M)) & MASK
        for i, b in enumerate(rem):
            h ^= b << (8 * i)
        h = (h * M) & MASK
        h ^= h >> 47
        h = (h * M) & MASK
        h ^= h >> 47
        result ^= h
    return result & MASK


# --- little-endian encoders --------------------------------------------------

def u8(v): return struct.pack("<B", v)
def u32(v): return struct.pack("<I", v)
def u64(v): return struct.pack("<Q", v)
def i64(v): return struct.pack("<q", v)


def string(s: str) -> bytes:
    raw = s.encode("utf-8")
    return u64(len(raw)) + raw


LT_STRING = bytes([50, 20, 0])   # LogicalTypeID::STRING, PhysicalTypeID::STRING, category 0
LT_INT64 = bytes([23, 2, 0])     # LogicalTypeID::INT64, PhysicalTypeID::INT64, category 0


def value_string(s: str) -> bytes:
    # Value::serialize: LogicalType + isNull + uint32 childrenSize + strVal (u64 len + bytes)
    return LT_STRING + u8(0) + u32(0) + string(s)


def value_int64(v: int) -> bytes:
    return LT_INT64 + u8(0) + u32(0) + i64(v)


def vector_string(values: list[str]) -> bytes:
    # ValueVector::serialize: LogicalType + u64 selSize + isNull flags + values
    out = LT_STRING + u64(len(values)) + bytes([0] * len(values))
    return out + b"".join(value_string(v) for v in values)


def vector_int64(values: list[int]) -> bytes:
    out = LT_INT64 + u64(len(values)) + bytes([0] * len(values))
    return out + b"".join(value_int64(v) for v in values)


# --- record framing (src/storage/wal/local_wal.cpp addNewWALRecordNoLock) ----

RECORD_TYPES = {
    "BEGIN_TRANSACTION": 1, "COMMIT": 2, "COPY_TABLE": 13, "CREATE_CATALOG_ENTRY": 14,
    "CREATE_INDEX": 15, "DROP_CATALOG_ENTRY": 16, "ALTER_TABLE_ENTRY": 17,
    "UPDATE_SEQUENCE": 18, "TABLE_INSERTION": 30, "NODE_DELETION": 31,
    "NODE_UPDATE": 32, "REL_DELETION": 33, "REL_DETACH_DELETE": 34, "REL_UPDATE": 35,
    "LOAD_EXTENSION": 100, "CHECKPOINT": 254,
}
TYPE_NAMES = {code: name for name, code in RECORD_TYPES.items()}


def body_begin() -> bytes:
    return u8(RECORD_TYPES["BEGIN_TRANSACTION"])


def body_commit() -> bytes:
    return u8(RECORD_TYPES["COMMIT"])


def body_checkpoint() -> bytes:
    return u8(RECORD_TYPES["CHECKPOINT"])


def body_copy_table(table_id: int) -> bytes:
    return u8(RECORD_TYPES["COPY_TABLE"]) + u64(table_id)


def body_load_extension(path: str) -> bytes:
    return u8(RECORD_TYPES["LOAD_EXTENSION"]) + string(path)


def body_create_index() -> bytes:
    """CREATE_INDEX body accepted by pinned native replay; opaque to the W0 inspector."""
    catalog_entry = (
        u8(42)                      # CatalogEntryType::INDEX_ENTRY
        + string("w0idx")           # name
        + u64(1000)                 # oid
        + u8(0)                     # hasParent
        + string("ART")             # IndexCatalogEntry type
        + u64(0)                    # tableID
        + string("w0idx")           # indexName
        + u64(1) + u32(1)           # propertyIDs: count + entry
        + u64(0)                    # auxBufferSize (not-loaded path)
    )
    index_info = (
        string("w0idx")             # name
        + string("ART")             # indexType
        + u64(0)                    # tableID
        + u64(1) + u32(1)           # columnIDs: count + entry
        + u64(1) + u8(2)            # keyDataTypes: count + PhysicalTypeID::INT64
        + u8(0)                     # isPrimary
        + u8(1)                     # isBuiltin
    )
    tree_bytes = u64(0)
    return u8(RECORD_TYPES["CREATE_INDEX"]) + catalog_entry + index_info + tree_bytes


def body_table_insertion(table_id: int, table_type: int, name: str, age: int) -> bytes:
    vectors = vector_string([name]) + vector_int64([age])
    return (u8(RECORD_TYPES["TABLE_INSERTION"]) + u64(table_id) + u8(table_type)
            + u64(1) + u32(2) + vectors)


def frame(body: bytes) -> bytes:
    """One record frame: u64 length prefix + body + trailing checksum word."""
    content = u64(len(body)) + body
    return content + u64(checksum(content))


def frames(records: list[bytes]) -> bytes:
    return b"".join(frame(body) for body in records)


def header_object(database_id: bytes, enable_checksums: bool) -> bytes:
    content = database_id + u8(1 if enable_checksums else 0)
    return content + u64(checksum(content)) if enable_checksums else content


def insert_transaction(table_id: int, name: str, age: int) -> bytes:
    return frames([body_begin(), body_table_insertion(table_id, 1, name, age), body_commit()])

# --- frame walker (mirrors wal_replayer.cpp dryReplay at W0 depth) -----------

DIAGNOSTICS = {
    "TRUNCATED_HEADER", "TRUNCATED_FRAME", "TRUNCATED_CHECKSUM", "CHECKSUM_MISMATCH",
    "UNKNOWN_RECORD_TYPE", "IMPOSSIBLE_RECORD_LENGTH", "MALFORMED_PAYLOAD",
    "CHECKPOINT_NOT_FINAL",
}


def decode_table_insertion_payload(body: bytes) -> str:
    """Decode a TABLE_INSERTION body far enough to catch malformed payloads.

    Fully decodes STRING/INT64 vectors; other physical types stay opaque but
    still bound-check the declared vector count (the MALFORMED_PAYLOAD
    condition: declared counts that cannot fit the payload).
    """
    pos = 1

    def need(n: int) -> None:
        if pos + n > len(body):
            raise ValueError(f"payload field needs {n} bytes at {pos} of {len(body)}")

    need(8 + 1 + 8 + 4)
    table_id = int.from_bytes(body[pos:pos + 8], "little"); pos += 8
    table_type = body[pos]; pos += 1
    num_rows = int.from_bytes(body[pos:pos + 8], "little"); pos += 8
    num_vectors = int.from_bytes(body[pos:pos + 4], "little"); pos += 4
    summary = (f"tableID={table_id} tableType={table_type} numRows={num_rows} "
               f"numVectors={num_vectors}")
    remaining = len(body) - pos
    # Every vector costs at least LogicalType (3) + numValues (8); one value
    # adds isNull (1) + value header (8) + payload (8).
    if num_vectors * 11 > remaining + 11:
        raise ValueError(f"declared numVectors={num_vectors} cannot fit {remaining} bytes")
    for index in range(num_vectors):
        if pos + 3 > len(body):
            raise ValueError(f"vector {index}: logical type leaves the payload")
        physical = body[pos + 1]
        pos += 3
        if physical not in (20, 2):
            return summary  # opaque vector tail; framing already validated
        if pos + 8 > len(body):
            raise ValueError(f"vector {index}: numValues leaves the payload")
        num_values = int.from_bytes(body[pos:pos + 8], "little"); pos += 8
        if pos + num_values > len(body):
            raise ValueError(f"vector {index}: isNull flags leave the payload")
        pos += num_values
        for _ in range(num_values):
            if pos + 8 + 8 > len(body):
                raise ValueError(f"vector {index}: value leaves the payload")
            pos += 8  # value LogicalType (3) + isNull (1) + uint32 childrenSize (4)
            if physical == 20:
                length = int.from_bytes(body[pos:pos + 8], "little"); pos += 8
                if pos + length > len(body):
                    raise ValueError(f"vector {index}: string bytes leave the payload")
                pos += length
            else:
                pos += 8
    if pos != len(body):
        raise ValueError(f"payload has {len(body) - pos} trailing bytes")
    return summary


def inspect_wal(data: bytes) -> dict:
    """Walk WAL objects and classify the tail, mirroring the native dry replay."""
    out = {
        "header": None, "records": [], "lastCommitEndOffset": 0,
        "suffixClass": "CLEAN", "firstAffectedOffset": None, "availableExtent": 0,
        "checkpoint": "NONE", "diagnostics": [],
    }
    if len(data) == 0:
        # The native open path treats an empty WAL as absent: nothing to replay, no failure.
        return out
    if len(data) < 17:
        out["suffixClass"] = "TORN"
        out["diagnostics"] = ["TRUNCATED_HEADER"]
        out["firstAffectedOffset"] = 0
        out["availableExtent"] = len(data)
        return out
    enable_checksums = data[16] != 0
    out["header"] = {"databaseId": data[0:16].hex(), "checksumsEnabled": enable_checksums}
    if len(data) < 25:
        out["suffixClass"] = "TORN"
        out["diagnostics"] = ["TRUNCATED_HEADER"]
        out["firstAffectedOffset"] = 0
        out["availableExtent"] = len(data)
        return out
    if enable_checksums and int.from_bytes(data[17:25], "little") != checksum(data[0:17]):
        out["suffixClass"] = "CORRUPT"
        out["diagnostics"] = ["CHECKSUM_MISMATCH"]
        out["firstAffectedOffset"] = 0
        out["availableExtent"] = len(data)
        return out
    # Checksum-disabled files have no header checksum word: records start at 17.
    pos = 25 if enable_checksums else 17
    while pos < len(data):
        start = pos
        if len(data) - pos < 8:
            out["suffixClass"] = "TORN"
            out["diagnostics"] = ["TRUNCATED_FRAME"]
            out["firstAffectedOffset"] = start
            out["availableExtent"] = len(data) - start
            return out
        payload_len = int.from_bytes(data[pos:pos + 8], "little")
        body_start = pos + 8
        if payload_len >= 1 << 63:
            out["suffixClass"] = "CORRUPT"
            out["diagnostics"] = ["IMPOSSIBLE_RECORD_LENGTH"]
            out["firstAffectedOffset"] = start
            out["availableExtent"] = len(data) - start
            return out
        if len(data) - body_start < payload_len:
            out["suffixClass"] = "TORN"
            out["diagnostics"] = ["TRUNCATED_FRAME"]
            out["firstAffectedOffset"] = start
            out["availableExtent"] = len(data) - start
            return out
        body = data[body_start:body_start + payload_len]
        after_body = body_start + payload_len
        checksum_valid = True
        end = after_body
        if enable_checksums:
            if len(data) - after_body < 8:
                out["suffixClass"] = "TORN"
                out["diagnostics"] = ["TRUNCATED_CHECKSUM"]
                out["firstAffectedOffset"] = start
                out["availableExtent"] = len(data) - start
                return out
            stored = int.from_bytes(data[after_body:after_body + 8], "little")
            checksum_valid = stored == checksum(data[pos:after_body])
            end = after_body + 8
        type_code = body[0] if body else -1
        record = {
            "startOffset": start, "endOffset": end, "framedLength": end - start,
            "payloadStart": body_start, "payloadEnd": after_body,
            "type": TYPE_NAMES.get(type_code, f"UNKNOWN({type_code})"),
            "typeCode": type_code, "checksumValid": checksum_valid,
        }
        out["records"].append(record)
        if not checksum_valid:
            out["suffixClass"] = "CORRUPT"
            out["diagnostics"] = ["CHECKSUM_MISMATCH"]
            out["firstAffectedOffset"] = start
            out["availableExtent"] = len(data) - start
            return out
        if type_code not in TYPE_NAMES:
            out["suffixClass"] = "CORRUPT"
            out["diagnostics"] = ["UNKNOWN_RECORD_TYPE"]
            out["firstAffectedOffset"] = start
            out["availableExtent"] = len(data) - start
            return out
        if type_code == RECORD_TYPES["TABLE_INSERTION"]:
            try:
                decode_table_insertion_payload(body)
            except ValueError:
                out["suffixClass"] = "CORRUPT"
                out["diagnostics"] = ["MALFORMED_PAYLOAD"]
                out["firstAffectedOffset"] = start
                out["availableExtent"] = len(data) - start
                return out
        if type_code == RECORD_TYPES["COMMIT"]:
            out["lastCommitEndOffset"] = end
        if type_code == RECORD_TYPES["CHECKPOINT"]:
            if end != len(data):
                out["suffixClass"] = "CORRUPT"
                out["diagnostics"] = ["CHECKPOINT_NOT_FINAL"]
                out["checkpoint"] = "NON_FINAL"
                out["firstAffectedOffset"] = start
                out["availableExtent"] = len(data) - start
            else:
                out["checkpoint"] = "FINAL"
            return out
        pos = end
    if out["lastCommitEndOffset"] not in (0, len(data)):
        out["suffixClass"] = "UNCOMMITTED"
        out["firstAffectedOffset"] = out["lastCommitEndOffset"]
        out["availableExtent"] = len(data) - out["lastCommitEndOffset"]
    return out

# --- oracle session capture --------------------------------------------------

CURSOR_QUERY = "\x1b[6n"     # DDL result boxes end with this cursor-position query
CURSOR_REPLY = "\x1b[1;1R"   # terminal reply; the query reader consumes it from stdin

MULTI_STATEMENTS = [
    "CREATE (:Person {name: 'P12', age: 32});",
    "MATCH (p:Person {name: 'P00'}) SET p.age = 99;",
    "CREATE NODE TABLE Tag(name STRING, PRIMARY KEY(name));",
    "CREATE REL TABLE Likes(FROM Person TO Person, score INT64);",
    "MATCH (a:Person {name:'P01'}), (b:Person {name:'P02'}) CREATE (a)-[:Likes {score: 7}]->(b);",
    "MATCH (a:Person {name:'P01'})-[l:Likes]->(b:Person {name:'P02'}) SET l.score = 9;",
    "CREATE SEQUENCE seq1;",
    "RETURN nextval('seq1');",
    "MATCH (p:Person {name: 'P05'}) DETACH DELETE p;",
    "MATCH (a:Person {name:'P06'})-[k:Knows]->(:Person {name:'P07'}) DELETE k;",
    "ALTER TABLE Tag ADD color STRING;",
    "DROP TABLE Tag;",
]


class OracleSession:
    """Drive the interactive shell with stdin=PIPE and a pty for stdout/stderr.

    DDL result boxes emit a ESC[6n cursor-position query whose reader swallows
    stdin bytes up to the first 'R'; every detected query is answered on the
    shell's stdin before the next statement is written. SIGKILL at the end
    preserves the active WAL (a clean exit would checkpoint it away).
    """

    def __init__(self, workdir: Path, name: str, db_bytes: bytes, statements: list[str]):
        self.dir = workdir / name
        self.dir.mkdir(parents=True)
        (self.dir / "hist").mkdir()
        self.db_path = self.dir / name
        self.wal_path = Path(f"{self.db_path}.wal")
        self.db_path.write_bytes(db_bytes)
        self.statements = statements

    def run(self) -> bytes:
        master, slave = pty.openpty()
        proc = None
        chunks: list[str] = []
        stop = threading.Event()

        def reader() -> None:
            while not stop.is_set():
                try:
                    data = os.read(master, 65536)
                except OSError:
                    break
                if not data:
                    break
                chunks.append(data.decode("utf-8", "replace"))

        reader_thread = threading.Thread(target=reader, daemon=True)
        try:
            proc = subprocess.Popen(
                [str(ORACLE_BINARY), str(self.db_path), "-p", str(self.dir / "hist")],
                stdin=subprocess.PIPE, stdout=slave, stderr=slave, text=True)
        finally:
            os.close(slave)
        reader_thread.start()
        try:
            time.sleep(SESSION_OPEN_WAIT)
            if proc.poll() is not None:
                raise RuntimeError(f"oracle exited during open: rc={proc.returncode}")
            answered = 0

            def answer_queries() -> None:
                nonlocal answered
                pending = "".join(chunks).count(CURSOR_QUERY) - answered
                for _ in range(max(0, pending)):
                    proc.stdin.write(CURSOR_REPLY)
                    proc.stdin.flush()
                    answered += 1
                    time.sleep(0.3)

            for statement in self.statements:
                answer_queries()
                proc.stdin.write(statement + "\n")
                proc.stdin.flush()
                time.sleep(SESSION_STATEMENT_WAIT)
                answer_queries()
            time.sleep(SESSION_TAIL_WAIT)
            answer_queries()
        finally:
            try:
                proc.kill()
                proc.wait(timeout=30)
            except Exception:
                pass
            stop.set()
            reader_thread.join(timeout=5)
            os.close(master)
        (self.dir / "shell-output.txt").write_text("".join(chunks))
        if not self.wal_path.is_file():
            raise RuntimeError("oracle session produced no active WAL")
        return self.wal_path.read_bytes()


def require_clean_frames(wal_bytes: bytes, *, paired_database: Path,
                         required_types: set[str] | None = None,
                         expected_types: list[str] | None = None) -> dict:
    """Validate a captured WAL before it may enter the corpus."""
    expected_id = paired_database.read_bytes()[28:44].hex()
    info = inspect_wal(wal_bytes)
    if info["header"] is None or info["header"]["databaseId"] != expected_id:
        die(f"captured WAL header does not match paired database {paired_database.name}")
    if not info["header"]["checksumsEnabled"]:
        die("captured WAL does not have checksums enabled")
    if info["suffixClass"] != "CLEAN":
        die(f"captured WAL tail is {info['suffixClass']}, expected CLEAN")
    if info["lastCommitEndOffset"] != len(wal_bytes):
        die("captured WAL does not end at the last COMMIT")
    types = [record["type"] for record in info["records"]]
    if expected_types is not None and types != expected_types:
        die(f"captured WAL record sequence {types} != expected {expected_types}")
    if required_types is not None and not required_types <= set(types):
        die(f"captured WAL misses required record types: {required_types - set(types)}")
    if info["checkpoint"] != "NONE":
        die("captured WAL must not contain a CHECKPOINT record")
    return info


def capture_parent(workdir: Path, name: str, db_bytes: bytes, statements: list[str],
                   **validation) -> tuple[bytes, dict]:
    """Capture an oracle WAL with up to CAPTURE_ATTEMPTS tries."""
    last_error = None
    for attempt in range(1, CAPTURE_ATTEMPTS + 1):
        session = OracleSession(workdir / "captures", f"{name}-try{attempt}", db_bytes, statements)
        try:
            wal_bytes = session.run()
            info = require_clean_frames(wal_bytes, **validation)
            return wal_bytes, info
        except (RuntimeError, AssertionError) as error:
            last_error = error
            print(f"  capture attempt {attempt}/{CAPTURE_ATTEMPTS} for {name} failed: {error}")
    die(f"could not capture a valid WAL for {name}: {last_error}")

# --- native verification -----------------------------------------------------

READ_ONLY_REFUSAL_MESSAGE = ("Cannot open database in read-only mode while checkpoint is "
                             "in progress")


def run_oracle(workdir: Path, name: str, db_bytes: bytes, statements: list[str],
               *, wal: bytes | None = None, wal_suffix: str = ".wal",
               extra_args: list[str] | None = None,
               settle: float = 4.0) -> str:
    """Run one bounded oracle session on a scratch copy; return captured output."""
    sdir = workdir / name
    if sdir.exists():
        shutil.rmtree(sdir)
    sdir.mkdir(parents=True)
    (sdir / "hist").mkdir()
    db_path = sdir / name
    db_path.write_bytes(db_bytes)
    if wal is not None:
        Path(f"{db_path}{wal_suffix}").write_bytes(wal)
    master, slave = pty.openpty()
    proc = None
    chunks: list[str] = []
    stop = threading.Event()

    def reader() -> None:
        while not stop.is_set():
            try:
                data = os.read(master, 65536)
            except OSError:
                break
            if not data:
                break
            chunks.append(data.decode("utf-8", "replace"))

    reader_thread = threading.Thread(target=reader, daemon=True)
    try:
        proc = subprocess.Popen(
            [str(ORACLE_BINARY), str(db_path), *(extra_args or []),
             "-p", str(sdir / "hist")],
            stdin=subprocess.PIPE, stdout=slave, stderr=slave, text=True)
    finally:
        os.close(slave)
    reader_thread.start()
    deadline = time.monotonic() + ORACLE_TIMEOUT
    try:
        time.sleep(SESSION_OPEN_WAIT)
        answered = 0

        def answer_queries() -> None:
            nonlocal answered
            pending = "".join(chunks).count(CURSOR_QUERY) - answered
            for _ in range(max(0, pending)):
                proc.stdin.write(CURSOR_REPLY)
                proc.stdin.flush()
                answered += 1
                time.sleep(0.3)

        for statement in statements:
            if proc.poll() is not None or time.monotonic() > deadline:
                break
            answer_queries()
            proc.stdin.write(statement + "\n")
            proc.stdin.flush()
            time.sleep(settle)
            answer_queries()
        time.sleep(1.0)
        answer_queries()
    finally:
        try:
            if proc.poll() is None:
                proc.kill()
            proc.wait(timeout=30)
        except Exception:
            pass
        stop.set()
        reader_thread.join(timeout=5)
        os.close(master)
    return "".join(chunks)


def verify_replay(workdir: Path, name: str, db_bytes: bytes, wal: bytes,
                  query: str, expect_visible: list[str],
                  expect_absent: list[str] = ()) -> dict:
    """Replay a WAL through the oracle and check which crafted rows appear."""
    text = run_oracle(workdir / "verify", name, db_bytes, [query], wal=wal)
    visible = [value for value in expect_visible if value in text]
    absent = [value for value in expect_absent if value in text]
    clean = "Error" not in text and "error" not in text.lower()
    if visible != list(expect_visible) or absent or not clean:
        die(f"oracle replay verification failed for {name}: "
            f"visible={visible} unexpected={absent} clean={clean}\n{text[-2000:]}")
    return {
        "method": "oracle-replay",
        "command": f"lbug <scratch>/{name} -p <scratch>/{name}/hist  # stdin: {query!r} then :quit",
        "outcome": f"replay clean; {', '.join(expect_visible)} visible in query result",
    }


def verify_read_only_refusal(workdir: Path, name: str, db_bytes: bytes, wal: bytes) -> dict:
    """A frozen WAL must make a read-only open refuse deterministically."""
    text = run_oracle(workdir / "verify", name, db_bytes, [], wal=wal,
                      wal_suffix=".wal.checkpoint", extra_args=["-r"])
    if READ_ONLY_REFUSAL_MESSAGE not in text:
        die(f"read-only refusal not produced for {name}; captured:\n{text[-2000:]}")
    return {
        "method": "oracle-read-only-refusal",
        "command": f"lbug -r <scratch>/{name}   # with {name}.wal.checkpoint present",
        "outcome": f"open refused: {READ_ONLY_REFUSAL_MESSAGE!r} (native "
                   "throwIfReadOnlyCheckpointState)",
    }


def verify_recorded_boundary(workdir: Path, name: str, db_bytes: bytes, wal: bytes,
                             expect_fragment: str) -> dict:
    """Record a deterministic native failure during WAL replay."""
    text = run_oracle(workdir / "verify", name, db_bytes, [], wal=wal)
    if expect_fragment not in text:
        die(f"expected native diagnostic fragment {expect_fragment!r} not produced for "
            f"{name}; captured:\n{text[-2000:]}")
    diagnostic = [line for line in text.splitlines() if expect_fragment in line][0]
    return {
        "method": "recorded-boundary",
        "command": f"lbug <scratch>/{name} -p <scratch>/{name}/hist   # replay fails at open",
        "outcome": f"recorded native recovery boundary: {diagnostic.strip()!r}",
    }

# --- corpus construction -----------------------------------------------------

CHECKSUM_REPLAY_QUERY = "MATCH (p:Person) RETURN p.name ORDER BY p.name;"
NODE_UPDATE_QUERY = "MATCH (p:Person) RETURN p.name, p.age ORDER BY p.name;"
LOAD_EXTENSION_BOUNDARY_FRAGMENT = "Failed to load library: lbug4j_w0_probe.so"


def frame_parse_entry(outcome: str) -> dict:
    return {
        "method": "frame-parse",
        "command": "python3 tools/generate-wal-fixtures.py --check",
        "outcome": outcome,
    }


def strip_checksum_words(data: bytes) -> bytes:
    """Remove every stored checksum word and disable the header flag.

    Mirrors the writer path without the ChecksumWriter wrapper
    (wal_replayer.cpp initDeserializer: BufferedFileReader instead of
    ChecksumReader); the recorded checksum words are dropped, never reused.
    """
    info = inspect_wal(data)
    if info["header"] is None or not info["header"]["checksumsEnabled"]:
        die("strip_checksum_words expects a checksum-enabled parent")
    out = bytearray(data[0:17])
    out[16] = 0
    for record in info["records"]:
        out += data[record["startOffset"]:record["payloadEnd"]]
    return bytes(out)


def flip_checksum_byte(data: bytes, offset: int) -> bytes:
    broken = bytearray(data)
    broken[offset] ^= 0x01
    return bytes(broken)


def recompute_frame_checksum(data: bytes, frame_start: int, frame_end: int) -> bytes:
    """Rewrite a frame's stored checksum word after an in-place body edit."""
    payload_end = frame_end - 8
    out = bytearray(data)
    out[frame_start:frame_end] = data[frame_start:payload_end] + u64(
        checksum(data[frame_start:payload_end]))
    return bytes(out)


def remainder_name(r: int) -> tuple[str, int]:
    """Unique crafted row name whose frame content length is congruent to r mod 8.

    Frame content = 8-byte length prefix + body; body = 22 fixed + STRING
    vector (28 + name length: 3+8+1 + value 3+1+4+8) + INT64 vector (28) =
    78 + name length, so the content length = 86 + name length and 86 % 8 ==
    6; a 2-byte 'R<r>' base plus k = r 'x' padding gives (8 + body) % 8 == r.
    """
    base = f"R{r}"
    return base + "x" * r, r


def verify_remainder_layout(r: int, name: str) -> None:
    body = body_table_insertion(0, 1, name, 90 + r)
    if (8 + len(body)) % 8 != r:
        die(f"remainder-{r}: crafted frame content length % 8 != {r}")


def derive_all(parent_bytes: dict, parent_info: dict) -> dict:
    """Pure derivations: every non-oracle fixture is a function of the parents only."""
    derived: dict[str, dict] = {}

    def add(rel: str, data: bytes, *, origin: str, parent: str | None = None,
            derivation: str | None = None, checksum_mode: str = "enabled",
            paired: str | None = None) -> None:
        derived[rel] = {
            "bytes": data, "origin": origin, "parent": parent,
            "derivation": derivation, "checksumMode": checksum_mode,
            "pairedDatabase": paired,
        }

    insert = parent_bytes["insert-single-tx"]
    mixed = parent_bytes["multi-tx-mixed"]
    insert_records = parent_info["insert-single-tx"]["records"]
    mixed_records = parent_info["multi-tx-mixed"]["records"]
    insertion = next(record for record in insert_records if record["type"] == "TABLE_INSERTION")
    commit_frame = insert_records[-1]

    derived["enabled/insert-single-tx.wal"] = {
        "bytes": insert, "origin": "oracle-session", "parent": None,
        "derivation": None, "checksumMode": "enabled",
        "pairedDatabase": "../databases/fixture-db",
    }
    derived["enabled/multi-tx-mixed.wal"] = {
        "bytes": mixed, "origin": "oracle-session", "parent": None,
        "derivation": None, "checksumMode": "enabled",
        "pairedDatabase": "../databases/fixture-db-multi",
    }
    derived["enabled/node-update.wal"] = {
        "bytes": parent_bytes["node-update"], "origin": "oracle-session", "parent": None,
        "derivation": None, "checksumMode": "enabled",
        "pairedDatabase": "../databases/fixture-db-multi",
    }
    derived["enabled/update-sequence.wal"] = {
        "bytes": parent_bytes["update-sequence"], "origin": "oracle-session", "parent": None,
        "derivation": None, "checksumMode": "enabled",
        "pairedDatabase": "../databases/fixture-db-multi",
    }

    add("enabled/copy-table-appended.wal",
        insert + frames([body_begin(), body_copy_table(0), body_commit()]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="appended frames [BEGIN, COPY_TABLE(tableID=0), COMMIT] with port-computed "
                   "checksums (native replay of COPY_TABLE_RECORD is a no-op at v0.21.1)",
        paired="../databases/fixture-db")
    add("enabled/load-extension-appended.wal",
        insert + frames([body_begin(), body_load_extension("lbug4j_w0_probe.so"),
                         body_commit()]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="appended frames [BEGIN, LOAD_EXTENSION(path='lbug4j_w0_probe.so'), COMMIT] "
                   "with port-computed checksums",
        paired="../databases/fixture-db")
    add("enabled/create-index.wal",
        insert + frames([body_begin(), body_create_index(), body_commit()]),
        origin="constructed", parent="enabled/insert-single-tx.wal",
        derivation="appended [BEGIN, CREATE_INDEX_RECORD, COMMIT] per the pinned "
                   "CatalogEntry/IndexCatalogEntry/IndexInfo grammar; opaque to the W0 "
                   "inspector and accepted by pinned native replay",
        paired="../databases/fixture-db")

    for r in range(8):
        name, k = remainder_name(r)
        verify_remainder_layout(r, name)
        add(f"enabled/remainder-{r}.wal", insert + insert_transaction(0, name, 90 + r),
            origin="constructed", parent="enabled/insert-single-tx.wal",
            derivation=f"appended [BEGIN, TABLE_INSERTION(name='{name}', age={90 + r}), COMMIT]; "
                       f"name padded with {k} 'x' so the crafted frame's 8+body bytes are "
                       f"congruent to {r} mod 8",
            paired="../databases/fixture-db")

    last_commit = mixed_records[-1]
    if last_commit["type"] != "COMMIT":
        die("multi-tx-mixed must end with a COMMIT frame to derive uncommitted-tail")
    add("enabled/uncommitted-tail.wal", mixed[:last_commit["startOffset"]],
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation=f"truncated at offset {last_commit['startOffset']} to drop exactly the final "
                   f"COMMIT frame",
        paired="../databases/fixture-db-multi")

    add("enabled/torn-header-10.wal", insert[:10],
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="kept the first 10 bytes: cuts inside the 16-byte databaseID")
    add("enabled/torn-header-20.wal", insert[:20],
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="kept the first 20 bytes: the 17 content bytes are complete but only 3 of "
                   "the 8 header checksum-word bytes (offsets 17-24) are present")
    add("enabled/torn-frame.wal", insert[:insertion["payloadStart"] + 10],
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"truncated 10 bytes into the TABLE_INSERTION body (body starts at "
                   f"{insertion['payloadStart']})")
    add("enabled/torn-checksum.wal", insert[:commit_frame["endOffset"] - 4],
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="truncated 4 bytes into the final COMMIT frame's checksum word")
    add("enabled/corrupt-checksum.wal", flip_checksum_byte(insert, insertion["endOffset"] - 8),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"XOR 0x01 applied to the first byte of the TABLE_INSERTION stored checksum "
                   f"word at offset {insertion['endOffset'] - 8}")

    unknown_body = insert[:insertion["payloadStart"]] + bytes([99]) + \
        insert[insertion["payloadStart"] + 1:]
    add("enabled/unknown-type.wal",
        recompute_frame_checksum(unknown_body, insertion["startOffset"], insertion["endOffset"]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"TABLE_INSERTION type byte at offset {insertion['payloadStart']} replaced by "
                   f"99; frame checksum recomputed so the failure isolates to the unknown type")

    impossible_length = bytearray(insert)
    impossible_length[insertion["startOffset"]:insertion["startOffset"] + 8] = u64(1 << 63)
    add("enabled/impossible-length.wal",
        recompute_frame_checksum(bytes(impossible_length),
                                 insertion["startOffset"], insertion["endOffset"]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"TABLE_INSERTION u64 length prefix at offset {insertion['startOffset']} "
                   f"replaced by 2^63; frame checksum recomputed")

    malformed = bytearray(insert)
    num_vectors_offset = insertion["payloadStart"] + 1 + 8 + 1 + 8
    malformed[num_vectors_offset:num_vectors_offset + 4] = u32(0x00FFFFFF)
    add("enabled/malformed-payload.wal",
        recompute_frame_checksum(bytes(malformed),
                                 insertion["startOffset"], insertion["endOffset"]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"TABLE_INSERTION numVectors u32 at offset {num_vectors_offset} replaced by "
                   f"0x00FFFFFF; frame checksum recomputed so the failure isolates to the payload")

    add("enabled/checkpoint-nonfinal.wal",
        insert[:commit_frame["startOffset"]] + frame(body_checkpoint())
        + insert[commit_frame["startOffset"]:],
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"CHECKPOINT frame inserted at offset {commit_frame['startOffset']}, before "
                   f"the final COMMIT frame")

    add("enabled/frozen/checkpoint-final.wal.checkpoint", mixed + frame(body_checkpoint()),
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation="one CHECKPOINT frame appended after the final COMMIT frame; frozen-WAL name",
        paired="../databases/fixture-db-multi")
    add("enabled/frozen/interrupted-no-checkpoint.wal.checkpoint", mixed,
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation="multi-tx-mixed bytes verbatim under the frozen-WAL name (last frame COMMIT; "
                   "an interrupted checkpoint that never wrote its CHECKPOINT record)",
        paired="../databases/fixture-db-multi")

    nosum_insert = strip_checksum_words(insert)
    add("disabled/insert-single-tx-nosum.wal", nosum_insert,
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="all 4 stored checksum words removed (header + 3 record frames); header "
                   "checksums-enabled flag set to 0",
        checksum_mode="disabled", paired="../databases/fixture-db")
    nosum_mixed = strip_checksum_words(mixed)
    add("disabled/multi-tx-mixed-nosum.wal", nosum_mixed,
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation="all stored checksum words removed (header + 41 record frames); header "
                   "checksums-enabled flag set to 0",
        checksum_mode="disabled", paired="../databases/fixture-db-multi")

    for source, target, paired in [
        ("enabled/copy-table-appended.wal", "disabled/copy-table-nosum.wal",
         "../databases/fixture-db"),
        ("enabled/create-index.wal", "disabled/create-index-nosum.wal",
         "../databases/fixture-db"),
        ("enabled/load-extension-appended.wal", "disabled/load-extension-nosum.wal",
         "../databases/fixture-db"),
        ("enabled/frozen/checkpoint-final.wal.checkpoint",
         "disabled/checkpoint-final-nosum.wal.checkpoint",
         "../databases/fixture-db-multi"),
    ]:
        add(target, strip_checksum_words(derived[source]["bytes"]),
            origin="derived", parent=source,
            derivation="all stored checksum words removed and the header checksums-enabled "
                       "flag set to 0; preserves the parent's record payload bytes",
            checksum_mode="disabled", paired=paired)

    nosum_insertion = next(record for record in inspect_wal(nosum_mixed)["records"]
                           if record["type"] == "TABLE_INSERTION")
    add("disabled/torn-frame-nosum.wal", nosum_mixed[:nosum_insertion["payloadStart"] + 10],
        origin="derived", parent="disabled/multi-tx-mixed-nosum.wal",
        derivation=f"truncated 10 bytes into the TABLE_INSERTION body of the checksum-disabled "
                   f"multi-tx-mixed (body starts at {nosum_insertion['payloadStart']})",
        checksum_mode="disabled", paired="../databases/fixture-db-multi")

    derived["disabled/empty.wal"] = {
        "bytes": b"", "origin": "empty", "parent": None, "derivation": None,
        "checksumMode": "disabled", "pairedDatabase": None,
    }
    return derived


def build_corpus(workdir: Path) -> dict:
    """Capture parents, derive fixtures deterministically, verify natively."""
    small = DB_SMALL.read_bytes()
    multi = DB_MULTI.read_bytes()

    print("capturing oracle parent sessions ...", flush=True)
    parent_bytes = {}
    parent_info = {}
    specs = {
        "insert-single-tx": (small, DB_SMALL,
                             ["CREATE (:Person {name: 'Eve', age: 29});"],
                             {"expected_types": ["BEGIN_TRANSACTION", "TABLE_INSERTION",
                                                 "COMMIT"]}),
        "multi-tx-mixed": (multi, DB_MULTI, MULTI_STATEMENTS,
                           {"required_types": {
                               "BEGIN_TRANSACTION", "COMMIT", "TABLE_INSERTION",
                               "NODE_UPDATE", "CREATE_CATALOG_ENTRY", "DROP_CATALOG_ENTRY",
                               "ALTER_TABLE_ENTRY", "UPDATE_SEQUENCE", "NODE_DELETION",
                               "REL_DETACH_DELETE", "REL_DELETION", "REL_UPDATE"}}),
        "node-update": (multi, DB_MULTI,
                        ["MATCH (p:Person {name: 'P00'}) SET p.age = 99;"],
                        {"expected_types": ["BEGIN_TRANSACTION", "NODE_UPDATE", "COMMIT"]}),
        "update-sequence": (multi, DB_MULTI,
                            ["CREATE SEQUENCE seq1;", "RETURN nextval('seq1');"],
                            {"required_types": {"UPDATE_SEQUENCE"}}),
    }
    for name, (db_bytes, paired, statements, validation) in specs.items():
        wal_bytes, info = capture_parent(workdir, name, db_bytes, statements,
                                         paired_database=paired, **validation)
        parent_bytes[name] = wal_bytes
        parent_info[name] = info

    # The checksum port must agree with every oracle-written object.
    for name, wal_bytes in parent_bytes.items():
        for record in inspect_wal(wal_bytes)["records"]:
            if not record["checksumValid"]:
                die(f"checksum port disagrees with oracle output in {name}")

    print("deriving fixtures ...", flush=True)
    derived = derive_all(parent_bytes, parent_info)
    again = derive_all(parent_bytes, parent_info)
    for rel in derived:
        if derived[rel]["bytes"] != again[rel]["bytes"]:
            die(f"derivation of {rel} is not idempotent")

    print("running native verifications ...", flush=True)
    insert = parent_bytes["insert-single-tx"]
    mixed = parent_bytes["multi-tx-mixed"]
    native = {
        "enabled/insert-single-tx.wal": verify_replay(
            workdir, "verify-insert-single-tx", small, insert, CHECKSUM_REPLAY_QUERY,
            ["Alice", "Bob", "Carol", "Eve"]),
        "enabled/multi-tx-mixed.wal": verify_replay(
            workdir, "verify-multi-tx-mixed", multi, mixed, CHECKSUM_REPLAY_QUERY,
            [f"P{i:02d}" for i in range(13) if i != 5], expect_absent=["P05"]),
        "enabled/node-update.wal": verify_replay(
            workdir, "verify-node-update", multi, parent_bytes["node-update"],
            NODE_UPDATE_QUERY, ["99"]),
        "enabled/update-sequence.wal": verify_replay(
            workdir, "verify-update-sequence", multi, parent_bytes["update-sequence"],
            CHECKSUM_REPLAY_QUERY, [f"P{i:02d}" for i in range(12)]),
        "enabled/copy-table-appended.wal": verify_replay(
            workdir, "verify-copy-table-appended", small,
            derived["enabled/copy-table-appended.wal"]["bytes"], CHECKSUM_REPLAY_QUERY,
            ["Alice", "Bob", "Carol", "Eve"]),
        "enabled/load-extension-appended.wal": verify_recorded_boundary(
            workdir, "verify-load-extension-appended", small,
            derived["enabled/load-extension-appended.wal"]["bytes"],
            LOAD_EXTENSION_BOUNDARY_FRAGMENT),
        "enabled/create-index.wal": verify_replay(
            workdir, "verify-create-index", small,
            derived["enabled/create-index.wal"]["bytes"], CHECKSUM_REPLAY_QUERY,
            ["Alice", "Bob", "Carol", "Eve"]),
    }
    for r in range(8):
        native[f"enabled/remainder-{r}.wal"] = verify_replay(
            workdir, f"verify-remainder-{r}", small,
            derived[f"enabled/remainder-{r}.wal"]["bytes"], CHECKSUM_REPLAY_QUERY,
            [remainder_name(r)[0]])
    native["enabled/uncommitted-tail.wal"] = frame_parse_entry(
        "multi-tx-mixed with the trailing COMMIT frame removed; complete valid frames remain "
        "after the last COMMIT")
    native["enabled/torn-header-10.wal"] = frame_parse_entry(
        "fewer than 17 bytes present; the header object cannot be read")
    native["enabled/torn-header-20.wal"] = frame_parse_entry(
        "header content complete; header checksum word truncated")
    native["enabled/torn-frame.wal"] = frame_parse_entry(
        "TABLE_INSERTION body truncated mid-payload")
    native["enabled/torn-checksum.wal"] = frame_parse_entry(
        "final COMMIT frame body complete; its checksum word is truncated to 4 bytes")
    native["enabled/corrupt-checksum.wal"] = frame_parse_entry(
        "stored checksum word of the TABLE_INSERTION frame no longer matches the checksummed "
        "bytes")
    native["enabled/unknown-type.wal"] = frame_parse_entry(
        "frame-valid record whose type code is not in the v0.21.1 WALRecordType enum")
    native["enabled/impossible-length.wal"] = frame_parse_entry(
        "declared payload length 2^63 exceeds any possible frame")
    native["enabled/malformed-payload.wal"] = frame_parse_entry(
        "frame-valid TABLE_INSERTION whose declared vector count cannot fit the payload")
    native["enabled/checkpoint-nonfinal.wal"] = frame_parse_entry(
        "CHECKPOINT record is not the final complete record; the native dryReplay stops there "
        "and discards the rest")
    native["enabled/frozen/checkpoint-final.wal.checkpoint"] = verify_read_only_refusal(
        workdir, "verify-checkpoint-final", multi,
        derived["enabled/frozen/checkpoint-final.wal.checkpoint"]["bytes"])
    native["enabled/frozen/interrupted-no-checkpoint.wal.checkpoint"] = \
        verify_read_only_refusal(workdir, "verify-interrupted-no-checkpoint", multi, mixed)
    native["disabled/insert-single-tx-nosum.wal"] = frame_parse_entry(
        "checksum-word-free layout identical to the parent's frames")
    native["disabled/multi-tx-mixed-nosum.wal"] = frame_parse_entry(
        "checksum-word-free layout identical to the parent's frames")
    for rel in ["disabled/copy-table-nosum.wal", "disabled/create-index-nosum.wal",
                "disabled/load-extension-nosum.wal",
                "disabled/checkpoint-final-nosum.wal.checkpoint"]:
        native[rel] = frame_parse_entry(
            "checksum-word-free layout preserves the enabled parent's frame payload bytes")
    native["disabled/torn-frame-nosum.wal"] = frame_parse_entry(
        "checksum-disabled TABLE_INSERTION body truncated mid-payload")
    native["disabled/empty.wal"] = frame_parse_entry(
        "zero-length file; the native open path removes an empty active WAL and reads the "
        "checkpoint")

    corpus = {}
    for rel, meta in derived.items():
        expected = inspect_wal(meta["bytes"])
        corpus[rel] = {**meta, "expected": expected, "nativeVerification": native[rel]}
    return corpus


# --- manifest -----------------------------------------------------------------

def build_manifest(corpus: dict, identity: dict) -> dict:
    asset = identity["assetUrl"].rsplit("/", 1)[-1]
    coverage_record_types: dict[str, list[str]] = {}
    coverage_remainders: dict[str, list[str]] = {}
    coverage_modes: dict[str, list[str]] = {"enabled": [], "disabled": []}
    coverage_tails: dict[str, list[str]] = {"CLEAN": [], "UNCOMMITTED": [], "TORN": [],
                                            "CORRUPT": []}
    coverage_checkpoints: dict[str, list[str]] = {"NONE": [], "FINAL": [], "NON_FINAL": []}
    negative_classes: dict[str, list[str]] = {}
    for rel, entry in sorted(corpus.items()):
        expected = entry["expected"]
        mode = entry["checksumMode"]
        coverage_modes[mode].append(rel)
        coverage_tails[expected["suffixClass"]].append(rel)
        coverage_checkpoints[expected["checkpoint"]].append(rel)
        for record in expected["records"]:
            if record["type"] in RECORD_TYPES:
                coverage_record_types.setdefault(record["type"], []).append(rel)
        if rel.startswith("enabled/remainder-"):
            coverage_remainders[rel.split("-")[-1].split(".")[0]] = [rel]
        for diagnostic in expected["diagnostics"]:
            negative_classes.setdefault(diagnostic, []).append(rel)
    for r in range(8):
        coverage_remainders.setdefault(str(r), [])
    fixtures = {}
    for rel, entry in sorted(corpus.items()):
        expected = entry["expected"]
        fixtures[rel] = {
            "sha256": hashlib.sha256(entry["bytes"]).hexdigest(),
            "size": len(entry["bytes"]),
            "origin": entry["origin"],
            **({"parent": entry["parent"]} if entry["parent"] else {}),
            **({"derivation": entry["derivation"]} if entry["derivation"] else {}),
            "checksumMode": entry["checksumMode"],
            "pairedDatabase": entry["pairedDatabase"],
            "header": expected["header"],
            "expected": {
                "records": expected["records"],
                "lastCommitEndOffset": expected["lastCommitEndOffset"],
                "suffixClass": expected["suffixClass"],
                "firstAffectedOffset": expected["firstAffectedOffset"],
                "availableExtent": expected["availableExtent"],
                "checkpoint": expected["checkpoint"],
                "diagnostics": expected["diagnostics"],
            },
            "nativeVerification": entry["nativeVerification"],
        }
    return {
        "schema": "ladybug4j.wal-fixture-manifest/1",
        "checker": "python3 tools/generate-wal-fixtures.py --check",
        "generator": "python3 tools/generate-wal-fixtures.py",
        "generatedAt": GENERATED_AT,
        "target": {
            "project": "ladybug",
            "tag": "v0.21.1",
            "commit": PINNED_COMMIT,
            "storageVersion": 47,
        },
        "platform": {
            "os": "linux",
            "architecture": "x86-64",
            "abi": "little-endian LP64 POSIX",
            "deserDebug": False,
        },
        "oracle": {
            "assetUrl": identity["assetUrl"],
            "asset": asset,
            "assetSha256": identity["assetSha256"],
            "assetSizeBytes": identity["assetSizeBytes"],
            "reportedVersion": identity["reportedVersion"],
            "source": "released binary used as-is; no compilation performed",
            "identityRecord": ".build-cache/oracle-v0.21.1/oracle-identity.json",
        },
        "checksumAlgorithm": {
            "sourcePath": "src/common/checksum.cpp",
            "coverage": "all bytes between onObjectBegin and onObjectEnd excluding the stored "
                        "checksum word (src/storage/wal/checksum_writer.cpp onObjectEnd)",
            "initialValue": 5381,
            "wordConstant": "0xbf58476d1ce4e5b9",
            "remainderHash": {
                "sourcePath": "src/common/checksum.cpp checksumRemainder",
                "multiplier": "0xc6a4a7935bd1e995",
                "seed": "0xe17a1465",
                "rotation": 47,
            },
        },
        "grammar": {
            "headerContentBytes": 17,
            "lengthPrefixBytes": 8,
            "checksumWordBytes": 8,
        },
        "coverage": {
            "recordTypes": dict(sorted(coverage_record_types.items())),
            "checksumRemainders": dict(sorted(coverage_remainders.items())),
            "checksumModes": coverage_modes,
            "valueSupportClasses": {
                "decoded-primitive": ["enabled/insert-single-tx.wal"],
                "typed-opaque": ["enabled/multi-tx-mixed.wal"],
            },
            "tailClasses": coverage_tails,
            "checkpointClasses": coverage_checkpoints,
            "negativeClasses": dict(sorted(negative_classes.items())),
        },
        "fixtures": fixtures,
    }

# --- format ledger ------------------------------------------------------------

def build_ledger(corpus: dict) -> dict:
    """Source-of-truth ledger for the v0.21.1 WAL wire format."""
    insert = corpus["enabled/insert-single-tx.wal"]["bytes"]
    insert_records = corpus["enabled/insert-single-tx.wal"]["expected"]["records"]
    insertion = next(r for r in insert_records if r["type"] == "TABLE_INSERTION")
    frozen = corpus["enabled/frozen/checkpoint-final.wal.checkpoint"]
    frozen_last = frozen["expected"]["records"][-1]
    eve_value_offset = insertion["payloadStart"] + 22 + 12  # fixed fields + vec header + isNull

    def entry(id_, kind, path, symbol, layout, fixtures, tests, observed=None):
        e = {
            "id": id_, "kind": kind,
            "source": {"path": path, "tag": "v0.21.1", "symbol": symbol},
            "layout": layout, "fixtures": fixtures, "tests": tests,
        }
        if observed is not None:
            e["observed"] = observed
        return e

    entries = [
        entry("wal-paths", "policy", "src/include/common/constants.h",
              "StorageConstants::WAL_FILE_SUFFIX / CHECKPOINT_WAL_FILE_SUFFIX / SHADOWING_SUFFIX",
              "Active WAL files are named <databasePath>.wal, frozen (checkpoint) WAL files "
              "<databasePath>.wal.checkpoint, and shadow files <databasePath>.shadow. The WAL "
              "reader treats a frozen WAL as the first replay input and the active WAL as the "
              "second (wal_replayer.cpp replay).",
              ["enabled/insert-single-tx.wal",
               "enabled/frozen/checkpoint-final.wal.checkpoint"],
              ["WalFixtureManifestTest", "WalInspectorTest"]),
        entry("wal-header-layout", "field", "src/include/storage/wal/record/wal_record_base.h",
              "WALHeader {common::uuid databaseID; bool enableChecksums;}",
              "17 content bytes: 16-byte databaseID serialized as little-endian uint64 low half "
              "then little-endian int64 high half (common::uuid), then 1 checksums-enabled flag "
              "byte. The databaseID must equal bytes 28..44 of the paired database file "
              "(FileDBIDUtils::verifyDatabaseID).",
              ["enabled/insert-single-tx.wal", "enabled/torn-header-10.wal"],
              ["WalHeaderTest", "WalFixtureManifestTest"],
              observed={"file": "enabled/insert-single-tx.wal", "offset": 0, "size": 17,
                        "valueHex": insert[0:17].hex()}),
        entry("wal-header-checksum", "field", "src/storage/wal/checksum_writer.cpp",
              "ChecksumWriter::onObjectEnd",
              "With checksums enabled, an 8-byte little-endian checksum word follows the 17 "
              "header content bytes. The word covers exactly bytes 0..16. With checksums "
              "disabled no word is written and the flag byte at offset 16 is 0.",
              ["enabled/insert-single-tx.wal", "disabled/insert-single-tx-nosum.wal"],
              ["WalHeaderTest", "WalChecksumTest"],
              observed={"file": "enabled/insert-single-tx.wal", "offset": 17, "size": 8,
                        "valueHex": insert[17:25].hex()}),
        entry("record-frame-prefix", "field", "src/storage/wal/wal_record.cpp",
              "WALRecord::serializeWithLength",
              "Each record frame starts with a uint64 little-endian length prefix holding the "
              "byte length of the serialized record body (type byte + payload fields). With "
              "checksums enabled the frame ends with an 8-byte checksum word covering the 8 "
              "prefix bytes plus the body. The first frame therefore starts at byte 25.",
              ["enabled/insert-single-tx.wal", "enabled/torn-frame.wal"],
              ["WalFrameTest"],
              observed={"file": "enabled/insert-single-tx.wal", "offset": 25, "size": 8,
                        "valueHex": insert[25:33].hex()}),
        entry("record-type-codes", "codec", "src/include/storage/wal/record/wal_record_base.h",
              "enum class WALRecordType : uint8_t",
              "BEGIN_TRANSACTION_RECORD=1, COMMIT_RECORD=2, COPY_TABLE_RECORD=13, "
              "CREATE_CATALOG_ENTRY_RECORD=14, CREATE_INDEX_RECORD=15, "
              "DROP_CATALOG_ENTRY_RECORD=16, ALTER_TABLE_ENTRY_RECORD=17, "
              "UPDATE_SEQUENCE_RECORD=18, TABLE_INSERTION_RECORD=30, "
              "NODE_DELETION_RECORD=31, NODE_UPDATE_RECORD=32, REL_DELETION_RECORD=33, "
              "REL_DETACH_DELETE_RECORD=34, REL_UPDATE_RECORD=35, LOAD_EXTENSION_RECORD=100, "
              "CHECKPOINT_RECORD=254. 0 (INVALID_RECORD) is reserved and never serialized; any "
              "other code fails the replay deterministically (unknown-type fixture).",
              ["enabled/insert-single-tx.wal", "enabled/multi-tx-mixed.wal",
               "enabled/create-index.wal", "enabled/unknown-type.wal"],
              ["WalRecordTest", "WalFixtureManifestTest"]),
        entry("checksum-algorithm", "codec", "src/common/checksum.cpp",
              "common::checksum(uint8_t*, size_t) + checksumRemainder",
              "result = 5381; for every aligned little-endian uint64 word w of the covered "
              "bytes: result ^= w * 0xbf58476d1ce4e5b9 (mod 2^64). For the trailing 0-7 bytes: "
              "h = 0xe17a1465 ^ (len * 0xc6a4a7935bd1e995); XOR each remaining byte b at "
              "positions 0..6 into h << (8*position); multiply h by 0xc6a4a7935bd1e995 "
              "immediately after the last byte XOR (C fallthrough case 1); then h ^= h >> 47; "
              "h *= 0xc6a4a7935bd1e995; h ^= h >> 47; result ^= h. All arithmetic mod 2^64.",
              ["enabled/insert-single-tx.wal", "enabled/remainder-7.wal"],
              ["WalChecksumTest"]),
        entry("checksum-coverage", "policy", "src/storage/wal/checksum_writer.cpp",
              "ChecksumWriter::write/onObjectBegin/onObjectEnd",
              "Checksums cover all bytes written between onObjectBegin and onObjectEnd for one "
              "object: the 17 header content bytes, or the 8 length-prefix bytes plus the record "
              "body. The stored checksum word itself is excluded (it is written after the "
              "covered bytes). ChecksumReader recomputes over the same span "
              "(checksum_reader.cpp onObjectEnd) and throws 'Checksum verification failed, the "
              "WAL file is corrupted.' on mismatch.",
              ["enabled/corrupt-checksum.wal", "enabled/checkpoint-nonfinal.wal"],
              ["WalChecksumTest", "WalFixtureManifestTest"]),
        entry("transaction-framing", "policy", "src/storage/wal/local_wal.cpp",
              "LocalWAL::addNewWALRecordNoLock + WALReplayer::dryReplay (wal_replayer.cpp)",
              "Every transaction opens with a BEGIN_TRANSACTION record and closes with a COMMIT "
              "record; LocalWAL inserts an implicit BEGIN when a record is logged outside a "
              "transaction. dryReplay walks complete objects only: it advances the "
              "deserialized offset to the end of the last COMMIT record and discards any "
              "incomplete or failing tail, so UNCOMMITTED and TORN files replay their committed "
              "prefix. The final COMMIT's end offset is the replay boundary that the Java "
              "inspector reports as lastCommitEndOffset.",
              ["enabled/insert-single-tx.wal", "enabled/uncommitted-tail.wal",
               "enabled/torn-frame.wal"],
              ["WalFrameTest", "WalFixtureManifestTest"]),
        entry("checkpoint-rule", "policy", "src/storage/wal/records/checkpoint_record.cpp",
              "CheckpointRecord::serialize + WALReplayer::dryReplay",
              "A CHECKPOINT record body is exactly the 1-byte type code 254 and must be the "
              "final complete record of its WAL: dryReplay stops replay at the first CHECKPOINT "
              "record and treats it as the last record. A CHECKPOINT frame followed by more "
              "frames (checkpoint-nonfinal fixture) is a corruption; replay discards it and "
              "everything after. Frozen WALs end with CHECKPOINT after a completed "
              "checkpoint, or with COMMIT when a checkpoint was interrupted before writing it.",
              ["enabled/frozen/checkpoint-final.wal.checkpoint",
               "enabled/frozen/interrupted-no-checkpoint.wal.checkpoint",
               "enabled/checkpoint-nonfinal.wal"],
              ["WalInspectorTest", "WalFixtureManifestTest"],
              observed={"file": "enabled/frozen/checkpoint-final.wal.checkpoint",
                        "offset": frozen_last["startOffset"], "size": 17,
                        "valueHex": frozen["bytes"][frozen_last["startOffset"]:
                                                    frozen_last["endOffset"]].hex()}),
    ]
    body_specs = [
        ("record-body-begin-transaction", "BEGIN_TRANSACTION",
         "src/storage/wal/records/begin_transaction_record.cpp", "BeginTransactionRecord",
         "Body = 1-byte type code 1. No payload fields.",
         ["enabled/insert-single-tx.wal"]),
        ("record-body-commit", "COMMIT",
         "src/storage/wal/records/commit_record.cpp", "CommitRecord",
         "Body = 1-byte type code 2. No payload fields; ends a transaction and advances the "
         "dryReplay boundary to this frame's end.",
         ["enabled/insert-single-tx.wal", "enabled/uncommitted-tail.wal"]),
        ("record-body-checkpoint", "CHECKPOINT",
         "src/storage/wal/records/checkpoint_record.cpp", "CheckpointRecord",
         "Body = 1-byte type code 254. See checkpoint-rule for placement.",
         ["enabled/frozen/checkpoint-final.wal.checkpoint"]),
        ("record-body-copy-table", "COPY_TABLE",
         "src/storage/wal/records/copy_table_record.cpp", "CopyTableRecord",
         "Body = 1-byte type code 13 + uint64 tableID.",
         ["enabled/copy-table-appended.wal"]),
        ("record-body-drop-catalog-entry", "DROP_CATALOG_ENTRY",
         "src/storage/wal/records/drop_catalog_entry_record.cpp", "DropCatalogEntryRecord",
         "Body = 1-byte type code 16 + uint64 entryID + uint8 entryType (CatalogEntryType).",
         ["enabled/multi-tx-mixed.wal"]),
        ("record-body-update-sequence", "UPDATE_SEQUENCE",
         "src/storage/wal/records/update_sequence_record.cpp", "UpdateSequenceRecord",
         "Body = 1-byte type code 18 + uint64 sequenceID + uint64 kCount.",
         ["enabled/update-sequence.wal"]),
        ("record-body-load-extension", "LOAD_EXTENSION",
         "src/storage/wal/records/load_extension_record.cpp", "LoadExtensionRecord",
         "Body = 1-byte type code 100 + string path (uint64 byte length + UTF-8 bytes). Replay "
         "loads the library and fails deterministically when it is absent "
         "(load_extension_record_replay.cpp).",
         ["enabled/load-extension-appended.wal"]),
        ("record-body-table-insertion", "TABLE_INSERTION",
         "src/storage/wal/records/table_insertion_record.cpp", "TableInsertionRecord",
         "Body = 1-byte type code 30 + uint64 tableID + uint8 tableType (TableType: UNKNOWN=0, "
         "NODE=1, REL=2, FOREIGN=5) + uint64 numRows + uint32 numVectors (idx_t is uint32 at "
         "v0.21.1) + numVectors serialized ValueVectors.",
         ["enabled/insert-single-tx.wal", "enabled/remainder-0.wal",
          "enabled/malformed-payload.wal"]),
        ("record-body-node-deletion", "NODE_DELETION",
         "src/storage/wal/records/node_deletion_record.cpp", "NodeDeletionRecord",
         "Body = 1-byte type code 31 + uint64 tableID + uint64 nodeOffset + 1 ValueVector "
         "(primary-key vector).",
         ["enabled/multi-tx-mixed.wal"]),
        ("record-body-node-update", "NODE_UPDATE",
         "src/storage/wal/records/node_update_record.cpp", "NodeUpdateRecord",
         "Body = 1-byte type code 32 + uint64 tableID + uint32 columnID + uint64 nodeOffset + "
         "1 ValueVector (updated property vector).",
         ["enabled/node-update.wal"]),
        ("record-body-rel-deletion", "REL_DELETION",
         "src/storage/wal/records/rel_deletion_record.cpp", "RelDeletionRecord",
         "Body = 1-byte type code 33 + uint64 tableID + 3 ValueVectors (src node ID, dst node "
         "ID, rel ID).",
         ["enabled/multi-tx-mixed.wal"]),
        ("record-body-rel-detach-delete", "REL_DETACH_DELETE",
         "src/storage/wal/records/rel_detach_delete_record.cpp", "RelDetachDeleteRecord",
         "Body = 1-byte type code 34 + uint64 tableID + uint8 direction (RelDataDirection: "
         "FWD=0, BWD=1, INVALID=255) + 1 ValueVector (src node ID vector). One DETACH DELETE "
         "logs one record per stored direction.",
         ["enabled/multi-tx-mixed.wal"]),
        ("record-body-rel-update", "REL_UPDATE",
         "src/storage/wal/records/rel_update_record.cpp", "RelUpdateRecord",
         "Body = 1-byte type code 35 + uint64 tableID + uint32 columnID + 4 ValueVectors (src "
         "node ID, dst node ID, rel ID, updated property).",
         ["enabled/multi-tx-mixed.wal"]),
    ]
    for id_, name, path, symbol, layout, fixtures in body_specs:
        entries.append(entry(id_, "field", path, symbol, layout, fixtures,
                             ["WalRecordTest"]))
    entries.extend([
        entry("opaque-bodies", "policy", "src/storage/wal/wal_record.cpp",
              "WALRecord::deserialize switch",
              "CREATE_CATALOG_ENTRY (14), CREATE_INDEX (15), and ALTER_TABLE_ENTRY (17) embed "
              "polymorphic catalog structures (CatalogEntry::serialize, IndexInfo, "
              "BoundAlterInfo) whose layouts depend on catalog subclasses. At W0 the Ladybug4j "
              "inspector validates these records at frame + checksum depth only and reports the "
              "body opaque; it does not decode or replay them.",
              ["enabled/multi-tx-mixed.wal", "enabled/update-sequence.wal",
               "enabled/create-index.wal"],
              ["WalRecordTest", "WalFrameTest"]),
        entry("value-serialization", "codec", "src/common/vector/value_vector.cpp",
              "ValueVector::serialize + Value::serialize (src/common/types/value/value.cpp)",
              "ValueVector: LogicalType + uint64 numValues (sel_t) + numValues one-byte isNull "
              "flags + numValues serialized Values. LogicalType: uint8 logicalTypeID + uint8 "
              "physicalTypeID + uint8 typeCategory with no extra-type-info bytes for fixed "
              "primitives (STRING = 32 14 00, INT64 = 17 02 00). Value: LogicalType + one-byte "
              "isNull + uint32 childrenSize (value.h declares uint32_t childrenSize) + payload "
              "per physical type (STRING: uint64 byte length + UTF-8 bytes; INT64: 8-byte "
              "little-endian two's complement).",
              ["enabled/insert-single-tx.wal", "enabled/remainder-3.wal"],
              ["WalRecordTest"],
              observed={"file": "enabled/insert-single-tx.wal", "offset": eve_value_offset,
                        "size": 19,
                        "valueHex": insert[eve_value_offset:eve_value_offset + 19].hex()}),
        entry("copy-table-no-writer", "policy", "src/storage/wal/records/copy_table_record.cpp",
              "WALReplayer::replayCopyTableRecord (copy_table_record_replay.cpp)",
              "v0.21.1 serializes COPY_TABLE_RECORD into the WAL but its replay is an empty "
              "function: recovery re-scans the table from storage instead of replaying rows. "
              "copy-table-appended.wal therefore replays cleanly as a no-op record. Ladybug4j "
              "must reproduce both halves: the record is readable, and replaying it performs "
              "no state change.",
              ["enabled/copy-table-appended.wal"],
              ["WalChecksumTest"]),
    ])
    return {
        "schema": "ladybug4j.wal-format-ledger/1",
        "target": {
            "tag": "v0.21.1",
            "commit": PINNED_COMMIT,
            "storageVersion": 47,
            "sourceNote": "Source paths cite the pinned tag v0.21.1 (read with "
                          "`git show v0.21.1:<path>` from the ladybug/ checkout). Observed-byte "
                          "claims point at files in this corpus and are re-verified by "
                          "WalLedgerTest on every run.",
        },
        "entries": entries,
    }

# --- checker ------------------------------------------------------------------

ALL_RECORD_TYPES = set(RECORD_TYPES)
REQUIRED_TAIL_CLASSES = {"CLEAN", "UNCOMMITTED", "TORN", "CORRUPT"}
REQUIRED_CHECKPOINT_CLASSES = {"NONE", "FINAL", "NON_FINAL"}
REQUIRED_NEGATIVE_CLASSES = {
    "TRUNCATED_HEADER", "TRUNCATED_FRAME", "TRUNCATED_CHECKSUM", "CHECKSUM_MISMATCH",
    "UNKNOWN_RECORD_TYPE", "IMPOSSIBLE_RECORD_LENGTH", "MALFORMED_PAYLOAD",
    "CHECKPOINT_NOT_FINAL",
}
LEDGER_ENTRY_IDS = {
    "wal-paths", "wal-header-layout", "wal-header-checksum", "record-frame-prefix",
    "record-type-codes", "checksum-algorithm", "checksum-coverage", "transaction-framing",
    "checkpoint-rule", "record-body-begin-transaction", "record-body-commit",
    "record-body-checkpoint", "record-body-copy-table", "record-body-drop-catalog-entry",
    "record-body-update-sequence", "record-body-load-extension",
    "record-body-table-insertion", "record-body-node-deletion", "record-body-node-update",
    "record-body-rel-deletion", "record-body-rel-detach-delete", "record-body-rel-update",
    "opaque-bodies", "value-serialization", "copy-table-no-writer",
}


def run_checks(manifest: dict) -> None:
    """Verify the committed corpus, its manifest claims, and its coverage."""
    if manifest.get("schema") != "ladybug4j.wal-fixture-manifest/1":
        die("manifest schema mismatch")
    if manifest["checker"] != "python3 tools/generate-wal-fixtures.py --check":
        die("manifest checker command changed")
    if manifest["target"]["tag"] != "v0.21.1" or manifest["target"]["storageVersion"] != 47:
        die("manifest names an unexpected native target")
    if manifest.get("generatedAt") != GENERATED_AT:
        die("manifest generation date drift")
    if manifest.get("platform") != {"os": "linux", "architecture": "x86-64",
                                    "abi": "little-endian LP64 POSIX",
                                    "deserDebug": False}:
        die("manifest platform/ABI drift")
    if manifest["grammar"] != {"headerContentBytes": 17, "lengthPrefixBytes": 8,
                               "checksumWordBytes": 8}:
        die("manifest grammar disagrees with the pinned WAL grammar")

    fixtures = manifest["fixtures"]
    for rel, recorded in sorted(fixtures.items()):
        path = WAL_ROOT / rel
        if not path.is_file():
            die(f"manifested fixture missing: {rel}")
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != recorded["sha256"] or len(data) != recorded["size"]:
            die(f"fixture hash mismatch: {rel}")
        actual = inspect_wal(data)
        if actual["header"] != recorded["header"]:
            die(f"fixture header drift: {rel}")
        for key in ("records", "lastCommitEndOffset", "suffixClass", "firstAffectedOffset",
                    "availableExtent", "checkpoint", "diagnostics"):
            if actual[key] != recorded["expected"][key]:
                die(f"fixture expected.{key} drift: {rel}")
        if recorded.get("parent") is not None and recorded["parent"] not in fixtures:
            die(f"fixture parent is not part of the corpus: {rel} -> {recorded['parent']}")
        if recorded.get("pairedDatabase") is not None and not (WAL_ROOT / recorded["pairedDatabase"]).is_file():
            die(f"fixture paired database missing: {rel} -> {recorded['pairedDatabase']}")
        if recorded["checksumMode"] == "enabled" \
                and "CHECKSUM_MISMATCH" not in recorded["expected"]["diagnostics"]:
            for record in actual["records"]:
                if not record["checksumValid"]:
                    die(f"enabled fixture with invalid checksum: {rel}")

    actual_files = {
        str(p.relative_to(WAL_ROOT)) for p in WAL_ROOT.rglob("*")
        if p.is_file() and p.name not in ("wal-manifest.json", "wal-ledger.json")
    }
    for missing in sorted(actual_files - set(fixtures)):
        die(f"fixture file is not listed in the manifest: {missing}")
    for extra in sorted(set(fixtures) - actual_files):
        die(f"manifest lists a missing fixture: {extra}")

    coverage = manifest["coverage"]
    actual_record_types: dict[str, list[str]] = {}
    actual_checksum_modes: dict[str, list[str]] = {"enabled": [], "disabled": []}
    for rel, fixture in sorted(fixtures.items()):
        actual_checksum_modes[fixture["checksumMode"]].append(rel)
        for record in fixture["expected"]["records"]:
            if record["type"] in ALL_RECORD_TYPES:
                actual_record_types.setdefault(record["type"], []).append(rel)
    if coverage["recordTypes"] != dict(sorted(actual_record_types.items())):
        die("record-type coverage index does not match fixture records")
    if coverage["checksumModes"] != actual_checksum_modes:
        die("checksum-mode coverage index does not match fixtures")
    missing_types = ALL_RECORD_TYPES - set(coverage["recordTypes"])
    if missing_types:
        die(f"record-type coverage gap: missing {sorted(missing_types)}")
    for mode in ("enabled", "disabled"):
        if not coverage["checksumModes"].get(mode):
            die(f"checksum-mode coverage gap: {mode}")
    for record_type, files in coverage["recordTypes"].items():
        modes = {fixtures[rel]["checksumMode"] for rel in files}
        if modes != {"enabled", "disabled"}:
            die(f"record type {record_type} lacks enabled/disabled fixture coverage")
    expected_value_support = {"decoded-primitive", "typed-opaque"}
    value_support = coverage.get("valueSupportClasses", {})
    if set(value_support) != expected_value_support or any(not value_support[k]
                                                            for k in expected_value_support):
        die("value-support-class coverage gap")
    for support_class, files in value_support.items():
        for rel in files:
            if rel not in fixtures:
                die(f"value support {support_class} cites a non-corpus fixture: {rel}")
    for r in range(8):
        if not coverage["checksumRemainders"].get(str(r)):
            die(f"checksum-remainder coverage gap: remainder {r}")
    if set(coverage["tailClasses"]) != REQUIRED_TAIL_CLASSES or \
            any(not v for v in coverage["tailClasses"].values()):
        die("tail-class coverage gap")
    if set(coverage["checkpointClasses"]) != REQUIRED_CHECKPOINT_CLASSES or \
            any(not v for v in coverage["checkpointClasses"].values()):
        die("checkpoint-class coverage gap")
    missing_negatives = REQUIRED_NEGATIVE_CLASSES - set(coverage["negativeClasses"])
    if missing_negatives:
        die(f"negative-class coverage gap: {sorted(missing_negatives)}")

    # Recompute the remainder invariant from the crafted frames themselves.
    for r in range(8):
        rel = f"enabled/remainder-{r}.wal"
        records = fixtures[rel]["expected"]["records"]
        crafted = records[-2]
        if crafted["type"] != "TABLE_INSERTION" or \
                (crafted["payloadEnd"] - crafted["startOffset"]) % 8 != r:
            die(f"remainder invariant violated in {rel}")

    ledger_path = WAL_ROOT / "wal-ledger.json"
    if not ledger_path.is_file():
        die("WAL format ledger must exist beside the manifest")
    ledger = json.loads(ledger_path.read_text())
    if ledger.get("schema") != "ladybug4j.wal-format-ledger/1":
        die("ledger schema mismatch")
    entry_ids = {e["id"] for e in ledger["entries"]}
    if entry_ids != LEDGER_ENTRY_IDS:
        die(f"ledger entry set drift: missing {sorted(LEDGER_ENTRY_IDS - entry_ids)}, "
            f"extra {sorted(entry_ids - LEDGER_ENTRY_IDS)}")
    for e in ledger["entries"]:
        if not e["fixtures"]:
            die(f"ledger entry without fixtures: {e['id']}")
        for rel in e["fixtures"]:
            if rel not in fixtures:
                die(f"ledger entry cites a non-corpus fixture: {e['id']} -> {rel}")
        if not e["tests"]:
            die(f"ledger entry without planned tests: {e['id']}")
        observed = e.get("observed")
        if observed is not None:
            rel = observed["file"]
            if rel not in fixtures:
                die(f"ledger observed claim cites a non-corpus file: {e['id']} -> {rel}")
            data = (WAL_ROOT / rel).read_bytes()
            offset, size = observed["offset"], observed["size"]
            if offset < 0 or offset + size > len(data):
                die(f"ledger observed claim leaves the file: {e['id']}")
            if data[offset:offset + size].hex() != observed["valueHex"].lower():
                die(f"ledger observed valueHex drift: {e['id']}")
    print(f"WAL fixtures OK: {len(fixtures)} files match the manifest, coverage complete, "
          f"{len(ledger['entries'])} ledger entries verified")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="verify instead of generate")
    args = parser.parse_args()

    identity = check_oracle()
    if args.check:
        if not MANIFEST.is_file():
            die(f"missing manifest: {MANIFEST}")
        run_checks(json.loads(MANIFEST.read_text()))
        return 0

    workdir = Path(tempfile.mkdtemp(prefix="wal-fixture-gen-"))
    try:
        corpus = build_corpus(workdir)
    finally:
        shutil.rmtree(workdir, ignore_errors=True)

    manifest = build_manifest(corpus, identity)
    ledger = build_ledger(corpus)
    WAL_ROOT.mkdir(parents=True, exist_ok=True)
    for rel, entry in sorted(corpus.items()):
        path = WAL_ROOT / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(entry["bytes"])
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    LEDGER.write_text(json.dumps(ledger, indent=2) + "\n")
    print(f"generated {len(corpus)} WAL fixtures under {WAL_ROOT.relative_to(REPO)}")
    run_checks(json.loads(MANIFEST.read_text()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
