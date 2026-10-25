#!/usr/bin/env python3
"""Generate/check the parser oracle fixtures (stage 11, design D7).

Stdlib-only. The oracle is the released v0.21.1 liblbug shared library, called
through ctypes with the exact corpus input: `lbug_connection_prepare` runs the
native ClientContext::parseQuery -> Parser::parseQuery path without executing
anything. The lbug_cli shell is unsuitable because it rewrites input before
Connection::query (per-line right trim, dropped blank lines, \\u decoding).

Usage:
    python3 tools/generate-parser-fixtures.py            # rerun the oracle, rewrite expected.json + manifest
    python3 tools/generate-parser-fixtures.py --check    # verify committed fixtures (no oracle)
    python3 tools/generate-parser-fixtures.py --worker <lib>   # internal: one prepare call, JSON on stdin/stdout
"""

from __future__ import annotations

import ctypes
import hashlib
import json
import re
import subprocess
import sys
import tarfile
import tempfile
import urllib.request
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
ROOT = REPO / "fixtures/native-v47/parser"
CORPUS = ROOT / "corpus.yaml"
EXPECTED = ROOT / "expected.json"
MANIFEST = ROOT / "parser-fixture-manifest.json"
SCHEMA = "ladybug4j.parser-fixture-manifest/1"
EXPECTED_SCHEMA = "ladybug4j.parser-oracle-expectations/1"

NATIVE_TARGET = {
    "tag": "v0.21.1",
    "commit": "17a70e51c31b50d30231da32154d9ff4bef0d95f",
    "storageVersion": 47,
}
ORACLE = {
    "asset": "liblbug-linux-x86_64.tar.gz",
    "assetUrl": "https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/liblbug-linux-x86_64.tar.gz",
    "assetSha256": "3eb1a5c5fa731f169f2d2f007689a0faf53a3cad8efdb1ed091f9a78dbfa0892",
    "assetSizeBytes": 10171747,
    "library": "liblbug.so.0.21.1",
    "reportedVersion": "0.21.1",
    "entryPoint": "lbug_connection_prepare on an in-memory database",
    "source": "released binary used as-is; no compilation performed",
}
CACHE = REPO / ".build-cache/liblbug-v0.21.1"
# The benchmark DDL runs in every throwaway database so benchmark-shaped queries bind.
SCHEMA_FILE = REPO / "benchmark/harness/workload/schema-generation/schema.cypher"

INTENTS = {"parsed", "unsupported", "parser-error", "conversion-error", "native-assertion"}
# Oracle outcome each intent must agree with.
INTENT_OUTCOME = {
    "parsed": "parsed",
    "unsupported": "parsed",
    "parser-error": "parser-error",
    "conversion-error": "conversion-error",
    "native-assertion": "native-assertion",
}
FIELDS = {"id", "intent", "query", "query-file", "feature", "span", "note"}
# Coverage the corpus must keep (task 2.1); prefixes of entry ids.
REQUIRED_ID_PREFIXES = [
    "benchmark-q",
    "variant-",
    "error-not-equal",
    "error-empty-token",
    "error-return-not-at-end",
    "error-non-binary-comparison",
    "error-missing-return",
    "error-node-without-parentheses",
    "error-no-viable-alternative",
    "error-end-of-input",
    "error-later-statement",
    "position-leading-blank-lines",
    "position-multibyte-before-error",
    "literal-over-uint128",
    "unsupported-",
]
POSITION = re.compile(r" \(line: (\d+), offset: (\d+)\)\n")


def sha(path: Path) -> str:
    return hashlib.sha256(path.read_bytes()).hexdigest()


