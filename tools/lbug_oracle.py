"""Shared access to the released Ladybug v0.21.1 `liblbug` oracle for fixture generators.

Stdlib-only and offline-safe: the pinned release asset (URL, size, SHA-256), its
download/extraction cache, the benchmark schema DDL, and the restricted YAML corpus reader.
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
