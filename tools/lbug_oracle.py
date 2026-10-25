"""Shared access to the released Ladybug v0.21.1 `liblbug` oracle for fixture generators.

Stdlib-only. Used by generate-parser-fixtures.py and generate-binder-fixtures.py: the pinned
release asset (URL, size, SHA-256), its download/extraction cache, the ctypes layouts of the
C API handles they call, the benchmark schema DDL, and the restricted YAML corpus reader.
"""

from __future__ import annotations

import ctypes
import hashlib
import json
import re
import tarfile
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

NATIVE_TARGET = {
    "tag": "v0.21.1",
    "commit": "17a70e51c31b50d30231da32154d9ff4bef0d95f",
    "storageVersion": 47,
}
ORACLE_ASSET = {
    "asset": "liblbug-linux-x86_64.tar.gz",
    "assetUrl": "https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/liblbug-linux-x86_64.tar.gz",
    "assetSha256": "3eb1a5c5fa731f169f2d2f007689a0faf53a3cad8efdb1ed091f9a78dbfa0892",
    "assetSizeBytes": 10171747,
    "library": "liblbug.so.0.21.1",
    "reportedVersion": "0.21.1",
}
CACHE = REPO / ".build-cache/liblbug-v0.21.1"
# The benchmark DDL runs in every throwaway database so benchmark-shaped queries bind.
SCHEMA_FILE = REPO / "benchmark/harness/workload/schema-generation/schema.cypher"


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_restricted_yaml(path: Path, fields: set[str]) -> list[dict]:
    """Read a corpus file: a restricted YAML subset of `- key: value` maps.

    Values are bare tokens (ids, intents, features, paths) or JSON strings, so
    queries keep exact whitespace and escapes. Lines starting with `#` are comments.
    """
    entries: list[dict] = []
    for number, raw in enumerate(path.read_text().splitlines(), 1):
        line = raw.rstrip()
        if not line or line.lstrip().startswith("#"):
            continue
        if line.startswith("- "):
            entries.append({})
            line = "  " + line[2:]
        if not line.startswith("  ") or not entries:
            raise SystemExit(f"{path.name}:{number}: expected '- key: value' or '  key: value'")
        key, sep, value = line[2:].partition(": ")
        if not sep or key not in fields or key in entries[-1]:
            raise SystemExit(f"{path.name}:{number}: bad or repeated key {key!r}")
        value = value.strip()
        if value.startswith('"'):
            value = json.loads(value)
        elif not re.fullmatch(r"[A-Za-z0-9_./-]+", value):
            raise SystemExit(f"{path.name}:{number}: bare values must be simple tokens, quote others")
        entries[-1][key] = value
    return entries


def oracle_library() -> Path:
    """The extracted release library, downloading and verifying the pinned asset when needed."""
    library = CACHE / "lib" / ORACLE_ASSET["library"]
    archive = CACHE / ORACLE_ASSET["asset"]
    if not archive.is_file():
        CACHE.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(ORACLE_ASSET["assetUrl"], timeout=120) as response:
            archive.write_bytes(response.read())
    if sha(archive) != ORACLE_ASSET["assetSha256"] or archive.stat().st_size != ORACLE_ASSET["assetSizeBytes"]:
        raise SystemExit(f"{archive}: checksum or size mismatch with the pinned release asset")
    if not library.is_file():
        with tarfile.open(archive) as tar:
            tar.extractall(CACHE / "lib", filter="data")
    return library


def benchmark_schema() -> list[str]:
    text = SCHEMA_FILE.read_text()
    return [statement.strip() + ";" for statement in text.split(";") if statement.strip()]


class Config(ctypes.Structure):
    # lbug_system_config from lbug.h at v0.21.1 (non-Apple layout).
    _fields_ = [
        ("buffer_pool_size", ctypes.c_uint64),
        ("max_num_threads", ctypes.c_uint64),
        ("enable_compression", ctypes.c_bool),
        ("read_only", ctypes.c_bool),
        ("max_db_size", ctypes.c_uint64),
        ("auto_checkpoint", ctypes.c_bool),
        ("checkpoint_threshold", ctypes.c_uint64),
        ("throw_on_wal_replay_failure", ctypes.c_bool),
        ("enable_checksums", ctypes.c_bool),
        ("enable_multi_writes", ctypes.c_bool),
        ("enable_default_hash_index", ctypes.c_bool),
    ]


class Handle(ctypes.Structure):
    _fields_ = [("pointer", ctypes.c_void_p)]


class PreparedStatement(ctypes.Structure):
    _fields_ = [("statement", ctypes.c_void_p), ("bound_values", ctypes.c_void_p)]


class QueryResult(ctypes.Structure):
    _fields_ = [("result", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


class LogicalType(ctypes.Structure):
    _fields_ = [("data_type", ctypes.c_void_p)]


class FlatTuple(ctypes.Structure):
    _fields_ = [("flat_tuple", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


class Value(ctypes.Structure):
    _fields_ = [("value", ctypes.c_void_p), ("owned_by_cpp", ctypes.c_bool)]


def load(library_path: str):
    """Load the library and declare the return types of the calls the workers make."""
    lib = ctypes.CDLL(library_path)
    lib.lbug_default_system_config.restype = Config
    lib.lbug_get_version.restype = ctypes.c_void_p
    lib.lbug_prepared_statement_is_success.restype = ctypes.c_bool
    lib.lbug_prepared_statement_get_error_message.restype = ctypes.c_void_p
    lib.lbug_query_result_is_success.restype = ctypes.c_bool
    lib.lbug_query_result_get_error_message.restype = ctypes.c_void_p
    lib.lbug_query_result_get_num_columns.restype = ctypes.c_uint64
    lib.lbug_data_type_get_id.restype = ctypes.c_int
    lib.lbug_query_result_has_next.restype = ctypes.c_bool
    lib.lbug_value_is_null.restype = ctypes.c_bool
    lib.lbug_value_to_string.restype = ctypes.c_void_p
    return lib


def version(lib) -> str:
    # Ownership of the version string is undocumented; the short-lived worker does not free it.
    return ctypes.string_at(lib.lbug_get_version()).decode()


def open_in_memory(lib) -> tuple[Handle, Handle]:
    config = lib.lbug_default_system_config()
    config.buffer_pool_size = 64 << 20
    config.max_num_threads = 1
    config.max_db_size = 1 << 30
    database = Handle()
    connection = Handle()
    if lib.lbug_database_init(b":memory:", config, ctypes.byref(database)) != 0:
        raise SystemExit("lbug_database_init failed")
    if lib.lbug_connection_init(ctypes.byref(database), ctypes.byref(connection)) != 0:
        raise SystemExit("lbug_connection_init failed")
    return database, connection


def close(lib, database: Handle, connection: Handle) -> None:
    lib.lbug_connection_destroy(ctypes.byref(connection))
    lib.lbug_database_destroy(ctypes.byref(database))