def read_corpus() -> list[dict]:
    """Read corpus.yaml: a restricted YAML subset of `- key: value` maps.

    Values are bare tokens (ids, intents, features, paths) or JSON strings, so
    queries keep exact whitespace and escapes. Lines starting with `#` are comments.
    """
    entries: list[dict] = []
    for number, raw in enumerate(CORPUS.read_text().splitlines(), 1):
        line = raw.rstrip()
        if not line or line.lstrip().startswith("#"):
            continue
        if line.startswith("- "):
            entries.append({})
            line = "  " + line[2:]
        if not line.startswith("  ") or not entries:
            raise SystemExit(f"corpus.yaml:{number}: expected '- key: value' or '  key: value'")
        key, sep, value = line[2:].partition(": ")
        if not sep or key not in FIELDS or key in entries[-1]:
            raise SystemExit(f"corpus.yaml:{number}: bad or repeated key {key!r}")
        value = value.strip()
        if value.startswith('"'):
            value = json.loads(value)
        elif not re.fullmatch(r"[A-Za-z0-9_./-]+", value):
            raise SystemExit(f"corpus.yaml:{number}: bare values must be simple tokens, quote others")
        entries[-1][key] = value
    return entries


def resolve(entry: dict) -> dict:
    """Validate one corpus entry and return its expectation skeleton with the exact query."""
    ident = entry.get("id")
    if not ident or entry.get("intent") not in INTENTS:
        raise SystemExit(f"corpus entry {entry}: needs an id and an intent in {sorted(INTENTS)}")
    if ("query" in entry) == ("query-file" in entry):
        raise SystemExit(f"{ident}: needs exactly one of query or query-file")
    query = entry["query"] if "query" in entry else (REPO / entry["query-file"]).read_text()
    if "\x00" in query:
        raise SystemExit(f"{ident}: NUL bytes cannot pass through the C API")
    # Ladybug4j rejects native-assertion inputs as unsupported syntax, so both name feature and span.
    located = entry["intent"] in {"unsupported", "native-assertion"}
    if located != ("feature" in entry) or located != ("span" in entry):
        raise SystemExit(
            f"{ident}: feature and span are required exactly for unsupported and native-assertion entries"
        )
    result = {"id": ident, "intent": entry["intent"], "query": query}
    if "query-file" in entry:
        result["queryFile"] = entry["query-file"]
    if located:
        if query.count(entry["span"]) != 1:
            raise SystemExit(f"{ident}: span text must occur exactly once in the query")
        result["feature"] = entry["feature"]
        result["span"] = entry["span"]
    return result


def classify(success: bool, message: str | None) -> dict:
    if success:
        return {"outcome": "parsed", "message": None, "line": 0, "offset": 0}
    if message.startswith("Parser exception: "):
        position = POSITION.search(message)
        return {
            "outcome": "parser-error",
            "message": message,
            "line": int(position.group(1)) if position else 0,
            "offset": int(position.group(2)) if position else 0,
        }
    if message.startswith("Conversion exception: "):
        return {"outcome": "conversion-error", "message": message, "line": 0, "offset": 0}
    if message.startswith("Assertion failed in file "):
        # A native internal assertion (UNREACHABLE_CODE); its text embeds the build path.
        return {"outcome": "native-assertion", "message": message, "line": 0, "offset": 0}
    if message.startswith("Connection exception: Query is empty."):
        raise SystemExit("the connection rejects empty input before parsing; not an oracle case")
    # Any other error (binder, catalog, multiple-statement prepare) is raised after a successful parse.
    return {"outcome": "parsed", "message": message, "line": 0, "offset": 0}


# Oracle access


def oracle_library() -> Path:
    library = CACHE / "lib" / ORACLE["library"]
    archive = CACHE / ORACLE["asset"]
    if not archive.is_file():
        CACHE.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(ORACLE["assetUrl"], timeout=120) as response:
            archive.write_bytes(response.read())
    if sha(archive) != ORACLE["assetSha256"] or archive.stat().st_size != ORACLE["assetSizeBytes"]:
        raise SystemExit(f"{archive}: checksum or size mismatch with the pinned release asset")
    if not library.is_file():
        with tarfile.open(archive) as tar:
            tar.extractall(CACHE / "lib", filter="data")
    return library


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


