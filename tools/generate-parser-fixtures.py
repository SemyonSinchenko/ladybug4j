#!/usr/bin/env python3
"""Generate/check the parser oracle fixtures (stage 11, design D7).

Stdlib-only. The oracle is the released v0.22.1 liblbug shared library, called
through ctypes with the exact corpus input: `lbug_connection_prepare` runs the
native ClientContext::parseQuery -> Parser::parseQuery path without executing
anything. The lbug_cli shell is unsuitable because it rewrites input before
Connection::query (per-line right trim, dropped blank lines, \\u decoding).

Usage:
    python3 tools/generate-parser-fixtures.py            # rerun the oracle, rewrite expected.json + manifest
    python3 tools/generate-parser-fixtures.py --check    # verify committed fixtures (no oracle)
    python3 tools/generate-parser-fixtures.py --rewrite-skeletons  # corpus fields over the recorded oracle (no oracle)
    python3 tools/generate-parser-fixtures.py --worker <lib>   # internal: one prepare call, JSON on stdin/stdout
"""

from __future__ import annotations

import json
import re
import subprocess
import sys
import tempfile
from pathlib import Path

# The worker runs isolated (-I), so name the shared helper's directory explicitly.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from lbug_oracle import (  # noqa: E402
    NATIVE_TARGET,
    ORACLE_ASSET,
    REPO,
    SCHEMA_FILE,
    benchmark_schema,
    oracle_library,
    read_restricted_yaml,
    sha,
)

ROOT = REPO / "fixtures/native-v49/parser"
CORPUS = ROOT / "corpus.yaml"
EXPECTED = ROOT / "expected.json"
MANIFEST = ROOT / "parser-fixture-manifest.json"
SCHEMA = "ladybug4j.parser-fixture-manifest/1"
EXPECTED_SCHEMA = "ladybug4j.parser-oracle-expectations/1"

ORACLE = {
    **ORACLE_ASSET,
    "entryPoint": "lbug_connection_prepare on an in-memory database",
    "source": "released binary used as-is; no compilation performed",
}

# A query on which Ladybug4j departs from native on purpose: native parses it and answers with a
# result that is a native defect (`native-failure: defect`), such as the property lookup on a
# number literal that native drops (change 135.17, D9); unit tests pin Ladybug4j's outcome.
BEYOND_NATIVE = "beyond-native"
NATIVE_FAILURES = {"defect"}
INTENTS = {"parsed", "unsupported", "parser-error", "conversion-error", "native-assertion", BEYOND_NATIVE}
# Oracle outcome each intent must agree with.
INTENT_OUTCOME = {
    "parsed": "parsed",
    BEYOND_NATIVE: "parsed",
    "unsupported": "parsed",
    "parser-error": "parser-error",
    "conversion-error": "conversion-error",
    "native-assertion": "native-assertion",
}
FIELDS = {"id", "intent", "query", "query-file", "feature", "span", "native-failure", "note"}
# Intents whose successfully prepared query also runs, recording the native column names.
RUNS = {"parsed", BEYOND_NATIVE}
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


def read_corpus() -> list[dict]:
    return read_restricted_yaml(CORPUS, FIELDS)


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
    if (entry["intent"] == BEYOND_NATIVE) != ("native-failure" in entry) or (
        "native-failure" in entry and entry["native-failure"] not in NATIVE_FAILURES
    ):
        raise SystemExit(
            f"{ident}: native-failure (one of {sorted(NATIVE_FAILURES)}) is required exactly for "
            f"{BEYOND_NATIVE} entries"
        )
    result = {"id": ident, "intent": entry["intent"], "query": query}
    if "native-failure" in entry:
        result["nativeFailure"] = entry["native-failure"]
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


def query_columns(lib, connection, query: str) -> list[str] | None:
    """Run a read-only query on the empty schema; return its column names or None on error."""
    import ctypes

    from lbug_capi import QueryResult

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
    import ctypes

    from lbug_capi import PreparedStatement, close, load, open_in_memory, version

    request = json.loads(sys.stdin.read())
    query = request["query"]
    lib = load(library_path)
    database, connection = open_in_memory(lib)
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
    close(lib, database, connection)
    print(json.dumps({"version": version(lib), "success": success, "message": message, "columns": columns}))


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
        if columns is not None and (entry["intent"] not in RUNS or oracle["message"] is not None):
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
        answer = run_oracle(library, skeleton["query"], columns=skeleton["intent"] in RUNS)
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


def rewrite_skeletons() -> None:
    """Rewrites expected.json and the manifest from corpus.yaml over the recorded oracle records,
    without the native library: for a change to an entry's intent, native-failure or note (an
    entry moved to beyond-native), never to its query, which needs a new capture."""
    previous = {entry["id"]: entry for entry in json.loads(EXPECTED.read_text())["entries"]}
    corpus = read_corpus()
    entries = []
    for entry in corpus:
        skeleton = resolve(entry)
        old = previous.get(skeleton["id"])
        if old is None:
            raise SystemExit(f"{skeleton['id']}: no recorded oracle; rerun the generator")
        for key in ("query", "queryFile"):
            if skeleton.get(key) != old.get(key):
                raise SystemExit(f"{skeleton['id']}: {key} changed; rerun the generator")
        skeleton["oracle"] = old["oracle"]
        entries.append(skeleton)
    check_entries(corpus, entries)
    EXPECTED.write_text(json.dumps(expectations_document(entries), indent=2, ensure_ascii=False) + "\n")
    MANIFEST.write_text(json.dumps(manifest(), indent=2) + "\n")
    print(f"rewrote {EXPECTED.relative_to(REPO)} ({len(entries)} entries) from the recorded oracle")


def manifest() -> dict:
    return {
        "schema": SCHEMA,
        "checker": "python3 tools/generate-parser-fixtures.py --check",
        "generator": "python3 tools/generate-parser-fixtures.py",
        "nativeTarget": NATIVE_TARGET,
        "oracle": ORACLE,
        "oracleChoice": (
            "liblbug C API instead of lbug_cli: the v0.22.1 shell right-trims lines, drops blank "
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
    elif sys.argv[1:] == ["--rewrite-skeletons"]:
        rewrite_skeletons()
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
