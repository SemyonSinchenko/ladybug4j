#!/usr/bin/env python3
"""Generate the version-49 WAL fixture corpus, manifest, and format ledger.

Stdlib-only. Oracle-produced fixtures are captured from the released Ladybug
v0.22.1 CLI (identity-verified, killed with SIGKILL to preserve the active WAL)
or, where one process must hold two connections (a reader pinning the WAL while
the other connection checkpoints) or a graph, from the released v0.22.1
liblbug through its C API in a child process that exits without closing the
database. Every other fixture is a deterministic byte edit or construction
validated by the embedded frame walker, which mirrors the v0.22.1 record reader
(owner-catalog trailer, checkpoint bundle version, mid-file checkpoints). The
WAL checksum port is byte-verified against oracle output before any fixture is
accepted.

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
ORACLE_DIR = REPO / ".build-cache/oracle-v0.22.1"
IDENTITY = ORACLE_DIR / "oracle-identity.json"
ORACLE_BINARY = ORACLE_DIR / "cli/lbug"
FIXTURE_ROOT = REPO / "fixtures/native-v49"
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

# --- pinned source symbols cited by the ledger (tag v0.22.1) ----------------
PINNED_COMMIT = "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928"
GENERATED_AT = "2026-11-01"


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
    if target["tag"] != "v0.22.1" or target["expectedStorageVersion"] != 49:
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


# --- native checksum port (src/common/checksum.cpp at v0.22.1) --------------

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


# --- record framing (src/storage/wal/wal_record.cpp serializeWithLength) -----

RECORD_TYPES = {
    "BEGIN_TRANSACTION": 1, "COMMIT": 2, "COPY_TABLE": 13, "CREATE_CATALOG_ENTRY": 14,
    "CREATE_INDEX": 15, "DROP_CATALOG_ENTRY": 16, "ALTER_TABLE_ENTRY": 17,
    "UPDATE_SEQUENCE": 18, "UPDATE_SEQUENCE_NAMED": 19, "TABLE_INSERTION": 30,
    "NODE_DELETION": 31, "NODE_UPDATE": 32, "REL_DELETION": 33, "REL_DETACH_DELETE": 34,
    "REL_UPDATE": 35, "LOAD_EXTENSION": 100, "CHECKPOINT": 254,
}
TYPE_NAMES = {code: name for name, code in RECORD_TYPES.items()}
# Bodies the W0 inspector keeps opaque: their trailer is located by the last-eight-bytes rule
# (design Decision 6) instead of by decoding the polymorphic catalog structures.
OPAQUE_BODY_TYPES = {"CREATE_CATALOG_ENTRY", "CREATE_INDEX", "ALTER_TABLE_ENTRY"}
# WAL::CHECKPOINT_BUNDLE_FORMAT_VERSION (src/include/storage/wal/wal.h).
CHECKPOINT_BUNDLE_FORMAT_VERSION = 2
# DEFAULT_VECTOR_CAPACITY: ValueVector::deSerialize rejects larger num_values.
MAX_VECTOR_VALUES = 2048
MAIN_CATALOG_TRAILER = u64(0)


def body_begin() -> bytes:
    return u8(RECORD_TYPES["BEGIN_TRANSACTION"])


def body_commit() -> bytes:
    return u8(RECORD_TYPES["COMMIT"])


def body_checkpoint(bundle_format_version: int = CHECKPOINT_BUNDLE_FORMAT_VERSION) -> bytes:
    return u8(RECORD_TYPES["CHECKPOINT"]) + u64(bundle_format_version)


def body_copy_table(table_id: int) -> bytes:
    return u8(RECORD_TYPES["COPY_TABLE"]) + u64(table_id)


def body_update_sequence(sequence_id: int, k_count: int) -> bytes:
    return u8(RECORD_TYPES["UPDATE_SEQUENCE"]) + u64(sequence_id) + u64(k_count)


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


def frame_payload(payload: bytes) -> bytes:
    """One record frame around raw payload bytes: u64 length prefix + payload + checksum word."""
    content = u64(len(payload)) + payload
    return content + u64(checksum(content))


def frame(body: bytes, owner_catalog_name: str = "") -> bytes:
    """One native record frame: the body is followed by the owner-catalog trailer."""
    return frame_payload(body + string(owner_catalog_name))


def frames(records: list[bytes]) -> bytes:
    return b"".join(frame(body) for body in records)


def header_object(database_id: bytes, enable_checksums: bool) -> bytes:
    content = database_id + u8(1 if enable_checksums else 0)
    return content + u64(checksum(content)) if enable_checksums else content


def insert_transaction(table_id: int, name: str, age: int) -> bytes:
    return frames([body_begin(), body_table_insertion(table_id, 1, name, age), body_commit()])

# --- frame walker (mirrors wal_record.cpp deserialize + wal_replayer.cpp dryReplay) ---

DIAGNOSTICS = {
    "TRUNCATED_HEADER", "TRUNCATED_FRAME", "TRUNCATED_CHECKSUM", "CHECKSUM_MISMATCH",
    "UNKNOWN_RECORD_TYPE", "IMPOSSIBLE_RECORD_LENGTH", "MALFORMED_PAYLOAD",
    "OWNER_TRAILER_OVERFLOW", "OWNER_TRAILER_NUL_BYTE", "OWNER_TRAILER_TRAILING_BYTES",
    "UNSUPPORTED_ATTACHED_CATALOG", "UNSUPPORTED_CHECKPOINT_FORMAT",
}
# Diagnostic -> tail class. CORRUPT mirrors a native deserialization failure; UNSUPPORTED marks
# valid native content outside the W0 scope (an attached-catalog opaque record, or a checkpoint
# bundle newer than the pinned one, which native recovery refuses).
DIAGNOSTIC_TAIL_CLASS = {
    "TRUNCATED_HEADER": "TORN", "TRUNCATED_FRAME": "TORN", "TRUNCATED_CHECKSUM": "TORN",
    "CHECKSUM_MISMATCH": "CORRUPT", "UNKNOWN_RECORD_TYPE": "CORRUPT",
    "IMPOSSIBLE_RECORD_LENGTH": "CORRUPT", "MALFORMED_PAYLOAD": "CORRUPT",
    "OWNER_TRAILER_OVERFLOW": "CORRUPT", "OWNER_TRAILER_NUL_BYTE": "CORRUPT",
    "OWNER_TRAILER_TRAILING_BYTES": "CORRUPT", "UNSUPPORTED_ATTACHED_CATALOG": "UNSUPPORTED",
    "UNSUPPORTED_CHECKPOINT_FORMAT": "UNSUPPORTED",
}

PHYSICAL_FIXED_WIDTH = {
    1: 1, 2: 8, 3: 4, 4: 2, 5: 1, 6: 8, 7: 4, 8: 2, 9: 1, 10: 16, 11: 8, 12: 4,
    13: 16, 14: 16, 17: 16,
}
PHYSICAL_ANY, PHYSICAL_STRING, PHYSICAL_JSON = 0, 20, 21
PHYSICAL_LIST, PHYSICAL_ARRAY, PHYSICAL_STRUCT = 22, 23, 24
KNOWN_PHYSICAL = set(PHYSICAL_FIXED_WIDTH) | {0, 15, 16, 20, 21, 22, 23, 24, 25}
KNOWN_LOGICAL = {0, 10, 11, 12, 13, 22, 23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34, 35,
                 36, 37, 38, 39, 40, 41, 42, 43, 50, 51, 52, 53, 54, 55, 56, 58, 59, 60}
LOGICAL_DECIMAL = 41
MAX_TYPE_DEPTH = 32


class PayloadError(ValueError):
    pass


class BodyReader:
    """Bounded little-endian reader over one record payload (type byte excluded)."""

    def __init__(self, payload: bytes, pos: int):
        self.payload = payload
        self.pos = pos

    def remaining(self) -> int:
        return len(self.payload) - self.pos

    def take(self, n: int, what: str) -> bytes:
        if n < 0 or n > self.remaining():
            raise PayloadError(f"{what} needs {n} bytes at {self.pos} of {len(self.payload)}")
        out = self.payload[self.pos:self.pos + n]
        self.pos += n
        return out

    def uint(self, n: int, what: str) -> int:
        return int.from_bytes(self.take(n, what), "little")

    def string(self, what: str) -> bytes:
        return self.take(self.uint(8, f"{what} length"), what)


def read_logical_type(reader: BodyReader, depth: int = 0) -> tuple[int, int]:
    """LogicalType::deserialize (src/common/types/types.cpp)."""
    if depth > MAX_TYPE_DEPTH:
        raise PayloadError("logical type nesting exceeds the depth cap")
    logical = reader.uint(1, "logicalTypeID")
    physical = reader.uint(1, "physicalTypeID")
    category = reader.uint(1, "typeCategory")
    if logical not in KNOWN_LOGICAL or physical not in KNOWN_PHYSICAL:
        raise PayloadError(f"logical/physical type {logical}/{physical} is not defined")
    if category == 1:
        reader.string("UDT type name")
    elif category != 0:
        raise PayloadError(f"unknown type category {category}")
    elif physical == PHYSICAL_LIST:
        read_logical_type(reader, depth + 1)
    elif physical == PHYSICAL_ARRAY:
        read_logical_type(reader, depth + 1)
        reader.uint(8, "array numElements")
    elif physical == PHYSICAL_STRUCT:
        fields = reader.uint(8, "struct field count")
        if fields > reader.remaining():
            raise PayloadError(f"struct declares {fields} fields beyond the payload")
        for _ in range(fields):
            reader.string("struct field name")
            read_logical_type(reader, depth + 1)
    elif logical == LOGICAL_DECIMAL:
        reader.uint(4, "decimal precision")
        reader.uint(4, "decimal scale")
    return logical, physical


def read_value(reader: BodyReader, depth: int = 0) -> int:
    """Value::deserialize (src/common/types/value/value.cpp); returns the physical type."""
    if depth > MAX_TYPE_DEPTH:
        raise PayloadError("value nesting exceeds the depth cap")
    _, physical = read_logical_type(reader, depth)
    is_null = reader.uint(1, "value isNull")
    children = reader.uint(4, "value childrenSize")
    if physical in PHYSICAL_FIXED_WIDTH:
        reader.take(PHYSICAL_FIXED_WIDTH[physical], "fixed-width value")
    elif physical in (PHYSICAL_STRING, PHYSICAL_JSON):
        reader.string("string value")
    elif physical in (PHYSICAL_LIST, PHYSICAL_ARRAY, PHYSICAL_STRUCT):
        if children > reader.remaining():
            raise PayloadError(f"value declares {children} children beyond the payload")
        for _ in range(children):
            read_value(reader, depth + 1)
    elif physical == PHYSICAL_ANY:
        if not is_null:
            raise PayloadError("ANY value must be null")
    else:
        raise PayloadError(f"physical type {physical} has no value grammar")
    return physical


def read_vector(reader: BodyReader) -> None:
    """ValueVector::deSerialize (src/common/vector/value_vector.cpp)."""
    _, physical = read_logical_type(reader)
    num_values = reader.uint(8, "vector num_values")
    if num_values > MAX_VECTOR_VALUES:
        raise PayloadError(f"vector num_values {num_values} exceeds capacity {MAX_VECTOR_VALUES}")
    reader.take(num_values, "vector isNull flags")
    for _ in range(num_values):
        if read_value(reader) != physical:
            raise PayloadError("value physical type differs from the vector's")


def decode_body(type_name: str, payload: bytes) -> tuple[dict, int]:
    """Decode a non-opaque record body; return (fields, offset of the first trailer byte).

    Fields are mandatory, as every v0.22.1 writer emits them. Value vectors are walked over
    their complete native grammar so the owner-catalog trailer is located exactly.
    """
    reader = BodyReader(payload, 1)
    fields: dict = {}
    if type_name in ("BEGIN_TRANSACTION", "COMMIT"):
        pass
    elif type_name == "CHECKPOINT":
        fields["bundleFormatVersion"] = reader.uint(8, "bundleFormatVersion")
    elif type_name == "COPY_TABLE":
        fields["tableID"] = reader.uint(8, "tableID")
    elif type_name == "DROP_CATALOG_ENTRY":
        fields["entryID"] = reader.uint(8, "entryID")
        fields["entryType"] = reader.uint(1, "entryType")
    elif type_name == "UPDATE_SEQUENCE":
        fields["sequenceID"] = reader.uint(8, "sequenceID")
        fields["kCount"] = reader.uint(8, "kCount")
    elif type_name == "UPDATE_SEQUENCE_NAMED":
        fields["sequenceID"] = reader.uint(8, "sequenceID")
        fields["kCount"] = reader.uint(8, "kCount")
        fields["sequenceName"] = reader.string("sequenceName").decode("utf-8")
    elif type_name == "LOAD_EXTENSION":
        fields["path"] = reader.string("path").decode("utf-8")
    elif type_name == "TABLE_INSERTION":
        fields["tableID"] = reader.uint(8, "tableID")
        fields["tableType"] = reader.uint(1, "tableType")
        fields["numRows"] = reader.uint(8, "numRows")
        num_vectors = reader.uint(4, "numVectors")
        # Every vector needs at least LogicalType (3) + num_values (8) bytes.
        if num_vectors * 11 > reader.remaining():
            raise PayloadError(f"declared numVectors={num_vectors} cannot fit the payload")
        fields["numVectors"] = num_vectors
        for _ in range(num_vectors):
            read_vector(reader)
    elif type_name == "NODE_DELETION":
        fields["tableID"] = reader.uint(8, "tableID")
        fields["nodeOffset"] = reader.uint(8, "nodeOffset")
        read_vector(reader)
    elif type_name == "NODE_UPDATE":
        fields["tableID"] = reader.uint(8, "tableID")
        fields["columnID"] = reader.uint(4, "columnID")
        fields["nodeOffset"] = reader.uint(8, "nodeOffset")
        read_vector(reader)
    elif type_name == "REL_DELETION":
        fields["tableID"] = reader.uint(8, "tableID")
        for _ in range(3):
            read_vector(reader)
    elif type_name == "REL_DETACH_DELETE":
        fields["tableID"] = reader.uint(8, "tableID")
        fields["direction"] = reader.uint(1, "direction")
        read_vector(reader)
    elif type_name == "REL_UPDATE":
        fields["tableID"] = reader.uint(8, "tableID")
        fields["columnID"] = reader.uint(4, "columnID")
        for _ in range(4):
            read_vector(reader)
    else:
        raise AssertionError(f"decode_body called for {type_name}")
    return fields, reader.pos


def read_owner_trailer(payload: bytes, body_end: int) -> tuple[str | None, bool, str]:
    """WALRecord::deserialize owner-catalog trailer rules (src/storage/wal/wal_record.cpp).

    Returns (diagnostic or None, trailerPresent, ownerCatalogName). No trailer when the frame
    ends right after the body: native then keeps the main catalog.
    """
    remaining = len(payload) - body_end
    if remaining == 0:
        return None, False, ""
    if remaining < 8:
        return "OWNER_TRAILER_OVERFLOW", True, ""
    declared = int.from_bytes(payload[body_end:body_end + 8], "little")
    if declared > remaining - 8:
        return "OWNER_TRAILER_OVERFLOW", True, ""
    name = payload[body_end + 8:body_end + 8 + declared]
    if 0 in name:
        return "OWNER_TRAILER_NUL_BYTE", True, ""
    if remaining - 8 - declared != 0:
        return "OWNER_TRAILER_TRAILING_BYTES", True, ""
    return None, True, name.decode("utf-8")


def inspect_wal(data: bytes) -> dict:
    """Walk WAL objects and classify the tail, mirroring the native dry replay."""
    out = {
        "header": None, "records": [], "lastCommitEndOffset": 0, "replayBoundaryOffset": 0,
        "suffixClass": "CLEAN", "firstAffectedOffset": None, "availableExtent": 0,
        "checkpoint": "NONE", "checkpointOffsets": [], "lastCheckpointEndOffset": None,
        "diagnostics": [],
    }

    def stop(diagnostic: str, start: int) -> dict:
        out["suffixClass"] = DIAGNOSTIC_TAIL_CLASS[diagnostic]
        out["diagnostics"] = [diagnostic]
        out["firstAffectedOffset"] = start
        out["availableExtent"] = len(data) - start
        return out

    if len(data) == 0:
        # The native open path treats an empty WAL as absent: nothing to replay, no failure.
        return out
    if len(data) < 17:
        return stop("TRUNCATED_HEADER", 0)
    enable_checksums = data[16] != 0
    out["header"] = {"databaseId": data[0:16].hex(), "checksumsEnabled": enable_checksums}
    if len(data) < 25:
        return stop("TRUNCATED_HEADER", 0)
    if enable_checksums and int.from_bytes(data[17:25], "little") != checksum(data[0:17]):
        return stop("CHECKSUM_MISMATCH", 0)
    # Checksum-disabled files have no header checksum word: records start at 17.
    pos = 25 if enable_checksums else 17
    while pos < len(data):
        start = pos
        if len(data) - pos < 8:
            return stop("TRUNCATED_FRAME", start)
        payload_len = int.from_bytes(data[pos:pos + 8], "little")
        body_start = pos + 8
        if payload_len >= 1 << 63:
            return stop("IMPOSSIBLE_RECORD_LENGTH", start)
        if len(data) - body_start < payload_len:
            return stop("TRUNCATED_FRAME", start)
        payload = data[body_start:body_start + payload_len]
        after_body = body_start + payload_len
        checksum_valid = True
        end = after_body
        if enable_checksums:
            if len(data) - after_body < 8:
                return stop("TRUNCATED_CHECKSUM", start)
            stored = int.from_bytes(data[after_body:after_body + 8], "little")
            checksum_valid = stored == checksum(data[pos:after_body])
            end = after_body + 8
        type_code = payload[0] if payload else -1
        type_name = TYPE_NAMES.get(type_code, f"UNKNOWN({type_code})")
        record = {
            "startOffset": start, "endOffset": end, "framedLength": end - start,
            "payloadStart": body_start, "payloadEnd": after_body,
            "type": type_name, "typeCode": type_code, "checksumValid": checksum_valid,
        }
        out["records"].append(record)
        if not checksum_valid:
            return stop("CHECKSUM_MISMATCH", start)
        if type_code not in TYPE_NAMES:
            return stop("UNKNOWN_RECORD_TYPE", start)
        if type_name in OPAQUE_BODY_TYPES:
            # Design Decision 6: eight zero bytes are the main-catalog trailer; a non-empty
            # name cannot end in eight zero bytes because native rejects NUL in names.
            if payload_len < 1 + 8:
                return stop("MALFORMED_PAYLOAD", start)
            if payload[-8:] != MAIN_CATALOG_TRAILER:
                return stop("UNSUPPORTED_ATTACHED_CATALOG", start)
            body_end = payload_len - 8
            record.update({"bodyEnd": body_start + body_end, "trailerPresent": True,
                           "ownerCatalogName": "",
                           "opaqueBody": {"start": body_start + 1,
                                          "end": body_start + body_end}})
        else:
            try:
                fields, body_end = decode_body(type_name, payload)
            except PayloadError:
                return stop("MALFORMED_PAYLOAD", start)
            diagnostic, present, owner = read_owner_trailer(payload, body_end)
            if diagnostic is not None:
                return stop(diagnostic, start)
            record.update({"bodyEnd": body_start + body_end, "trailerPresent": present,
                           "ownerCatalogName": owner})
            if fields:
                record["fields"] = fields
        if type_name == "COMMIT":
            out["lastCommitEndOffset"] = end
            out["replayBoundaryOffset"] = end
        if type_name == "CHECKPOINT":
            version = record["fields"]["bundleFormatVersion"]
            if version > CHECKPOINT_BUNDLE_FORMAT_VERSION:
                return stop("UNSUPPORTED_CHECKPOINT_FORMAT", start)
            out["checkpointOffsets"].append(start)
            out["lastCheckpointEndOffset"] = end
            out["replayBoundaryOffset"] = end
        pos = end
    if out["checkpointOffsets"]:
        last = out["records"][-1]["type"]
        out["checkpoint"] = "FINAL" if last == "CHECKPOINT" else "MID_FILE"
    boundary = out["replayBoundaryOffset"]
    if out["records"] and boundary != len(data):
        out["suffixClass"] = "UNCOMMITTED"
        out["firstAffectedOffset"] = boundary
        out["availableExtent"] = len(data) - boundary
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


def require_clean_frames(wal_bytes: bytes, *, paired_database: Path | bytes,
                         required_types: set[str] | None = None,
                         expected_types: list[str] | None = None,
                         checksums_enabled: bool = True,
                         checkpoint: str = "NONE",
                         suffix_class: str = "CLEAN",
                         diagnostics: list[str] | None = None) -> dict:
    """Validate a captured WAL before it may enter the corpus."""
    db_bytes = paired_database.read_bytes() if isinstance(paired_database, Path) \
        else paired_database
    expected_id = db_bytes[28:44].hex()
    info = inspect_wal(wal_bytes)
    if info["header"] is None or info["header"]["databaseId"] != expected_id:
        raise RuntimeError("captured WAL header does not match its paired database")
    if info["header"]["checksumsEnabled"] != checksums_enabled:
        raise RuntimeError(f"captured WAL checksum flag is not {checksums_enabled}")
    if info["suffixClass"] != suffix_class or info["diagnostics"] != (diagnostics or []):
        raise RuntimeError(f"captured WAL tail is {info['suffixClass']} {info['diagnostics']}, "
                           f"expected {suffix_class} {diagnostics or []}")
    if suffix_class == "CLEAN" and info["replayBoundaryOffset"] != len(wal_bytes):
        raise RuntimeError("captured WAL does not end at its replay boundary")
    types = [record["type"] for record in info["records"]]
    if expected_types is not None and types != expected_types:
        raise RuntimeError(f"captured WAL record sequence {types} != expected {expected_types}")
    if required_types is not None and not required_types <= set(types):
        raise RuntimeError(f"captured WAL misses required record types: "
                           f"{required_types - set(types)}")
    if info["checkpoint"] != checkpoint:
        raise RuntimeError(f"captured WAL checkpoint class {info['checkpoint']} != {checkpoint}")
    return info


def capture_parent(workdir: Path, name: str, db_bytes: bytes, statements: list[str],
                   **validation) -> tuple[bytes, dict]:
    """Capture an oracle WAL through the CLI with up to CAPTURE_ATTEMPTS tries."""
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

# --- liblbug capture (two connections in one process) ------------------------

LIBLBUG_TIMEOUT = 180
SCRATCH_DB_NAME = "db"


def liblbug_worker(spec_path: str) -> int:
    """Run statements on two connections of one released-liblbug database, then _exit.

    Runs in a child process: os._exit skips Database destruction, so no close-time checkpoint
    retires the active WAL (the liblbug analogue of SIGKILL on the CLI). ctypes is imported
    only here, never on the --check path.
    """
    import ctypes
    sys.path.insert(0, str(REPO / "tools"))
    import lbug_oracle

    spec = json.loads(Path(spec_path).read_text())

    class Config(ctypes.Structure):
        # lbug_system_config from lbug.h at v0.22.1 (non-Apple layout), all members.
        _fields_ = [
            ("buffer_pool_size", ctypes.c_uint64), ("max_num_threads", ctypes.c_uint64),
            ("enable_compression", ctypes.c_bool), ("read_only", ctypes.c_bool),
            ("max_db_size", ctypes.c_uint64), ("auto_checkpoint", ctypes.c_bool),
            ("checkpoint_threshold", ctypes.c_uint64),
            ("throw_on_wal_replay_failure", ctypes.c_bool),
            ("enable_checksums", ctypes.c_bool), ("enable_multi_writes", ctypes.c_bool),
            ("enable_default_hash_index", ctypes.c_bool),
            ("physical_plan_pool_per_thread", ctypes.c_uint64),
        ]

    class Handle(ctypes.Structure):
        _fields_ = [("pointer", ctypes.c_void_p)]

    class QueryResult(ctypes.Structure):
        _fields_ = [("result", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]

    library = lbug_oracle.oracle_library()
    lib = ctypes.CDLL(str(library))
    lib.lbug_default_system_config.restype = Config
    lib.lbug_get_version.restype = ctypes.c_void_p
    lib.lbug_query_result_is_success.restype = ctypes.c_bool
    lib.lbug_query_result_get_error_message.restype = ctypes.c_void_p
    reported = ctypes.string_at(lib.lbug_get_version()).decode()
    log = {"library": str(library.relative_to(REPO)), "reportedVersion": reported,
           "statements": []}
    result_path = Path(spec["resultPath"])
    if reported != lbug_oracle.ORACLE_ASSET["reportedVersion"]:
        log["error"] = f"liblbug reports {reported!r}"
        result_path.write_text(json.dumps(log))
        os._exit(2)
    config = lib.lbug_default_system_config()
    config.buffer_pool_size = 256 << 20
    config.max_num_threads = 1
    config.max_db_size = 1 << 32
    config.auto_checkpoint = False
    config.enable_checksums = spec["enableChecksums"]
    database = Handle()
    connections = {"A": Handle(), "B": Handle()}
    if lib.lbug_database_init(spec["dbPath"].encode(), config, ctypes.byref(database)) != 0:
        log["error"] = "lbug_database_init failed"
        result_path.write_text(json.dumps(log))
        os._exit(2)
    for handle in connections.values():
        if lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(handle)) != 0:
            log["error"] = "lbug_connection_init failed"
            result_path.write_text(json.dumps(log))
            os._exit(2)
    for connection, statement in spec["statements"]:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connections[connection]), statement.encode(),
                                  ctypes.byref(result))
        ok = lib.lbug_query_result_is_success(ctypes.byref(result))
        entry = {"connection": connection, "statement": statement, "ok": ok}
        if not ok:
            entry["error"] = ctypes.string_at(
                lib.lbug_query_result_get_error_message(ctypes.byref(result))).decode()
        log["statements"].append(entry)
        if not ok:
            result_path.write_text(json.dumps(log))
            os._exit(2)
    result_path.write_text(json.dumps(log))
    os._exit(0)


def capture_liblbug(workdir: Path, name: str, db_bytes: bytes,
                    statements: list[tuple[str, str]], *,
                    enable_checksums: bool = True) -> dict[str, bytes]:
    """Run a liblbug worker on a scratch copy; return every file it leaves, keyed by suffix.

    The key "" is the database file itself; ".wal", ".pinned.tmp", ".g1", ... are its siblings.
    """
    sdir = workdir / "liblbug" / name
    if sdir.exists():
        shutil.rmtree(sdir)
    sdir.mkdir(parents=True)
    db_path = sdir / SCRATCH_DB_NAME
    db_path.write_bytes(db_bytes)
    spec_path = workdir / "liblbug" / f"{name}.spec.json"
    result_path = workdir / "liblbug" / f"{name}.result.json"
    spec_path.write_text(json.dumps({
        "dbPath": str(db_path), "statements": statements, "enableChecksums": enable_checksums,
        "resultPath": str(result_path),
    }))
    completed = subprocess.run(
        [sys.executable, "-I", str(Path(__file__).resolve()), "--liblbug-worker",
         str(spec_path)], capture_output=True, text=True, timeout=LIBLBUG_TIMEOUT)
    log = json.loads(result_path.read_text()) if result_path.is_file() else {}
    if completed.returncode != 0 or "error" in log or \
            any(not entry["ok"] for entry in log.get("statements", [])):
        die(f"liblbug capture {name} failed (rc={completed.returncode}): {log}\n"
            f"{completed.stderr[-2000:]}")
    files = {}
    for path in sorted(sdir.iterdir()):
        if not path.name.startswith(SCRATCH_DB_NAME):
            die(f"liblbug capture {name} left an unexpected file {path.name}")
        files[path.name[len(SCRATCH_DB_NAME):]] = path.read_bytes()
    if ".wal" not in files:
        die(f"liblbug capture {name} produced no active WAL")
    return files

# --- native verification -----------------------------------------------------

READ_ONLY_REFUSAL_MESSAGE = ("Cannot open database in read-only mode while checkpoint "
                             "recovery is pending.")


def run_oracle(workdir: Path, name: str, db_bytes: bytes, statements: list[str],
               *, wal: bytes | None = None, wal_suffix: str = ".wal",
               sidecars: dict[str, bytes] | None = None,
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
    for suffix, data in (sidecars or {}).items():
        Path(f"{db_path}{suffix}").write_bytes(data)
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
                  query: str | list[str], expect_visible: list[str],
                  expect_absent: list[str] = (),
                  sidecars: dict[str, bytes] | None = None) -> dict:
    """Replay a WAL through the oracle and check which values appear in the query output."""
    queries = [query] if isinstance(query, str) else query
    text = run_oracle(workdir / "verify", name, db_bytes, queries, wal=wal, sidecars=sidecars)
    visible = [value for value in expect_visible if value in text]
    absent = [value for value in expect_absent if value in text]
    clean = "Error" not in text and "error" not in text.lower()
    if visible != list(expect_visible) or absent or not clean:
        die(f"oracle replay verification failed for {name}: "
            f"visible={visible} unexpected={absent} clean={clean}\n{text[-2000:]}")
    sidecar_note = f" with sidecars {sorted(sidecars)}" if sidecars else ""
    return {
        "method": "oracle-replay",
        "command": f"lbug <scratch>/{name} -p <scratch>/{name}/hist{sidecar_note}  "
                   f"# stdin: {' '.join(queries)!r} then :quit",
        "outcome": f"replay clean; {', '.join(expect_visible)} visible in query result"
                   + (f"; {', '.join(expect_absent)} absent" if expect_absent else ""),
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
                   "throwIfReadOnlyCheckpointState, wal_replayer.cpp)",
    }


def verify_recorded_boundary(workdir: Path, name: str, db_bytes: bytes, wal: bytes,
                             expect_fragment: str,
                             sidecars: dict[str, bytes] | None = None) -> dict:
    """Record a deterministic native failure during WAL replay."""
    text = run_oracle(workdir / "verify", name, db_bytes, [], wal=wal, sidecars=sidecars)
    if expect_fragment not in text:
        die(f"expected native diagnostic fragment {expect_fragment!r} not produced for "
            f"{name}; captured:\n{text[-2000:]}")
    diagnostic = [line for line in text.splitlines() if expect_fragment in line][0]
    diagnostic = diagnostic.replace(str(workdir / "verify"), "<scratch>")
    return {
        "method": "recorded-boundary",
        "command": f"lbug <scratch>/{name} -p <scratch>/{name}/hist   # replay fails at open",
        "outcome": f"recorded native recovery boundary: {diagnostic.strip()!r}",
    }

# --- corpus construction -----------------------------------------------------

CHECKSUM_REPLAY_QUERY = "MATCH (p:Person) RETURN p.name ORDER BY p.name;"
NODE_UPDATE_QUERY = "MATCH (p:Person) RETURN p.name, p.age ORDER BY p.name;"
SEQUENCE_REPLAY_QUERY = "RETURN nextval('seq1') + 1000 AS probe;"
TABLE_INFO_QUERY = "CALL table_info('Person') RETURN *;"
GRAPH_REPLAY_QUERIES = ["USE GRAPH g1;", "MATCH (t:T) RETURN t.id + 1000 AS probe;"]
LOAD_EXTENSION_BOUNDARY_FRAGMENT = "Failed to load library: lbug4j_w0_probe.so"
OWNER_OVERFLOW_FRAGMENT = "Owner catalog name length overflows the record boundary."
OWNER_NUL_FRAGMENT = "Owner catalog name contains a null byte."
OWNER_TRAILING_FRAGMENT = "Trailing bytes after the owner catalog name."
CHECKPOINT_VERSION_FRAGMENT = "unsupported checkpoint format version 3"

# Statements of the liblbug captures: (connection, statement). Connection A holds a read
# transaction open so every CHECKPOINT on B is pinned: no rotation, the CHECKPOINT record
# stays in the active WAL (checkpointer.cpp beginCheckpoint/finishCheckpoint, pinWAL).
PIN_READER = [("A", "BEGIN TRANSACTION READ ONLY;"), ("A", "MATCH (p:Person) RETURN count(*);")]
LIBLBUG_CAPTURES = {
    "pinned-checkpoint": ("small", PIN_READER + [
        ("B", "CREATE (:Person {name: 'Eve', age: 29});"),
        ("B", "CHECKPOINT;"),
        ("B", "CREATE (:Person {name: 'Gus', age: 31});"),
    ]),
    "pinned-checkpoint-multi": ("small", PIN_READER + [
        ("B", "CREATE (:Person {name: 'Eve', age: 29});"),
        ("B", "CHECKPOINT;"),
        ("B", "CREATE (:Person {name: 'Fay', age: 30});"),
        ("B", "CHECKPOINT;"),
        ("B", "CHECKPOINT;"),
        ("B", "CREATE (:Person {name: 'Gus', age: 31});"),
    ]),
    "pinned-checkpoint-final": ("small", PIN_READER + [
        ("B", "CREATE (:Person {name: 'Eve', age: 29});"),
        ("B", "CHECKPOINT;"),
    ]),
    "alter-table": ("multi", [
        ("B", "CREATE NODE TABLE Tag(name STRING, PRIMARY KEY(name));"),
        ("B", "ALTER TABLE Knows ADD FROM Person TO Tag;"),
        ("B", "ALTER TABLE Person ADD nick STRING DEFAULT 'n';"),
    ]),
    "attached-catalog-ddl": ("small", [
        ("B", "CREATE GRAPH g1;"),
        ("B", "USE GRAPH g1;"),
        ("B", "CREATE NODE TABLE T(id INT64, PRIMARY KEY(id));"),
        ("B", "CREATE (:T {id: 7});"),
    ]),
    "attached-catalog-insert": ("small", [
        ("B", "CREATE GRAPH g1;"),
        ("B", "USE GRAPH g1;"),
        ("B", "CREATE NODE TABLE T(id INT64, PRIMARY KEY(id));"),
        ("B", "CHECKPOINT;"),
        ("B", "CREATE (:T {id: 7});"),
    ]),
    "insert-single-tx-nosum": ("small", [
        ("B", "CREATE (:Person {name: 'Eve', age: 29});"),
    ]),
}
# Captures whose post-capture database files (main file plus sidecars) are committed as the
# WAL's paired database: a pinned checkpoint already applied its pages to the main file, and a
# graph owns a sibling database file.
PAIRED_DIRECTORIES = {
    "pinned-checkpoint", "pinned-checkpoint-multi", "pinned-checkpoint-final",
    "attached-catalog-ddl", "attached-catalog-insert",
}
PAIRED_MAIN_FILE = "database"


def paired_rel(case: str, suffix: str = "") -> str:
    return f"paired/{case}/{PAIRED_MAIN_FILE}{suffix}"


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
    if info["diagnostics"]:
        die("strip_checksum_words expects a parent without diagnostics")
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


def replace_frame_payload(data: bytes, record: dict, payload: bytes) -> bytes:
    """Replace one checksum-enabled frame with a new payload; length and checksum recomputed.

    Later frames move as a whole; a WAL holds no absolute offsets, so they stay valid.
    """
    return data[:record["startOffset"]] + frame_payload(payload) + data[record["endOffset"]:]


def record_payload(data: bytes, record: dict) -> bytes:
    return data[record["payloadStart"]:record["payloadEnd"]]


def remainder_name(r: int) -> tuple[str, int]:
    """Unique crafted row name whose frame content length is congruent to r mod 8.

    Frame content = 8-byte length prefix + body + 8-byte main-catalog trailer; body = 22 fixed
    + STRING vector (28 + name length: 3+8+1 + value 3+1+4+8) + INT64 vector (28) = 78 + name
    length, so the content length = 94 + name length and 94 % 8 == 6; a 2-byte 'R<r>' base
    plus k = r 'x' padding gives (8 + payload) % 8 == r.
    """
    base = f"R{r}"
    return base + "x" * r, r


def verify_remainder_layout(r: int, name: str) -> None:
    payload = body_table_insertion(0, 1, name, 90 + r) + MAIN_CATALOG_TRAILER
    if (8 + len(payload)) % 8 != r:
        die(f"remainder-{r}: crafted frame content length % 8 != {r}")


def only_record(records: list[dict], type_name: str, index: int = 0) -> dict:
    matches = [record for record in records if record["type"] == type_name]
    if len(matches) <= index:
        die(f"expected at least {index + 1} {type_name} record(s)")
    return matches[index]


def derive_all(parent_bytes: dict, parent_info: dict) -> dict:
    """Pure derivations: every non-oracle fixture is a function of the parents only."""
    derived: dict[str, dict] = {}

    def add(rel: str, data: bytes, *, origin: str, parent: str | None = None,
            derivation: str | None = None, checksum_mode: str = "enabled",
            paired: str | None = None, sidecars: list[str] | None = None) -> None:
        derived[rel] = {
            "bytes": data, "origin": origin, "parent": parent,
            "derivation": derivation, "checksumMode": checksum_mode,
            "pairedDatabase": paired, "pairedSidecars": sidecars or [],
        }

    def add_oracle(rel: str, name: str, origin: str, paired: str,
                   sidecars: list[str] | None = None) -> None:
        add(rel, parent_bytes[name], origin=origin, paired=paired, sidecars=sidecars)

    small_db = "../databases/fixture-db"
    multi_db = "../databases/fixture-db-multi"
    insert = parent_bytes["insert-single-tx"]
    mixed = parent_bytes["multi-tx-mixed"]
    insert_records = parent_info["insert-single-tx"]["records"]
    mixed_records = parent_info["multi-tx-mixed"]["records"]
    insertion = only_record(insert_records, "TABLE_INSERTION")
    commit_frame = insert_records[-1]

    add_oracle("enabled/insert-single-tx.wal", "insert-single-tx", "oracle-session", small_db)
    add_oracle("enabled/multi-tx-mixed.wal", "multi-tx-mixed", "oracle-session", multi_db)
    add_oracle("enabled/node-update.wal", "node-update", "oracle-session", multi_db)
    add_oracle("enabled/update-sequence-named.wal", "update-sequence-named", "oracle-session",
               multi_db)
    add_oracle("enabled/alter-table.wal", "alter-table", "oracle-liblbug", multi_db)
    for case in sorted(PAIRED_DIRECTORIES):
        sidecars = [paired_rel(case, suffix) for suffix in
                    sorted(parent_bytes[f"{case}:files"]) if suffix not in ("", ".wal")]
        add_oracle(f"enabled/{case}.wal", case, "oracle-liblbug", paired_rel(case), sidecars)

    add("enabled/copy-table-appended.wal",
        insert + frames([body_begin(), body_copy_table(0), body_commit()]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="appended frames [BEGIN, COPY_TABLE(tableID=0), COMMIT], each with the "
                   "main-catalog owner trailer, with port-computed checksums (native replay of "
                   "COPY_TABLE_RECORD is a no-op at v0.22.1)",
        paired=small_db)
    add("enabled/load-extension-appended.wal",
        insert + frames([body_begin(), body_load_extension("lbug4j_w0_probe.so"),
                         body_commit()]),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="appended frames [BEGIN, LOAD_EXTENSION(path='lbug4j_w0_probe.so'), COMMIT] "
                   "with main-catalog owner trailers and port-computed checksums",
        paired=small_db)
    add("enabled/create-index.wal",
        insert + frames([body_begin(), body_create_index(), body_commit()]),
        origin="constructed", parent="enabled/insert-single-tx.wal",
        derivation="appended [BEGIN, CREATE_INDEX_RECORD, COMMIT] per the pinned "
                   "CatalogEntry/IndexCatalogEntry/IndexInfo grammar with main-catalog owner "
                   "trailers; opaque to the W0 inspector and accepted by pinned native replay",
        paired=small_db)

    named = parent_bytes["update-sequence-named"]
    named_record = only_record(parent_info["update-sequence-named"]["records"],
                               "UPDATE_SEQUENCE_NAMED")
    fields = named_record["fields"]
    add("enabled/update-sequence-legacy.wal",
        replace_frame_payload(named, named_record,
                              body_update_sequence(fields["sequenceID"], fields["kCount"])
                              + MAIN_CATALOG_TRAILER),
        origin="derived", parent="enabled/update-sequence-named.wal",
        derivation=f"the UPDATE_SEQUENCE_NAMED (19) frame at offset "
                   f"{named_record['startOffset']} replaced by an UPDATE_SEQUENCE (18) frame "
                   f"with the same sequenceID={fields['sequenceID']} and "
                   f"kCount={fields['kCount']} and the main-catalog trailer; length and checksum "
                   f"recomputed. v0.22.1 writers no longer emit type 18, but its reader and "
                   f"replay still accept it (update_sequence_record.cpp, "
                   f"update_sequence_record_replay.cpp)",
        paired=multi_db)

    for r in range(8):
        name, k = remainder_name(r)
        verify_remainder_layout(r, name)
        add(f"enabled/remainder-{r}.wal", insert + insert_transaction(0, name, 90 + r),
            origin="constructed", parent="enabled/insert-single-tx.wal",
            derivation=f"appended [BEGIN, TABLE_INSERTION(name='{name}', age={90 + r}), COMMIT] "
                       f"with main-catalog owner trailers; name padded with {k} 'x' so the "
                       f"crafted frame's 8+payload bytes are congruent to {r} mod 8",
            paired=small_db)

    last_commit = mixed_records[-1]
    if last_commit["type"] != "COMMIT":
        die("multi-tx-mixed must end with a COMMIT frame to derive uncommitted-tail")
    add("enabled/uncommitted-tail.wal", mixed[:last_commit["startOffset"]],
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation=f"truncated at offset {last_commit['startOffset']} to drop exactly the final "
                   f"COMMIT frame",
        paired=multi_db)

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

    # Owner-catalog trailer negatives and the absent-trailer positive, all on the
    # TABLE_INSERTION frame of insert-single-tx (body ends at bodyEnd, trailer = 8 zero bytes).
    insertion_payload = record_payload(insert, insertion)
    insertion_body = insertion_payload[:insertion["bodyEnd"] - insertion["payloadStart"]]
    if insertion_payload[len(insertion_body):] != MAIN_CATALOG_TRAILER:
        die("insert-single-tx TABLE_INSERTION must end with the main-catalog trailer")
    trailer_at = insertion["bodyEnd"]
    add("enabled/owner-trailer-absent.wal",
        replace_frame_payload(insert, insertion, insertion_body),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"the 8-byte main-catalog trailer of the TABLE_INSERTION frame (offsets "
                   f"{trailer_at}..{trailer_at + 8}) removed, so the frame ends right after the "
                   f"body; length prefix and checksum recomputed",
        paired=small_db)
    add("enabled/owner-trailer-overflow.wal",
        replace_frame_payload(insert, insertion, insertion_body + u64(9)),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"the TABLE_INSERTION owner-name length u64 at offset {trailer_at} set to 9 "
                   f"while no name byte remains in the frame; checksum recomputed",
        paired=small_db)
    add("enabled/owner-trailer-nul.wal",
        replace_frame_payload(insert, insertion, insertion_body + u64(2) + b"g\x00"),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"the TABLE_INSERTION trailer at offset {trailer_at} replaced by the 2-byte "
                   f"owner name 'g\\x00' (u64 2 + 67 00); length prefix and checksum recomputed",
        paired=small_db)
    add("enabled/owner-trailer-trailing.wal",
        replace_frame_payload(insert, insertion, insertion_payload + b"\x01"),
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation=f"one byte 0x01 appended inside the TABLE_INSERTION frame after its empty "
                   f"owner name (offset {insertion['payloadEnd']}); length prefix and checksum "
                   f"recomputed",
        paired=small_db)

    alter = parent_bytes["alter-table"]
    alter_property = only_record(parent_info["alter-table"]["records"], "ALTER_TABLE_ENTRY", 1)
    alter_payload = record_payload(alter, alter_property)
    add("enabled/attached-catalog-alter.wal",
        replace_frame_payload(alter, alter_property, alter_payload[:-8] + string("g1")),
        origin="derived", parent="enabled/alter-table.wal",
        derivation=f"the main-catalog trailer of the second ALTER_TABLE_ENTRY frame (ADD "
                   f"PROPERTY, offset {alter_property['startOffset']}) replaced by the "
                   f"well-formed owner name 'g1' (u64 2 + 67 31), so its last eight bytes are "
                   f"not zero; length prefix and checksum recomputed",
        paired=multi_db)

    final = parent_bytes["pinned-checkpoint-final"]
    final_checkpoint = parent_info["pinned-checkpoint-final"]["records"][-1]
    add("enabled/checkpoint-version-3.wal",
        replace_frame_payload(final, final_checkpoint,
                              body_checkpoint(3) + MAIN_CATALOG_TRAILER),
        origin="derived", parent="enabled/pinned-checkpoint-final.wal",
        derivation=f"bundleFormatVersion u64 of the final CHECKPOINT frame (offset "
                   f"{final_checkpoint['payloadStart'] + 1}) set from 2 to 3; checksum "
                   f"recomputed",
        paired=paired_rel("pinned-checkpoint-final"),
        sidecars=[paired_rel("pinned-checkpoint-final", ".pinned.tmp")])

    add("enabled/frozen/checkpoint-final.wal.checkpoint", mixed + frame(body_checkpoint()),
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation="one CHECKPOINT frame (bundleFormatVersion 2, main-catalog trailer) appended "
                   "after the final COMMIT frame, as WAL::logAndFlushCheckpoint writes it into "
                   "the frozen WAL; frozen-WAL name",
        paired=multi_db)
    add("enabled/frozen/interrupted-no-checkpoint.wal.checkpoint", mixed,
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation="multi-tx-mixed bytes verbatim under the frozen-WAL name (last frame COMMIT; "
                   "an interrupted checkpoint that never wrote its CHECKPOINT record)",
        paired=multi_db)

    nosum_insert = strip_checksum_words(insert)
    if nosum_insert != parent_bytes["insert-single-tx-nosum"]:
        die("checksum-word stripping disagrees with the native checksum-disabled capture")
    add("disabled/insert-single-tx-nosum.wal", nosum_insert,
        origin="derived", parent="enabled/insert-single-tx.wal",
        derivation="all 4 stored checksum words removed (header + 3 record frames); header "
                   "checksums-enabled flag set to 0",
        checksum_mode="disabled", paired=small_db)
    nosum_mixed = strip_checksum_words(mixed)
    add("disabled/multi-tx-mixed-nosum.wal", nosum_mixed,
        origin="derived", parent="enabled/multi-tx-mixed.wal",
        derivation=f"all stored checksum words removed (header + {len(mixed_records)} record "
                   f"frames); header checksums-enabled flag set to 0",
        checksum_mode="disabled", paired=multi_db)

    for source, target in [
        ("enabled/copy-table-appended.wal", "disabled/copy-table-nosum.wal"),
        ("enabled/create-index.wal", "disabled/create-index-nosum.wal"),
        ("enabled/load-extension-appended.wal", "disabled/load-extension-nosum.wal"),
        ("enabled/update-sequence-named.wal", "disabled/update-sequence-named-nosum.wal"),
        ("enabled/update-sequence-legacy.wal", "disabled/update-sequence-legacy-nosum.wal"),
        ("enabled/alter-table.wal", "disabled/alter-table-nosum.wal"),
        ("enabled/pinned-checkpoint-multi.wal", "disabled/pinned-checkpoint-multi-nosum.wal"),
        ("enabled/frozen/checkpoint-final.wal.checkpoint",
         "disabled/checkpoint-final-nosum.wal.checkpoint"),
    ]:
        add(target, strip_checksum_words(derived[source]["bytes"]),
            origin="derived", parent=source,
            derivation="all stored checksum words removed and the header checksums-enabled "
                       "flag set to 0; preserves the parent's record payload bytes",
            checksum_mode="disabled", paired=derived[source]["pairedDatabase"],
            sidecars=derived[source]["pairedSidecars"])

    nosum_insertion = only_record(inspect_wal(nosum_mixed)["records"], "TABLE_INSERTION")
    add("disabled/torn-frame-nosum.wal", nosum_mixed[:nosum_insertion["payloadStart"] + 10],
        origin="derived", parent="disabled/multi-tx-mixed-nosum.wal",
        derivation=f"truncated 10 bytes into the TABLE_INSERTION body of the checksum-disabled "
                   f"multi-tx-mixed (body starts at {nosum_insertion['payloadStart']})",
        checksum_mode="disabled", paired=multi_db)

    add("disabled/empty.wal", b"", origin="empty", checksum_mode="disabled")
    return derived


def build_corpus(workdir: Path) -> tuple[dict, dict]:
    """Capture parents, derive fixtures deterministically, verify natively."""
    small = DB_SMALL.read_bytes()
    multi = DB_MULTI.read_bytes()
    databases = {"small": small, "multi": multi}

    print("capturing oracle CLI parent sessions ...", flush=True)
    parent_bytes: dict = {}
    parent_info: dict = {}
    specs = {
        "insert-single-tx": (small, DB_SMALL,
                             ["CREATE (:Person {name: 'Eve', age: 29});"],
                             {"expected_types": ["BEGIN_TRANSACTION", "TABLE_INSERTION",
                                                 "COMMIT"]}),
        "multi-tx-mixed": (multi, DB_MULTI, MULTI_STATEMENTS,
                           {"required_types": {
                               "BEGIN_TRANSACTION", "COMMIT", "TABLE_INSERTION",
                               "NODE_UPDATE", "CREATE_CATALOG_ENTRY", "DROP_CATALOG_ENTRY",
                               "ALTER_TABLE_ENTRY", "UPDATE_SEQUENCE_NAMED", "NODE_DELETION",
                               "REL_DETACH_DELETE", "REL_DELETION", "REL_UPDATE"}}),
        "node-update": (multi, DB_MULTI,
                        ["MATCH (p:Person {name: 'P00'}) SET p.age = 99;"],
                        {"expected_types": ["BEGIN_TRANSACTION", "NODE_UPDATE", "COMMIT"]}),
        "update-sequence-named": (multi, DB_MULTI,
                                  ["CREATE SEQUENCE seq1;", "RETURN nextval('seq1');"],
                                  {"required_types": {"UPDATE_SEQUENCE_NAMED"}}),
    }
    for name, (db_bytes, paired, statements, validation) in specs.items():
        wal_bytes, info = capture_parent(workdir, name, db_bytes, statements,
                                         paired_database=paired, **validation)
        parent_bytes[name] = wal_bytes
        parent_info[name] = info

    print("capturing liblbug parent sessions ...", flush=True)
    liblbug_validation = {
        "pinned-checkpoint": {"checkpoint": "MID_FILE"},
        "pinned-checkpoint-multi": {"checkpoint": "MID_FILE"},
        "pinned-checkpoint-final": {"checkpoint": "FINAL"},
        "alter-table": {"expected_types": ["BEGIN_TRANSACTION", "CREATE_CATALOG_ENTRY",
                                           "COMMIT", "BEGIN_TRANSACTION", "ALTER_TABLE_ENTRY",
                                           "COMMIT", "BEGIN_TRANSACTION", "ALTER_TABLE_ENTRY",
                                           "COMMIT"]},
        "attached-catalog-ddl": {"suffix_class": "UNSUPPORTED",
                                 "diagnostics": ["UNSUPPORTED_ATTACHED_CATALOG"]},
        "attached-catalog-insert": {"expected_types": ["BEGIN_TRANSACTION", "TABLE_INSERTION",
                                                       "COMMIT"]},
        "insert-single-tx-nosum": {"checksums_enabled": False,
                                   "expected_types": ["BEGIN_TRANSACTION", "TABLE_INSERTION",
                                                      "COMMIT"]},
    }
    for name, (db_key, statements) in LIBLBUG_CAPTURES.items():
        files = capture_liblbug(workdir, name, databases[db_key], statements,
                                enable_checksums=not name.endswith("-nosum"))
        paired_db = files[""] if name in PAIRED_DIRECTORIES else databases[db_key]
        if name not in PAIRED_DIRECTORIES and files[""] != databases[db_key]:
            die(f"liblbug capture {name} changed its database file; it needs a paired copy")
        try:
            info = require_clean_frames(files[".wal"], paired_database=paired_db,
                                        **liblbug_validation[name])
        except RuntimeError as error:
            die(f"liblbug capture {name}: {error}")
        parent_bytes[name] = files[".wal"]
        parent_bytes[f"{name}:files"] = files
        parent_info[name] = info

    checkpoints = {name: len(parent_info[name]["checkpointOffsets"])
                   for name in ("pinned-checkpoint", "pinned-checkpoint-multi",
                                "pinned-checkpoint-final")}
    if checkpoints != {"pinned-checkpoint": 1, "pinned-checkpoint-multi": 3,
                       "pinned-checkpoint-final": 1}:
        die(f"pinned captures hold unexpected checkpoint counts: {checkpoints}")
    for name in ("pinned-checkpoint", "pinned-checkpoint-multi", "pinned-checkpoint-final"):
        if parent_bytes[f"{name}:files"].get(".pinned.tmp") != b"\x01":
            die(f"{name}: the pinned-checkpoint marker is missing or not the byte 01")
    ddl = parent_bytes["attached-catalog-ddl"]
    ddl_record = parent_info["attached-catalog-ddl"]["records"][-1]
    if ddl_record["type"] != "CREATE_CATALOG_ENTRY" or \
            not record_payload(ddl, ddl_record).endswith(string("g1")):
        die("attached-catalog-ddl must stop at a CREATE_CATALOG_ENTRY owned by graph g1")
    attached = only_record(parent_info["attached-catalog-insert"]["records"], "TABLE_INSERTION")
    if attached["ownerCatalogName"] != "g1":
        die("attached-catalog-insert TABLE_INSERTION is not owned by graph g1")
    alter_records = [record for record in parent_info["alter-table"]["records"]
                     if record["type"] == "ALTER_TABLE_ENTRY"]
    alter_oids = [int.from_bytes(parent_bytes["alter-table"][r["payloadEnd"] - 16:
                                                             r["payloadEnd"] - 8], "little")
                  for r in alter_records]
    if alter_oids[0] == MASK or alter_oids[1] != MASK:
        die(f"alter-table addedRelTableOID values {alter_oids} do not match the native rule")

    # The checksum port must agree with every oracle-written object.
    for name, wal_bytes in parent_bytes.items():
        if name.endswith(":files"):
            continue
        for record in inspect_wal(wal_bytes)["records"]:
            if not record["checksumValid"]:
                die(f"checksum port disagrees with oracle output in {name}")

    print("deriving fixtures ...", flush=True)
    derived = derive_all(parent_bytes, parent_info)
    again = derive_all(parent_bytes, parent_info)
    for rel in derived:
        if derived[rel]["bytes"] != again[rel]["bytes"]:
            die(f"derivation of {rel} is not idempotent")

    paired_files = {}
    for case in sorted(PAIRED_DIRECTORIES):
        for suffix, data in parent_bytes[f"{case}:files"].items():
            if suffix != ".wal":
                paired_files[paired_rel(case, suffix)] = data

    def sidecars_of(case: str) -> dict[str, bytes]:
        return {suffix: data for suffix, data in parent_bytes[f"{case}:files"].items()
                if suffix not in ("", ".wal")}

    def replay_paired(case: str, wal: bytes, queries, visible, absent=()) -> dict:
        return verify_replay(workdir, f"verify-{case}", parent_bytes[f"{case}:files"][""], wal,
                             queries, visible, absent, sidecars=sidecars_of(case))

    print("running native verifications ...", flush=True)
    insert = parent_bytes["insert-single-tx"]
    mixed = parent_bytes["multi-tx-mixed"]
    persons = ["Alice", "Bob", "Carol", "Eve"]
    native = {
        "enabled/insert-single-tx.wal": verify_replay(
            workdir, "verify-insert-single-tx", small, insert, CHECKSUM_REPLAY_QUERY, persons),
        "enabled/multi-tx-mixed.wal": verify_replay(
            workdir, "verify-multi-tx-mixed", multi, mixed, CHECKSUM_REPLAY_QUERY,
            [f"P{i:02d}" for i in range(13) if i != 5], expect_absent=["P05"]),
        "enabled/node-update.wal": verify_replay(
            workdir, "verify-node-update", multi, parent_bytes["node-update"],
            NODE_UPDATE_QUERY, ["99"]),
        "enabled/update-sequence-named.wal": verify_replay(
            workdir, "verify-update-sequence-named", multi,
            parent_bytes["update-sequence-named"], SEQUENCE_REPLAY_QUERY, ["1002"]),
        "enabled/update-sequence-legacy.wal": verify_replay(
            workdir, "verify-update-sequence-legacy", multi,
            derived["enabled/update-sequence-legacy.wal"]["bytes"], SEQUENCE_REPLAY_QUERY,
            ["1002"]),
        "enabled/alter-table.wal": verify_replay(
            workdir, "verify-alter-table", multi, parent_bytes["alter-table"],
            TABLE_INFO_QUERY, ["nick"]),
        "enabled/attached-catalog-alter.wal": verify_replay(
            workdir, "verify-attached-catalog-alter", multi,
            derived["enabled/attached-catalog-alter.wal"]["bytes"], TABLE_INFO_QUERY,
            ["age"], expect_absent=["nick"]),
        "enabled/pinned-checkpoint.wal": replay_paired(
            "pinned-checkpoint", parent_bytes["pinned-checkpoint"], CHECKSUM_REPLAY_QUERY,
            persons + ["Gus"]),
        "enabled/pinned-checkpoint-multi.wal": replay_paired(
            "pinned-checkpoint-multi", parent_bytes["pinned-checkpoint-multi"],
            CHECKSUM_REPLAY_QUERY, persons + ["Fay", "Gus"]),
        "enabled/pinned-checkpoint-final.wal": replay_paired(
            "pinned-checkpoint-final", parent_bytes["pinned-checkpoint-final"],
            CHECKSUM_REPLAY_QUERY, persons),
        "enabled/attached-catalog-insert.wal": replay_paired(
            "attached-catalog-insert", parent_bytes["attached-catalog-insert"],
            GRAPH_REPLAY_QUERIES, ["1007"]),
        "enabled/attached-catalog-ddl.wal": replay_paired(
            "attached-catalog-ddl", parent_bytes["attached-catalog-ddl"],
            GRAPH_REPLAY_QUERIES, ["1007"]),
        "enabled/checkpoint-version-3.wal": verify_recorded_boundary(
            workdir, "verify-checkpoint-version-3",
            parent_bytes["pinned-checkpoint-final:files"][""],
            derived["enabled/checkpoint-version-3.wal"]["bytes"], CHECKPOINT_VERSION_FRAGMENT,
            sidecars=sidecars_of("pinned-checkpoint-final")),
        "enabled/owner-trailer-absent.wal": verify_replay(
            workdir, "verify-owner-trailer-absent", small,
            derived["enabled/owner-trailer-absent.wal"]["bytes"], CHECKSUM_REPLAY_QUERY,
            persons),
        "enabled/owner-trailer-overflow.wal": verify_recorded_boundary(
            workdir, "verify-owner-trailer-overflow", small,
            derived["enabled/owner-trailer-overflow.wal"]["bytes"], OWNER_OVERFLOW_FRAGMENT),
        "enabled/owner-trailer-nul.wal": verify_recorded_boundary(
            workdir, "verify-owner-trailer-nul", small,
            derived["enabled/owner-trailer-nul.wal"]["bytes"], OWNER_NUL_FRAGMENT),
        "enabled/owner-trailer-trailing.wal": verify_recorded_boundary(
            workdir, "verify-owner-trailer-trailing", small,
            derived["enabled/owner-trailer-trailing.wal"]["bytes"], OWNER_TRAILING_FRAGMENT),
        "enabled/copy-table-appended.wal": verify_replay(
            workdir, "verify-copy-table-appended", small,
            derived["enabled/copy-table-appended.wal"]["bytes"], CHECKSUM_REPLAY_QUERY,
            persons),
        "enabled/load-extension-appended.wal": verify_recorded_boundary(
            workdir, "verify-load-extension-appended", small,
            derived["enabled/load-extension-appended.wal"]["bytes"],
            LOAD_EXTENSION_BOUNDARY_FRAGMENT),
        "enabled/create-index.wal": verify_replay(
            workdir, "verify-create-index", small,
            derived["enabled/create-index.wal"]["bytes"], CHECKSUM_REPLAY_QUERY, persons),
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
        "frame-valid record whose type code is not in the v0.22.1 WALRecordType enum")
    native["enabled/impossible-length.wal"] = frame_parse_entry(
        "declared payload length 2^63 exceeds any possible frame")
    native["enabled/malformed-payload.wal"] = frame_parse_entry(
        "frame-valid TABLE_INSERTION whose declared vector count cannot fit the payload")
    native["enabled/frozen/checkpoint-final.wal.checkpoint"] = verify_read_only_refusal(
        workdir, "verify-checkpoint-final", multi,
        derived["enabled/frozen/checkpoint-final.wal.checkpoint"]["bytes"])
    native["enabled/frozen/interrupted-no-checkpoint.wal.checkpoint"] = \
        verify_read_only_refusal(workdir, "verify-interrupted-no-checkpoint", multi, mixed)
    native["disabled/insert-single-tx-nosum.wal"] = {
        "method": "native-capture-equality",
        "command": "liblbug worker with enable_checksums=false: CREATE (:Person {name: 'Eve', "
                   "age: 29}); on a scratch copy of fixture-db",
        "outcome": "the native checksum-disabled WAL is byte-identical to the checksum-stripped "
                   "derivation of enabled/insert-single-tx.wal",
    }
    native["disabled/multi-tx-mixed-nosum.wal"] = frame_parse_entry(
        "checksum-word-free layout identical to the parent's frames")
    for rel in ["disabled/copy-table-nosum.wal", "disabled/create-index-nosum.wal",
                "disabled/load-extension-nosum.wal", "disabled/update-sequence-named-nosum.wal",
                "disabled/update-sequence-legacy-nosum.wal", "disabled/alter-table-nosum.wal",
                "disabled/pinned-checkpoint-multi-nosum.wal",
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
    return corpus, paired_files


# --- manifest -----------------------------------------------------------------

def record_has(fixture_expected: dict, predicate) -> bool:
    return any(predicate(record) for record in fixture_expected["records"])


# Required-coverage checklist of the v0.22.1 grammar: case -> predicate over (rel, expected).
REQUIRED_CASES = {
    "named-sequence-update": lambda rel, e: record_has(
        e, lambda r: r["type"] == "UPDATE_SEQUENCE_NAMED"),
    "legacy-sequence-update": lambda rel, e: record_has(
        e, lambda r: r["type"] == "UPDATE_SEQUENCE"),
    "alter-table-entry": lambda rel, e: record_has(
        e, lambda r: r["type"] == "ALTER_TABLE_ENTRY"),
    "checkpoint-bundle-version-2": lambda rel, e: record_has(
        e, lambda r: r["type"] == "CHECKPOINT"
        and r["fields"]["bundleFormatVersion"] == CHECKPOINT_BUNDLE_FORMAT_VERSION),
    "checkpoint-mid-file": lambda rel, e: e["checkpoint"] == "MID_FILE",
    "checkpoint-several-markers": lambda rel, e: len(e["checkpointOffsets"]) >= 2,
    "checkpoint-final-active-wal": lambda rel, e: e["checkpoint"] == "FINAL"
    and rel.endswith(".wal"),
    "checkpoint-final-frozen-wal": lambda rel, e: e["checkpoint"] == "FINAL"
    and rel.endswith(".wal.checkpoint"),
    "owner-trailer-main-catalog": lambda rel, e: record_has(
        e, lambda r: r.get("trailerPresent") is True and r["ownerCatalogName"] == ""),
    "owner-trailer-attached-catalog-decoded": lambda rel, e: record_has(
        e, lambda r: r.get("ownerCatalogName", "") != ""),
    "owner-trailer-absent": lambda rel, e: record_has(
        e, lambda r: r.get("trailerPresent") is False),
    "owner-trailer-overflow": lambda rel, e: e["diagnostics"] == ["OWNER_TRAILER_OVERFLOW"],
    "owner-trailer-nul-byte": lambda rel, e: e["diagnostics"] == ["OWNER_TRAILER_NUL_BYTE"],
    "owner-trailer-trailing-bytes": lambda rel, e:
        e["diagnostics"] == ["OWNER_TRAILER_TRAILING_BYTES"],
    "attached-catalog-opaque-record": lambda rel, e:
        e["diagnostics"] == ["UNSUPPORTED_ATTACHED_CATALOG"],
    "checkpoint-bundle-version-newer": lambda rel, e:
        e["diagnostics"] == ["UNSUPPORTED_CHECKPOINT_FORMAT"],
}
EXPECTED_KEYS = ("records", "lastCommitEndOffset", "replayBoundaryOffset", "suffixClass",
                 "firstAffectedOffset", "availableExtent", "checkpoint", "checkpointOffsets",
                 "lastCheckpointEndOffset", "diagnostics")
GRAMMAR = {
    "headerContentBytes": 17,
    "lengthPrefixBytes": 8,
    "checksumWordBytes": 8,
    "ownerCatalogTrailer": "u64 byteLength + name bytes after every record body, inside the "
                           "length-delimited payload; absent when the payload ends with the "
                           "body; empty name = main catalog",
    "opaqueBodyTrailerRule": "CREATE_CATALOG_ENTRY, CREATE_INDEX, ALTER_TABLE_ENTRY: the last "
                             "8 payload bytes are the main-catalog trailer when all zero, "
                             "otherwise the record is an unsupported attached-catalog record",
    "checkpointBundleFormatVersion": CHECKPOINT_BUNDLE_FORMAT_VERSION,
    "maxVectorValues": MAX_VECTOR_VALUES,
}


def required_case_index(fixtures: dict) -> dict:
    """Case -> sorted fixtures; fixtures maps rel -> expected."""
    return {case: sorted(rel for rel, expected in fixtures.items()
                         if predicate(rel, expected))
            for case, predicate in REQUIRED_CASES.items()}


def liblbug_identity() -> dict:
    sys.path.insert(0, str(REPO / "tools"))
    import lbug_oracle
    return {**lbug_oracle.ORACLE_ASSET,
            "source": "released library used as-is through its C API (ctypes); no "
                      "compilation performed",
            "use": "two-connection captures (a read transaction pins the WAL while the "
                   "other connection checkpoints), graph-owned records, and the native "
                   "checksum-disabled cross-check"}


def build_manifest(corpus: dict, paired_files: dict, identity: dict) -> dict:
    asset = identity["assetUrl"].rsplit("/", 1)[-1]
    coverage_record_types: dict[str, list[str]] = {}
    coverage_remainders: dict[str, list[str]] = {}
    coverage_modes: dict[str, list[str]] = {"enabled": [], "disabled": []}
    coverage_tails: dict[str, list[str]] = {name: [] for name in REQUIRED_TAIL_CLASSES_ORDER}
    coverage_checkpoints: dict[str, list[str]] = {name: [] for name in
                                                  REQUIRED_CHECKPOINT_CLASSES_ORDER}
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
            **({"pairedSidecars": entry["pairedSidecars"]} if entry["pairedSidecars"] else {}),
            "header": expected["header"],
            "expected": {key: expected[key] for key in EXPECTED_KEYS},
            "nativeVerification": entry["nativeVerification"],
        }
    paired = {
        rel: {"sha256": hashlib.sha256(data).hexdigest(), "size": len(data),
              "origin": "oracle-liblbug",
              "role": "main database file" if rel.endswith("/" + PAIRED_MAIN_FILE)
              else "sidecar left next to the database file by the native capture"}
        for rel, data in sorted(paired_files.items())
    }
    return {
        "schema": "ladybug4j.wal-fixture-manifest/2",
        "checker": "python3 tools/generate-wal-fixtures.py --check",
        "generator": "python3 tools/generate-wal-fixtures.py",
        "generatedAt": GENERATED_AT,
        "target": {
            "project": "ladybug",
            "tag": "v0.22.1",
            "commit": PINNED_COMMIT,
            "storageVersion": 49,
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
            "identityRecord": ".build-cache/oracle-v0.22.1/oracle-identity.json",
            "liblbug": liblbug_identity(),
        },
        "checksumAlgorithm": {
            "sourcePath": "src/common/checksum.cpp",
            "coverage": "all bytes between onObjectBegin and onObjectEnd excluding the stored "
                        "checksum word (src/storage/wal/checksum_writer.cpp onObjectEnd); for a "
                        "record this includes the owner-catalog trailer",
            "initialValue": 5381,
            "wordConstant": "0xbf58476d1ce4e5b9",
            "remainderHash": {
                "sourcePath": "src/common/checksum.cpp checksumRemainder",
                "multiplier": "0xc6a4a7935bd1e995",
                "seed": "0xe17a1465",
                "rotation": 47,
            },
        },
        "grammar": GRAMMAR,
        "pairedDatabases": paired,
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
            "requiredCases": required_case_index(
                {rel: entry["expected"] for rel, entry in corpus.items()}),
        },
        "fixtures": fixtures,
    }

# --- format ledger ------------------------------------------------------------

def build_ledger(corpus: dict) -> dict:
    """Source-of-truth ledger for the v0.22.1 WAL wire format."""
    insert = corpus["enabled/insert-single-tx.wal"]["bytes"]
    insert_records = corpus["enabled/insert-single-tx.wal"]["expected"]["records"]
    insertion = only_record(insert_records, "TABLE_INSERTION")
    pinned = corpus["enabled/pinned-checkpoint.wal"]
    pinned_checkpoint = only_record(pinned["expected"]["records"], "CHECKPOINT")
    named = corpus["enabled/update-sequence-named.wal"]
    named_record = only_record(named["expected"]["records"], "UPDATE_SEQUENCE_NAMED")
    alter = corpus["enabled/alter-table.wal"]
    alter_connection = only_record(alter["expected"]["records"], "ALTER_TABLE_ENTRY")
    attached = corpus["enabled/attached-catalog-insert.wal"]
    attached_record = only_record(attached["expected"]["records"], "TABLE_INSERTION")
    eve_value_offset = insertion["payloadStart"] + 22 + 12  # fixed fields + vec header + isNull

    def observed(rel: str, offset: int, size: int) -> dict:
        data = corpus[rel]["bytes"]
        return {"file": rel, "offset": offset, "size": size,
                "valueHex": data[offset:offset + size].hex()}

    def entry(id_, kind, path, symbol, layout, fixtures, tests, observed=None):
        e = {
            "id": id_, "kind": kind,
            "source": {"path": path, "tag": "v0.22.1", "symbol": symbol},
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
              "second (wal_replayer.cpp replay). A checkpoint taken while a reader pins the WAL "
              "leaves the one-byte marker <databasePath>.pinned.tmp next to the active WAL "
              "(StorageUtils::getPinnedCheckpointMarkerPath, checkpointer.cpp).",
              ["enabled/insert-single-tx.wal",
               "enabled/frozen/checkpoint-final.wal.checkpoint",
               "enabled/pinned-checkpoint.wal"],
              ["WalFixtureManifestTest", "WalInspectorTest"]),
        entry("wal-header-layout", "field", "src/include/storage/wal/record/wal_record_base.h",
              "WALHeader {common::uuid databaseID; bool enableChecksums;}",
              "17 content bytes: 16-byte databaseID serialized as little-endian uint64 low half "
              "then little-endian int64 high half (common::uuid), then 1 checksums-enabled flag "
              "byte. The databaseID must equal bytes 28..44 of the paired database file "
              "(FileDBIDUtils::verifyDatabaseID). Unchanged from storage version 47.",
              ["enabled/insert-single-tx.wal", "enabled/torn-header-10.wal"],
              ["WalHeaderTest", "WalFixtureManifestTest"],
              observed=observed("enabled/insert-single-tx.wal", 0, 17)),
        entry("wal-header-checksum", "field", "src/storage/wal/checksum_writer.cpp",
              "ChecksumWriter::onObjectEnd",
              "With checksums enabled, an 8-byte little-endian checksum word follows the 17 "
              "header content bytes. The word covers exactly bytes 0..16. With checksums "
              "disabled no word is written and the flag byte at offset 16 is 0.",
              ["enabled/insert-single-tx.wal", "disabled/insert-single-tx-nosum.wal"],
              ["WalHeaderTest", "WalChecksumTest"],
              observed=observed("enabled/insert-single-tx.wal", 17, 8)),
        entry("record-frame-prefix", "field", "src/storage/wal/wal_record.cpp",
              "WALRecord::serializeWithLength",
              "Each record frame starts with a uint64 little-endian length prefix holding the "
              "byte length of the serialized payload: the record body (type byte + payload "
              "fields) followed by the owner-catalog trailer (see owner-catalog-trailer). With "
              "checksums enabled the frame ends with an 8-byte checksum word covering the 8 "
              "prefix bytes plus the payload. The first frame therefore starts at byte 25.",
              ["enabled/insert-single-tx.wal", "enabled/torn-frame.wal"],
              ["WalFrameTest"],
              observed=observed("enabled/insert-single-tx.wal", 25, 8)),
        entry("owner-catalog-trailer", "field", "src/storage/wal/wal_record.cpp",
              "WALRecord::serializeWithLength / WALRecord::deserialize",
              "serializeWithLength writes std::string ownerCatalogName (uint64 byte length + "
              "bytes) after every record body, inside the length-delimited payload, so the "
              "checksum covers it. The main catalog writes the empty name (8 zero bytes); a "
              "record of graph g logs the graph's catalog name (LocalWAL log* methods). "
              "deserialize reads the trailer only when payload bytes remain after the body: a "
              "frame that ends with the body is accepted as the main catalog. It throws "
              "'Owner catalog name length overflows the record boundary.' when fewer than 8 "
              "bytes or fewer than the declared name bytes remain, 'Owner catalog name contains "
              "a null byte.' for a zero byte in the name, and 'Trailing bytes after the owner "
              "catalog name.' when bytes follow the name inside the frame.",
              ["enabled/insert-single-tx.wal", "enabled/attached-catalog-insert.wal",
               "enabled/owner-trailer-absent.wal", "enabled/owner-trailer-overflow.wal",
               "enabled/owner-trailer-nul.wal", "enabled/owner-trailer-trailing.wal"],
              ["WalRecordTest", "WalFrameTest"],
              observed=observed("enabled/attached-catalog-insert.wal",
                                attached_record["bodyEnd"],
                                attached_record["payloadEnd"] - attached_record["bodyEnd"])),
        entry("record-type-codes", "codec", "src/include/storage/wal/record/wal_record_base.h",
              "enum class WALRecordType : uint8_t",
              "BEGIN_TRANSACTION_RECORD=1, COMMIT_RECORD=2, COPY_TABLE_RECORD=13, "
              "CREATE_CATALOG_ENTRY_RECORD=14, CREATE_INDEX_RECORD=15, "
              "DROP_CATALOG_ENTRY_RECORD=16, ALTER_TABLE_ENTRY_RECORD=17, "
              "UPDATE_SEQUENCE_RECORD=18, UPDATE_SEQUENCE_NAMED_RECORD=19, "
              "TABLE_INSERTION_RECORD=30, NODE_DELETION_RECORD=31, NODE_UPDATE_RECORD=32, "
              "REL_DELETION_RECORD=33, REL_DETACH_DELETE_RECORD=34, REL_UPDATE_RECORD=35, "
              "LOAD_EXTENSION_RECORD=100, CHECKPOINT_RECORD=254. 0 (INVALID_RECORD) is reserved "
              "and never serialized; any other code fails the replay deterministically "
              "(unknown-type fixture).",
              ["enabled/insert-single-tx.wal", "enabled/multi-tx-mixed.wal",
               "enabled/create-index.wal", "enabled/update-sequence-named.wal",
               "enabled/unknown-type.wal"],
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
              "payload including its owner-catalog trailer. The stored checksum word itself is "
              "excluded (it is written after the covered bytes). ChecksumReader recomputes over "
              "the same span (checksum_reader.cpp onObjectEnd) and throws 'Checksum "
              "verification failed, the WAL file is corrupted.' on mismatch.",
              ["enabled/corrupt-checksum.wal", "enabled/owner-trailer-nul.wal"],
              ["WalChecksumTest", "WalFixtureManifestTest"]),
        entry("transaction-framing", "policy", "src/storage/wal/local_wal.cpp",
              "LocalWAL::addNewWALRecordNoLock + WALReplayer::dryReplay (wal_replayer.cpp)",
              "Every transaction opens with a BEGIN_TRANSACTION record and closes with a COMMIT "
              "record; LocalWAL inserts an implicit BEGIN when a record is logged outside a "
              "transaction. dryReplay walks complete objects only: it advances the "
              "deserialized offset to the end of the last COMMIT (or CHECKPOINT) record and "
              "discards any incomplete or failing tail, so UNCOMMITTED and TORN files replay "
              "their committed prefix. The final COMMIT's end offset is lastCommitEndOffset; "
              "the native offsetDeserialized (end of the last COMMIT or CHECKPOINT) is "
              "replayBoundaryOffset.",
              ["enabled/insert-single-tx.wal", "enabled/uncommitted-tail.wal",
               "enabled/torn-frame.wal"],
              ["WalFrameTest", "WalFixtureManifestTest"]),
        entry("checkpoint-rule", "policy", "src/storage/wal/wal_replayer.cpp",
              "WALReplayer::dryReplay + Checkpointer::beginCheckpoint (checkpointer.cpp)",
              "A CHECKPOINT record need not be final. A checkpoint taken while a reader "
              "transaction pins the WAL (retentionHorizon set) skips rotation, so its CHECKPOINT "
              "record lands in the active WAL and later transactions follow it; consecutive "
              "pinned checkpoints leave several markers, and an active WAL that already holds a "
              "CHECKPOINT is never rotated. dryReplay records every marker (first-checkpoint "
              "and last-checkpoint offsets), keeps scanning, and lets a later COMMIT or any "
              "other record clear the last-record-is-checkpoint flag. The bundleFormatVersion "
              "of the last marker seen decides recovery. Frozen WALs end with CHECKPOINT after a "
              "completed checkpoint, or with COMMIT when a checkpoint was interrupted before "
              "writing it.",
              ["enabled/pinned-checkpoint.wal", "enabled/pinned-checkpoint-multi.wal",
               "enabled/pinned-checkpoint-final.wal",
               "enabled/frozen/checkpoint-final.wal.checkpoint",
               "enabled/frozen/interrupted-no-checkpoint.wal.checkpoint"],
              ["WalInspectorTest", "WalFixtureManifestTest"],
              observed=observed("enabled/pinned-checkpoint.wal",
                                pinned_checkpoint["startOffset"],
                                pinned_checkpoint["framedLength"])),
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
         "Body = 1-byte type code 254 + uint64 bundleFormatVersion. Writers "
         "(WAL::logAndFlushCheckpoint, the frozen-WAL path in wal.cpp) always write "
         "WAL::CHECKPOINT_BUNDLE_FORMAT_VERSION = 2 (wal.h). Recovery refuses a version above 2 "
         "with 'unsupported checkpoint format version <v> (this release supports up to 2)'. "
         "See checkpoint-rule for placement.",
         ["enabled/pinned-checkpoint.wal", "enabled/frozen/checkpoint-final.wal.checkpoint",
          "enabled/checkpoint-version-3.wal"]),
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
         "Body = 1-byte type code 18 + uint64 sequenceID + uint64 kCount. No v0.22.1 writer "
         "emits it (LocalWAL::logUpdateSequenceRecord writes type 19); the reader and replay "
         "still accept it, resolving the sequence by entry ID.",
         ["enabled/update-sequence-legacy.wal"]),
        ("record-body-update-sequence-named", "UPDATE_SEQUENCE_NAMED",
         "src/storage/wal/records/update_sequence_named_record.cpp",
         "UpdateSequenceNamedRecord",
         "Body = 1-byte type code 19 + uint64 sequenceID + uint64 kCount + string sequenceName "
         "(uint64 byte length + UTF-8 bytes). Replay resolves the sequence by exact name first "
         "and falls back to the translated entry ID.",
         ["enabled/update-sequence-named.wal", "enabled/multi-tx-mixed.wal"]),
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
         "v0.22.1) + numVectors serialized ValueVectors.",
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
        entry("record-body-alter-table-entry", "field",
              "src/storage/wal/records/alter_table_entry_record.cpp",
              "AlterTableEntryRecord::serialize / deserialize",
              "Body = 1-byte type code 17 + the alter info (serializeAlterExtraInfo: alter type, "
              "table name, per-type extra info) + uint64 addedRelTableOID. The OID is always "
              "written: the OID of the relationship table an ADD FROM-TO connection created, "
              "otherwise INVALID_TABLE_ID (2^64-1). The reader takes it only when at least 16 "
              "bytes remain (the OID plus the empty trailer). W0 keeps the whole alter body "
              "opaque; the observed bytes are the OID 4 of an ADD FROM Person TO Tag alter.",
              ["enabled/alter-table.wal", "enabled/multi-tx-mixed.wal"],
              ["WalRecordTest"],
              observed=observed("enabled/alter-table.wal", alter_connection["payloadEnd"] - 16,
                                8)),
        entry("opaque-bodies", "policy", "src/storage/wal/wal_record.cpp",
              "WALRecord::deserialize switch",
              "CREATE_CATALOG_ENTRY (14), CREATE_INDEX (15), and ALTER_TABLE_ENTRY (17) embed "
              "polymorphic catalog structures (CatalogEntry::serialize, IndexInfo, "
              "BoundAlterInfo) whose layouts depend on catalog subclasses. At W0 the Ladybug4j "
              "inspector validates these records at frame + checksum depth only and reports the "
              "body opaque; it does not decode or replay them. Their owner-catalog trailer is "
              "located by the last eight payload bytes: all zero is the main-catalog trailer and "
              "the opaque range ends before it; otherwise the record belongs to an attached "
              "catalog and is reported unsupported (a non-empty name cannot end in eight zero "
              "bytes, because native rejects NUL in names).",
              ["enabled/multi-tx-mixed.wal", "enabled/update-sequence-named.wal",
               "enabled/create-index.wal", "enabled/attached-catalog-ddl.wal",
               "enabled/attached-catalog-alter.wal"],
              ["WalRecordTest", "WalFrameTest"]),
        entry("value-serialization", "codec", "src/common/vector/value_vector.cpp",
              "ValueVector::serialize + Value::serialize (src/common/types/value/value.cpp)",
              "ValueVector: LogicalType + uint64 numValues (sel_t) + numValues one-byte isNull "
              "flags + numValues serialized Values; deSerialize rejects numValues above "
              "DEFAULT_VECTOR_CAPACITY (2048). LogicalType: uint8 logicalTypeID + uint8 "
              "physicalTypeID + uint8 typeCategory with no extra-type-info bytes for fixed "
              "primitives (STRING = 32 14 00, INT64 = 17 02 00). Value: LogicalType + one-byte "
              "isNull + uint32 childrenSize (value.h declares uint32_t childrenSize) + payload "
              "per physical type (STRING: uint64 byte length + UTF-8 bytes; INT64: 8-byte "
              "little-endian two's complement).",
              ["enabled/insert-single-tx.wal", "enabled/remainder-3.wal"],
              ["WalRecordTest"],
              observed=observed("enabled/insert-single-tx.wal", eve_value_offset, 19)),
        entry("copy-table-no-writer", "policy", "src/storage/wal/records/copy_table_record.cpp",
              "WALReplayer::replayCopyTableRecord (copy_table_record_replay.cpp)",
              "v0.22.1 serializes COPY_TABLE_RECORD into the WAL but its replay is an empty "
              "function: recovery re-scans the table from storage instead of replaying rows. "
              "copy-table-appended.wal therefore replays cleanly as a no-op record. Ladybug4j "
              "must reproduce both halves: the record is readable, and replaying it performs "
              "no state change.",
              ["enabled/copy-table-appended.wal"],
              ["WalChecksumTest"]),
    ])
    entries[[e["id"] for e in entries].index("record-body-update-sequence-named")]["observed"] = \
        observed("enabled/update-sequence-named.wal", named_record["startOffset"],
                 named_record["framedLength"])
    return {
        "schema": "ladybug4j.wal-format-ledger/2",
        "target": {
            "tag": "v0.22.1",
            "commit": PINNED_COMMIT,
            "storageVersion": 49,
            "sourceNote": "Source paths cite the pinned tag v0.22.1 (read with "
                          "`git show v0.22.1:<path>` from the ladybug/ checkout). Observed-byte "
                          "claims point at files in this corpus and are re-verified by "
                          "WalLedgerTest on every run.",
        },
        "entries": entries,
    }

# --- checker ------------------------------------------------------------------

ALL_RECORD_TYPES = set(RECORD_TYPES)
REQUIRED_TAIL_CLASSES_ORDER = ["CLEAN", "UNCOMMITTED", "TORN", "CORRUPT", "UNSUPPORTED"]
REQUIRED_CHECKPOINT_CLASSES_ORDER = ["NONE", "FINAL", "MID_FILE"]
REQUIRED_NEGATIVE_CLASSES = set(DIAGNOSTICS)
LEDGER_ENTRY_IDS = {
    "wal-paths", "wal-header-layout", "wal-header-checksum", "record-frame-prefix",
    "owner-catalog-trailer", "record-type-codes", "checksum-algorithm", "checksum-coverage",
    "transaction-framing", "checkpoint-rule", "record-body-begin-transaction",
    "record-body-commit", "record-body-checkpoint", "record-body-copy-table",
    "record-body-drop-catalog-entry", "record-body-update-sequence",
    "record-body-update-sequence-named", "record-body-load-extension",
    "record-body-table-insertion", "record-body-node-deletion", "record-body-node-update",
    "record-body-rel-deletion", "record-body-rel-detach-delete", "record-body-rel-update",
    "record-body-alter-table-entry", "opaque-bodies", "value-serialization",
    "copy-table-no-writer",
}
# Fixtures whose committed outcome comes from a derivation must say so.
DERIVED_ORIGINS = {"derived", "constructed", "empty"}


def run_checks(manifest: dict) -> None:
    """Verify the committed corpus, its manifest claims, and its coverage."""
    if manifest.get("schema") != "ladybug4j.wal-fixture-manifest/2":
        die("manifest schema mismatch")
    if manifest["checker"] != "python3 tools/generate-wal-fixtures.py --check":
        die("manifest checker command changed")
    if manifest["target"] != {"project": "ladybug", "tag": "v0.22.1", "commit": PINNED_COMMIT,
                              "storageVersion": 49}:
        die("manifest names an unexpected native target")
    if manifest.get("generatedAt") != GENERATED_AT:
        die("manifest generation date drift")
    if manifest.get("platform") != {"os": "linux", "architecture": "x86-64",
                                    "abi": "little-endian LP64 POSIX",
                                    "deserDebug": False}:
        die("manifest platform/ABI drift")
    if manifest["grammar"] != GRAMMAR:
        die("manifest grammar disagrees with the pinned WAL grammar")
    if manifest["oracle"]["liblbug"] != liblbug_identity():
        die("manifest liblbug oracle identity drift")

    paired = manifest["pairedDatabases"]
    for rel, recorded in sorted(paired.items()):
        path = WAL_ROOT / rel
        if not path.is_file():
            die(f"paired database file missing: {rel}")
        data = path.read_bytes()
        if hashlib.sha256(data).hexdigest() != recorded["sha256"] or len(data) != recorded["size"]:
            die(f"paired database hash mismatch: {rel}")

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
        if set(recorded["expected"]) != set(EXPECTED_KEYS):
            die(f"fixture expected key set drift: {rel}")
        for key in EXPECTED_KEYS:
            if actual[key] != recorded["expected"][key]:
                die(f"fixture expected.{key} drift: {rel}")
        if recorded.get("parent") is not None and recorded["parent"] not in fixtures:
            die(f"fixture parent is not part of the corpus: {rel} -> {recorded['parent']}")
        if recorded["origin"] in DERIVED_ORIGINS - {"empty"} and not recorded.get("derivation"):
            die(f"derived fixture without a derivation note: {rel}")
        paired_db = recorded.get("pairedDatabase")
        if paired_db is not None:
            if not (WAL_ROOT / paired_db).is_file():
                die(f"fixture paired database missing: {rel} -> {paired_db}")
            if paired_db.startswith("paired/") and paired_db not in paired:
                die(f"fixture paired database is not manifested: {rel} -> {paired_db}")
            if actual["header"] is not None and \
                    (WAL_ROOT / paired_db).read_bytes()[28:44].hex() != \
                    actual["header"]["databaseId"]:
                die(f"fixture databaseID does not match its paired database: {rel}")
        for sidecar in recorded.get("pairedSidecars", []):
            if sidecar not in paired:
                die(f"fixture sidecar is not manifested: {rel} -> {sidecar}")
        if recorded["checksumMode"] == "enabled" \
                and "CHECKSUM_MISMATCH" not in recorded["expected"]["diagnostics"]:
            for record in actual["records"]:
                if not record["checksumValid"]:
                    die(f"enabled fixture with invalid checksum: {rel}")

    actual_files = {
        str(p.relative_to(WAL_ROOT)) for p in WAL_ROOT.rglob("*")
        if p.is_file() and p.name not in ("wal-manifest.json", "wal-ledger.json")
    }
    listed = set(fixtures) | set(paired)
    for missing in sorted(actual_files - listed):
        die(f"file is not listed in the manifest: {missing}")
    for extra in sorted(listed - actual_files):
        die(f"manifest lists a missing file: {extra}")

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
    if list(coverage["tailClasses"]) != REQUIRED_TAIL_CLASSES_ORDER or \
            any(not v for v in coverage["tailClasses"].values()):
        die("tail-class coverage gap")
    if list(coverage["checkpointClasses"]) != REQUIRED_CHECKPOINT_CLASSES_ORDER or \
            any(not v for v in coverage["checkpointClasses"].values()):
        die("checkpoint-class coverage gap")
    missing_negatives = REQUIRED_NEGATIVE_CLASSES - set(coverage["negativeClasses"])
    if missing_negatives:
        die(f"negative-class coverage gap: {sorted(missing_negatives)}")
    required = required_case_index({rel: f["expected"] for rel, f in fixtures.items()})
    if coverage["requiredCases"] != required:
        die("required-case checklist does not match fixture outcomes")
    for case, files in required.items():
        if not files:
            die(f"required-case coverage gap: {case}")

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
    if ledger.get("schema") != "ladybug4j.wal-format-ledger/2":
        die("ledger schema mismatch")
    entry_ids = {e["id"] for e in ledger["entries"]}
    if entry_ids != LEDGER_ENTRY_IDS:
        die(f"ledger entry set drift: missing {sorted(LEDGER_ENTRY_IDS - entry_ids)}, "
            f"extra {sorted(entry_ids - LEDGER_ENTRY_IDS)}")
    for e in ledger["entries"]:
        if e["source"]["tag"] != "v0.22.1":
            die(f"ledger entry cites another tag: {e['id']}")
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
    print(f"WAL fixtures OK: {len(fixtures)} WAL files and {len(paired)} paired database files "
          f"match the manifest, coverage complete, {len(ledger['entries'])} ledger entries "
          f"verified")


def main() -> int:
    if len(sys.argv) == 3 and sys.argv[1] == "--liblbug-worker":
        return liblbug_worker(sys.argv[2])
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
        corpus, paired_files = build_corpus(workdir)
    finally:
        shutil.rmtree(workdir, ignore_errors=True)

    manifest = build_manifest(corpus, paired_files, identity)
    ledger = build_ledger(corpus)
    if WAL_ROOT.exists():
        # Every file the corpus does not list is stale (for example a fixture whose case no
        # longer exists in the pinned grammar); the manifest is the complete inventory.
        keep = set(corpus) | set(paired_files)
        for path in sorted(WAL_ROOT.rglob("*"), reverse=True):
            rel = str(path.relative_to(WAL_ROOT))
            if path.is_file() and rel not in keep and \
                    path.name not in ("wal-manifest.json", "wal-ledger.json"):
                path.unlink()
            elif path.is_dir() and not any(path.iterdir()):
                path.rmdir()
    WAL_ROOT.mkdir(parents=True, exist_ok=True)
    for rel, data in sorted([(rel, entry["bytes"]) for rel, entry in corpus.items()]
                            + list(paired_files.items())):
        path = WAL_ROOT / rel
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(data)
    MANIFEST.write_text(json.dumps(manifest, indent=2) + "\n")
    LEDGER.write_text(json.dumps(ledger, indent=2) + "\n")
    print(f"generated {len(corpus)} WAL fixtures and {len(paired_files)} paired database files "
          f"under {WAL_ROOT.relative_to(REPO)}")
    run_checks(json.loads(MANIFEST.read_text()))
    return 0


if __name__ == "__main__":
    sys.exit(main())