def query_columns(lib, connection, query: str) -> list[str] | None:
    """Run a read-only query on the empty schema; return its column names or None on error."""
    result = QueryResult()
    lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
    columns = None
    if lib.lbug_query_result_is_success(ctypes.byref(result)):
        columns = []
        for index in range(lib.lbug_query_result_get_num_columns(ctypes.byref(result))):
            name = ctypes.c_void_p()
            lib.lbug_query_result_get_column_name(
                ctypes.byref(result), ctypes.c_uint64(index), ctypes.byref(name)
            )
            columns.append(ctypes.string_at(name).decode())
            lib.lbug_destroy_string(name)
    lib.lbug_query_result_destroy(ctypes.byref(result))
    return columns


def worker(library_path: str) -> None:
    """Prepare the requested query once and print the outcome as JSON.

    stdin carries {"query", "schema", "columns"}: `schema` DDL runs first so the benchmark
    queries bind; with `columns`, a successfully prepared read-only query also runs on the
    empty tables to record the native result column names.
    """
    request = json.loads(sys.stdin.read())
    query = request["query"]
    lib = ctypes.CDLL(library_path)
    lib.lbug_default_system_config.restype = Config
    lib.lbug_get_version.restype = ctypes.c_void_p
    lib.lbug_prepared_statement_is_success.restype = ctypes.c_bool
    lib.lbug_prepared_statement_get_error_message.restype = ctypes.c_void_p
    lib.lbug_query_result_is_success.restype = ctypes.c_bool
    lib.lbug_query_result_get_num_columns.restype = ctypes.c_uint64
    version_pointer = lib.lbug_get_version()
    # Ownership of the version string is undocumented; the short-lived worker does not free it.
    version = ctypes.string_at(version_pointer).decode()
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
    for ddl in request["schema"]:
        if query_columns(lib, connection, ddl) is None:
            raise SystemExit(f"schema statement failed: {ddl}")
    statement = PreparedStatement()
    lib.lbug_connection_prepare(ctypes.byref(connection), query.encode(), ctypes.byref(statement))
    success = lib.lbug_prepared_statement_is_success(ctypes.byref(statement))
    message = None
    if not success:
        pointer = lib.lbug_prepared_statement_get_error_message(ctypes.byref(statement))
        message = ctypes.string_at(pointer).decode()
        lib.lbug_destroy_string(ctypes.c_void_p(pointer))
    lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
    columns = query_columns(lib, connection, query) if success and request["columns"] else None
    lib.lbug_connection_destroy(ctypes.byref(connection))
    lib.lbug_database_destroy(ctypes.byref(database))
    print(json.dumps({"version": version, "success": success, "message": message, "columns": columns}))


def benchmark_schema() -> list[str]:
    text = SCHEMA_FILE.read_text()
    return [statement.strip() + ";" for statement in text.split(";") if statement.strip()]


def run_oracle(library: Path, query: str, columns: bool) -> dict:
    request = {"query": query, "schema": benchmark_schema(), "columns": columns}
    with tempfile.TemporaryDirectory() as scratch:
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library)],
            input=json.dumps(request),
            text=True,
            capture_output=True,
            cwd=scratch,
            timeout=60,
        )
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    return answer


# Generation and checking


def expectations_document(entries: list[dict]) -> dict:
    return {
        "schema": EXPECTED_SCHEMA,
        "nativeTarget": NATIVE_TARGET,
        "oracle": ORACLE,
        "entries": entries,
    }


