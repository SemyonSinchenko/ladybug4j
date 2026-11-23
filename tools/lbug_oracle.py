"""Shared access to the released Ladybug v0.22.1 `liblbug` oracle for fixture generators.

Stdlib-only and offline-safe: the pinned release assets (URL, size, SHA-256) of the
library and of the `lbug_cli` shell, the library's download/extraction cache, the benchmark, integer-width, floating-type, exact-numeric, temporal and interval schema DDL, and the restricted YAML corpus reader.
The ctypes C API layouts live in lbug_capi.py so that `--check` paths never import ctypes.
"""

from __future__ import annotations

import hashlib
import json
import re
import tarfile
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent

NATIVE_TARGET = {
    "tag": "v0.22.1",
    "commit": "9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928",
    "storageVersion": 49,
}
ORACLE_ASSET = {
    "asset": "liblbug-linux-x86_64.tar.gz",
    "assetUrl": "https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/liblbug-linux-x86_64.tar.gz",
    "assetSha256": "b8e793e85562e1078b4f61a50fec5e920869683368ebd47adfac389bbb1061f8",
    "assetSizeBytes": 10462899,
    "library": "liblbug.so.0.22.1",
    "reportedVersion": "0.22.1",
}
# The released shell that builds databases; generators that build with it read this pin.
CLI_ASSET = {
    "asset": "lbug_cli-linux-x86_64.tar.gz",
    "assetUrl": "https://github.com/LadybugDB/ladybug/releases/download/v0.22.1/lbug_cli-linux-x86_64.tar.gz",
    "assetSha256": "554b279fd8dbab84451761beff803590235436d424bfdc54c216e27005195050",
    "assetSizeBytes": 10334582,
    "binary": "lbug",
    "reportedVersion": "Lbug 0.22.1",
}
CACHE = REPO / ".build-cache/liblbug-v0.22.1"
# The benchmark DDL runs in every throwaway database so benchmark-shaped queries bind.
SCHEMA_FILE = REPO / "benchmark/harness/workload/schema-generation/schema.cypher"

# The integer-width schema: one node table with a property of every integer type and a SERIAL
# primary key. Binder corpus entries name it as `schema: int-widths`, and the catalog fixture
# int-widths-schema-only-db is built from the same statements.
INT_WIDTHS_SCHEMA = [
    "CREATE NODE TABLE T(s SERIAL, id INT64, i32 INT32, i16 INT16, i8 INT8, u64 UINT64, "
    "u32 UINT32, u16 UINT16, u8 UINT8, PRIMARY KEY(s));",
]

# The floating-type schema (change 122): one node table with a FLOAT, a DOUBLE and integer
# properties. Binder corpus entries name it as `schema: float-types`, and the catalog fixture
# float-types-schema-only-db is built from the same statements.
FLOAT_TYPES_SCHEMA = [
    "CREATE NODE TABLE T(id SERIAL, i64 INT64, i32 INT32, i8 INT8, u64 UINT64, f FLOAT, "
    "d DOUBLE, PRIMARY KEY(id));",
]

# The exact-numeric schema (change 123): one node table with DECIMAL properties of every physical
# width and the precisions and scales the binder scenarios name, INT128, UINT128, integer and
# DOUBLE properties. Binder corpus entries name it as `schema: exact-types`, and the catalog
# fixture exact-types-schema-only-db is built from the same statements.
EXACT_TYPES_SCHEMA = [
    "CREATE NODE TABLE T(id SERIAL, i64 INT64, i32 INT32, i8 INT8, u64 UINT64, dbl DOUBLE, "
    "h INT128, u UINT128, d DECIMAL(18, 3), d4 DECIMAL(4, 1), d9 DECIMAL(9, 2), "
    "d38 DECIMAL(38, 10), a DECIMAL(10, 2), b DECIMAL(6, 4), c DECIMAL(12, 4), "
    "e DECIMAL(20, 2), g DECIMAL(38, 20), s2 DECIMAL(18, 2), PRIMARY KEY(id));",
]

# The temporal schema (change 124): one node table with a DATE property, a property of every
# timestamp type (`s` declared with the alias TIMESTAMP_S, which native stores as TIMESTAMP_SEC),
# and INT64 and STRING properties. Binder corpus entries name it as `schema: temporal-types`, and
# the catalog fixture temporal-types-schema-only-db is built from the same statements.
TEMPORAL_TYPES_SCHEMA = [
    "CREATE NODE TABLE T(id SERIAL, i64 INT64, str STRING, d DATE, ts TIMESTAMP, "
    "sec TIMESTAMP_SEC, s TIMESTAMP_S, ms TIMESTAMP_MS, ns TIMESTAMP_NS, tz TIMESTAMP_TZ, "
    "PRIMARY KEY(id));",
]

# The interval schema (change 144): one node table with an INTERVAL property, nested INTERVAL
# shapes, DATE, every timestamp type, and INT64 and STRING properties. Binder corpus entries name
# it as `schema: interval-types`.
INTERVAL_TYPES_SCHEMA = [
    "CREATE NODE TABLE T(id SERIAL, i64 INT64, s STRING, d DATE, ts TIMESTAMP, "
    "sec TIMESTAMP_SEC, ms TIMESTAMP_MS, ns TIMESTAMP_NS, tz TIMESTAMP_TZ, i INTERVAL, "
    "j INTERVAL, li INTERVAL[], ai INTERVAL[2], si STRUCT(a INTERVAL), "
    "mi MAP(STRING, INTERVAL), ui UNION(x INT64, y INTERVAL), PRIMARY KEY(id));",
]


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_restricted_yaml(path: Path, fields: set[str]) -> list[dict]:
    """Read a corpus file: a restricted YAML subset of `- key: value` maps.

    Values are bare tokens (ids, intents, features, paths), JSON strings, so
    queries keep exact whitespace and escapes, or one-line JSON objects. Lines
    starting with `#` are comments.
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
        if value.startswith('"') or value.startswith("{"):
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