def check_entries(corpus: list[dict], expected: list[dict]) -> None:
    ids = [entry["id"] for entry in corpus]
    if len(set(ids)) != len(ids):
        raise SystemExit("duplicate corpus ids")
    if [entry["id"] for entry in expected] != ids:
        raise SystemExit("expected.json entries do not match corpus.yaml ids in order")
    for skeleton, entry in zip((resolve(entry) for entry in corpus), expected):
        oracle = entry.get("oracle")
        if {key: value for key, value in entry.items() if key != "oracle"} != skeleton:
            raise SystemExit(f"{entry['id']}: expected.json disagrees with corpus.yaml")
        if not oracle or oracle["outcome"] != INTENT_OUTCOME[entry["intent"]]:
            raise SystemExit(f"{entry['id']}: oracle outcome disagrees with intent {entry['intent']}")
        columns = oracle.get("columns")
        if columns is not None and (entry["intent"] != "parsed" or oracle["message"] is not None):
            raise SystemExit(f"{entry['id']}: only successfully prepared parsed entries record columns")
        recomputed = classify(oracle["message"] is None, oracle["message"]) | {"columns": columns}
        if oracle != recomputed:
            raise SystemExit(f"{entry['id']}: oracle record is inconsistent with its message")
    for entry in expected:
        if entry["id"].startswith("benchmark-q") and entry["oracle"]["columns"] is None:
            raise SystemExit(f"{entry['id']}: benchmark queries must bind and record native columns")
    for prefix in REQUIRED_ID_PREFIXES:
        if not any(ident.startswith(prefix) for ident in ids):
            raise SystemExit(f"corpus lacks required coverage {prefix}*")
    benchmark = sorted(ident for ident in ids if ident.startswith("benchmark-q"))
    if benchmark != [f"benchmark-q{n:02d}" for n in range(1, 31)]:
        raise SystemExit("corpus must hold exactly the 30 benchmark queries")


def generate() -> None:
    library = oracle_library()
    corpus = read_corpus()
    entries = []
    for entry in corpus:
        skeleton = resolve(entry)
        # Only Java-accepted, read-only entries are ever executed.
        answer = run_oracle(library, skeleton["query"], columns=skeleton["intent"] == "parsed")
        skeleton["oracle"] = classify(answer["success"], answer["message"])
        skeleton["oracle"]["columns"] = answer["columns"]
        if skeleton["oracle"]["outcome"] != INTENT_OUTCOME[skeleton["intent"]]:
            raise SystemExit(
                f"{skeleton['id']}: oracle says {skeleton['oracle']} but intent is "
                f"{skeleton['intent']}; fix the corpus entry"
            )
        entries.append(skeleton)
    check_entries(corpus, entries)
    EXPECTED.write_text(json.dumps(expectations_document(entries), indent=2, ensure_ascii=False) + "\n")
    MANIFEST.write_text(json.dumps(manifest(), indent=2) + "\n")
    print(f"wrote {EXPECTED.relative_to(REPO)} ({len(entries)} entries)")


def manifest() -> dict:
    return {
        "schema": SCHEMA,
        "checker": "python3 tools/generate-parser-fixtures.py --check",
        "generator": "python3 tools/generate-parser-fixtures.py",
        "nativeTarget": NATIVE_TARGET,
        "oracle": ORACLE,
        "oracleChoice": (
            "liblbug C API instead of lbug_cli: the v0.21.1 shell right-trims lines, drops blank "
            "lines, decodes \\u escapes, and collapses trailing semicolons before Connection::query"
        ),
        "files": {
            path.name: {"sha256": sha(path), "size": path.stat().st_size}
            for path in (CORPUS, EXPECTED)
        },
        "schemaInput": {
            "path": str(SCHEMA_FILE.relative_to(REPO)),
            "sha256": sha(SCHEMA_FILE),
        },
    }


def check() -> None:
    recorded = json.loads(MANIFEST.read_text())
    if recorded != manifest():
        raise SystemExit("FAIL: parser fixture manifest is stale or the fixtures were hand-edited")
    document = json.loads(EXPECTED.read_text())
    if {key: value for key, value in document.items() if key != "entries"} != {
        key: value for key, value in expectations_document([]).items() if key != "entries"
    }:
        raise SystemExit("FAIL: expected.json header does not match the pinned oracle")
    check_entries(read_corpus(), document["entries"])
    print(f"parser fixtures OK ({len(document['entries'])} entries)")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(sys.argv[2])
    elif sys.argv[1:] == ["--check"]:
        check()
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
