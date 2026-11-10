#!/usr/bin/env python3
"""Generate/check the scalar expression-engine fixtures (stage 18, tasks 1.1 and 1.2).

Stdlib-only. Three kinds of facts:

* `nativeFacts`: the v0.22.1 source lines the scalar expression engine relies on (evaluator
  families, result-state resolution, eager child evaluation, select, the AND, OR and NOT truth
  tables, checked INT64 arithmetic,
  comparison null and order rules, IS NOT NULL, the date conversion message, counts, hashing),
  each located with `git show v0.22.1:<path>` in the ladybug/ checkout.
* `oracle`: results and exact error messages of a fixed query list, run by the released
  `liblbug` v0.22.1 through its C API (exact query text) on an in-memory database built from a
  fixed list of `CREATE` statements.
* `derivedFromSource`: fixed-width and internal-ID key hashes. They have no Cypher-visible
  native function at the tag, so they are computed here from the cited native formula and are
  not oracle-captured.

`expression-cases.tsv` is a line-oriented rendering of the oracle and derived facts for the Java
tests; it is generated from the manifest and checked against it.

Usage:
    python3 tools/generate-expression-fixtures.py                  # rerun the oracle, rewrite both files
    python3 tools/generate-expression-fixtures.py --check          # re-cite every line at the tag and rerun the oracle
    python3 tools/generate-expression-fixtures.py --check-offline  # manifest, cases file, and coverage only
    python3 tools/generate-expression-fixtures.py --worker <lib>   # internal: oracle queries, JSON on stdin/stdout
"""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
from datetime import date
from pathlib import Path

# The worker runs isolated (-I), so name the shared helper's directory explicitly.
sys.path.insert(0, str(Path(__file__).resolve().parent))
from lbug_oracle import (  # noqa: E402
    NATIVE_TARGET,
    ORACLE_ASSET,
    REPO,
    oracle_library,
)

ROOT = REPO / "fixtures/native-v49/expression"
MANIFEST = ROOT / "expression-fixture-manifest.json"
CASES = ROOT / "expression-cases.tsv"
SCHEMA = "ladybug4j.expression-fixture-manifest/1"
STRING_HASH_FIXTURES = "fixtures/native-v49/string-kernels/oracle-prefix-hashes.jsonl"

# ---------------------------------------------------------------------------------------------
# Native-fact citations: (fact, path, line text[, occurrence]). Without an occurrence the text
# must match exactly one line of the file at the tag.

NATIVE_FACTS = [
    ("evaluator-families", "src/include/expression_evaluator/expression_evaluator.h",
     "enum class EvaluatorType : uint8_t {"),
    ("evaluator-family-case", "src/include/expression_evaluator/expression_evaluator.h",
     "CASE_ELSE = 0,"),
    ("evaluator-family-reference", "src/include/expression_evaluator/expression_evaluator.h",
     "REFERENCE = 8,"),
    ("init-children-then-resolve", "src/expression_evaluator/expression_evaluator.cpp",
     "resolveResultVector(resultSet, storage::MemoryManager::Get(*clientContext));"),
    ("result-state-first-unflat-child", "src/expression_evaluator/expression_evaluator.cpp",
     "resultVector->setState(input->resultVector->state);"),
    ("result-state-all-flat", "src/expression_evaluator/expression_evaluator.cpp",
     "resultVector->state->initOriginalAndSelectedSize(1);"),
    ("eager-children-evaluate", "src/expression_evaluator/function_evaluator.cpp",
     "child->evaluate();", 1),
    ("eager-children-select", "src/expression_evaluator/function_evaluator.cpp",
     "child->evaluate();", 2),
    ("select-without-select-function", "src/expression_evaluator/function_evaluator.cpp",
     "return updateSelectedPos(selVector);"),
    ("select-keeps-valid-true-unflat", "src/include/expression_evaluator/expression_evaluator.h",
     "resultVector->isNull(pos) ? 0 : resultVector->getValue<bool>(pos);", 1),
    ("select-flat-returns-truth", "src/include/expression_evaluator/expression_evaluator.h",
     "return resultVector->isNull(pos) ? 0 : resultVector->getValue<bool>(pos);"),
    ("and-false-dominates", "src/include/function/boolean/boolean_functions.h",
     "if ((!left && !isLeftNull) || (!right && !isRightNull)) {"),
    ("and-null-result", "src/include/function/boolean/boolean_function_executor.h",
     "result.setNull(resPos, result.getValue<uint8_t>(resPos) == NULL_BOOL);"),
    ("not-null-or-negation", "src/include/function/boolean/boolean_functions.h",
     "result = isNull ? NULL_BOOL : !operand;"),
    ("not-null-result", "src/include/function/boolean/boolean_function_executor.h",
     "result.setNull(resultPos, result.getValue<uint8_t>(resultPos) == NULL_BOOL);"),
    ("comparison-null-propagates", "src/include/function/binary_function_executor.h",
     "result.setNull(resPos, left.isNull(lPos) || right.isNull(rPos));"),
    ("comparison-flat-null-all-null", "src/include/function/binary_function_executor.h",
     "const bool allNullsGuaranteed = (rightFlat && right.isNull((*rightSelVector)[0])) ||"),
    ("string-order-memcmp", "src/common/types/string_t.cpp",
     "memcmpResult = memcmp(getData(), rhs.getData(), sharedLen);"),
    ("string-order-longer-greater", "src/common/types/string_t.cpp",
     "return len > rhs.len;"),
    ("internal-id-order", "src/common/types/types.cpp",
     "return (tableID < rhs.tableID) || (tableID == rhs.tableID && offset < rhs.offset);"),
    ("is-not-null", "src/include/function/null/null_functions.h",
     "result = !isNull;"),
    ("is-null", "src/include/function/null/null_functions.h",
     "result = isNull;"),
    ("or-true-dominates", "src/include/function/boolean/boolean_functions.h",
     "if ((left && !isLeftNull) || (right && !isRightNull)) {"),
    ("add-int64-overflow-message", "src/function/arithmetic/add.cpp",
     'throw common::OverflowException{std::format("Value {} + {} is not within INT64 range.",'),
    ("divide-int64-overflow-message", "src/function/arithmetic/divide.cpp",
     'throw common::OverflowException{std::format("Value {} / {} is not within INT64 range.",'),
    ("modulo-int64-overflow-message", "src/function/arithmetic/modulo.cpp",
     'throw common::OverflowException{std::format("Value {} % {} is not within INT64 range.",'),
    ("negate-int64-overflow-message", "src/function/arithmetic/negate.cpp",
     '"Value {} cannot be negated within INT64 range.", common::TypeUtils::toString(input))};'),
    ("arithmetic-skips-null-rows", "src/include/function/binary_function_executor.h",
     "if (!result.isNull(resPos)) {", 1),
    ("unary-null-propagates", "src/include/function/unary_function_executor.h",
     "result.setNull(resultPos, operand.isNull(operandPos));"),
    ("date-conversion-message", "src/common/types/date_t.cpp",
     'throw ConversionException("Error occurred during parsing date. Given: \\"" +'),
    ("date-conversion-message-tail", "src/common/types/date_t.cpp",
     '"\\". Expected format: (YYYY-MM-DD)");'),
    ("count-multiplicity-times-non-null", "src/function/aggregate/count.cpp",
     "addToCount(state_, multiplicity * input->countNonNull());"),
    ("count-node-by-internal-id", "src/function/aggregate/count.cpp",
     "return arg->constCast<NodeExpression>().getInternalID();"),
    ("count-star-multiplicity", "src/function/aggregate/count_star.cpp",
     "addToCount(state_, multiplicity);", 1),
    ("count-non-null-over-selection", "src/common/vector/value_vector.cpp",
     "uint32_t ValueVector::countNonNull() const {"),
    ("distinct-skips-null", "src/processor/operator/aggregate/aggregate_hash_table.cpp",
     "if (vectors.back()->isNull(i)) {"),
    ("murmurhash64", "src/include/function/hash/hash_functions.h",
     "x *= 0xd6e8feb86659fd93U;", 1),
    ("null-hash", "src/include/function/hash/hash_functions.h",
     "constexpr const uint64_t NULL_HASH = UINT64_MAX;"),
    ("null-key-hash", "src/include/function/hash/hash_functions.h",
     "result = NULL_HASH;"),
    ("combine-hash", "src/include/function/hash/hash_functions.h",
     "return (a * UINT64_C(0xbf58476d1ce4e5b9)) ^ b;"),
    ("internal-id-hash", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(key.offset) ^ murmurhash64(key.tableID);"),
    ("bool-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const bool& key, common::hash_t& result) {"),
    ("int64-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const int64_t& key, common::hash_t& result) {"),
    ("int32-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const int32_t& key, common::hash_t& result) {"),
    ("string-hash-tail", "src/include/function/hash/hash_functions.h",
     "hashValue = lbug::function::combineHashScalar(hashValue, lbug::function::murmurhash64(last));"),
    ("keys-combine-left-to-right", "src/processor/result/base_hash_table.cpp",
     "VectorHashFunction::combineHash(*hashVector, hashVector->state->getSelVector(),"),
]


def native_facts() -> list[dict]:
    """Locate every cited source line at the pinned tag (needs the ladybug/ checkout)."""
    facts = []
    sources: dict[str, list[str]] = {}
    for fact, path, text, *occurrence in NATIVE_FACTS:
        if path not in sources:
            shown = subprocess.run(
                ["git", "-C", str(REPO / "ladybug"), "show", f"{NATIVE_TARGET['tag']}:{path}"],
                capture_output=True, text=True, timeout=60)
            if shown.returncode:
                raise SystemExit(f"git show {NATIVE_TARGET['tag']}:{path} failed: {shown.stderr}")
            sources[path] = shown.stdout.splitlines()
        lines = [n for n, line in enumerate(sources[path], 1) if text in line]
        wanted = occurrence[0] if occurrence else 1
        if len(lines) < wanted or (not occurrence and len(lines) != 1):
            raise SystemExit(f"native fact {fact!r}: {len(lines)} matching lines in {path}")
        facts.append({"fact": fact, "path": path, "line": lines[wanted - 1], "text": text})
    return facts


# ---------------------------------------------------------------------------------------------
# Oracle database and query list

# (id, i, d, s, b); None is NULL. Strings cover the empty string, a proper prefix ('a' < 'ab'),
# bytes above 0x7F ('é' is c3 a9 and sorts after 'z'), a four-byte emoji, and a long value.
VALUE_ROWS = [
    (0, 0, "1970-01-01", "", True),
    (1, -1, "1969-12-31", "a", False),
    (2, 9223372036854775807, "2000-02-29", "ab", True),
    (3, -9223372036854775807, "1900-03-01", "abc", False),
    (4, 42, "2262-04-11", "b", None),
    (5, None, None, None, True),
    (6, 42, "1990-05-17", "é", False),
    (7, 7, "1970-01-02", "abcdefghijklmnopqrstuvwxyz", None),
    (8, -7, "0001-01-01", "z🦋", True),
]
# INT64 operands of the arithmetic pair table A (change 119): every ordered pair of these values
# is one row, captured per operator as a value or the native error message.
ARITHMETIC_VALUES = [-9223372036854775808, 9223372036854775807, 0, 1, -1, 2, -2, 7, -7, None]
ARITHMETIC_OPERATORS = [("ADD", "+"), ("SUBTRACT", "-"), ("MULTIPLY", "*"), ("DIVIDE", "/"),
                        ("MODULO", "%")]
ARITHMETIC_PAIRS = [(left, right) for left in ARITHMETIC_VALUES for right in ARITHMETIC_VALUES]
OTHER_TABLE_ROWS = 3
VALID_DATE_STRINGS = [
    "2020-01-01", " 2020-01-02 ", "2020/1/3", "2020 01 04", "2020\\01\\05", "1-1-1",
    "1969-12-31", "2000-02-29", "9999-12-31", "\t1970-01-01\n",
]
INVALID_DATE_STRINGS = [
    "1990-13-01", "2021-02-29", "abc", "", "2020-01-01x", "2020-01/02", "-2020-01-01", "2020-1",
]
COLUMNS = {"INT64": "i", "DATE": "d", "STRING": "s", "BOOL": "b"}
OPERATORS = [("EQUALS", "="), ("NOT_EQUALS", "<>"), ("LESS_THAN", "<"),
             ("LESS_THAN_EQUALS", "<="), ("GREATER_THAN", ">"), ("GREATER_THAN_EQUALS", ">=")]


def cypher_string(text: str) -> str:
    return '"' + text.replace("\\", "\\\\").replace('"', '\\"') + '"'


def literal(value, kind: str) -> str:
    if value is None:
        return "NULL"
    if kind == "d":
        return f"date({cypher_string(value)})"
    if kind == "s":
        return cypher_string(value)
    if kind == "b":
        return "true" if value else "false"
    return str(value)


def setup_statements() -> list[str]:
    statements = [
        "CREATE NODE TABLE V(id INT64 PRIMARY KEY, i INT64, d DATE, s STRING, b BOOL);",
        "CREATE NODE TABLE W(id INT64 PRIMARY KEY);",
        "CREATE NODE TABLE DS(id INT64 PRIMARY KEY, s STRING);",
        "CREATE NODE TABLE DI(id INT64 PRIMARY KEY, s STRING);",
        "CREATE NODE TABLE A(id INT64 PRIMARY KEY, l INT64, r INT64);",
    ]
    for row in VALUE_ROWS:
        fields = ", ".join(f"{name}: {literal(value, name)}"
                           for name, value in zip(("id", "i", "d", "s", "b"), row)
                           if value is not None)
        statements.append(f"CREATE (:V {{{fields}}});")
    for index in range(OTHER_TABLE_ROWS):
        statements.append(f"CREATE (:W {{id: {index}}});")
    for index, text in enumerate(VALID_DATE_STRINGS + [None]):
        fields = f"id: {index}" + ("" if text is None else f", s: {cypher_string(text)}")
        statements.append(f"CREATE (:DS {{{fields}}});")
    for index, text in enumerate(INVALID_DATE_STRINGS):
        statements.append(f"CREATE (:DI {{id: {index}, s: {cypher_string(text)}}});")
    for index, (left, right) in enumerate(ARITHMETIC_PAIRS):
        # INT64 minimum has no literal; it is written as an in-range subtraction.
        fields = f"id: {index}" + "".join(
            f", {name}: {int64_literal(value)}"
            for name, value in (("l", left), ("r", right)) if value is not None)
        statements.append(f"CREATE (:A {{{fields}}});")
    return statements


def int64_literal(value: int) -> str:
    return "-9223372036854775807 - 1" if value == -9223372036854775808 else str(value)


def queries() -> list[tuple[str, str]]:
    out = []
    for type_name, column in COLUMNS.items():
        tests = ", ".join(f"x.{column} {symbol} y.{column}" for _, symbol in OPERATORS)
        out.append((f"compare-{type_name}",
                    f"MATCH (x:V), (y:V) RETURN x.id, y.id, {tests} ORDER BY x.id, y.id;"))
    tests = ", ".join(f"id(x) {symbol} id(y)" for _, symbol in OPERATORS)
    out.append(("compare-INTERNAL_ID",
                f"MATCH (x:V:W), (y:V:W) RETURN id(x), id(y), {tests} "
                "ORDER BY label(x), x.id, label(y), y.id;"))
    out.append(("and", "MATCH (x:V), (y:V) RETURN x.id, y.id, x.b AND y.b ORDER BY x.id, y.id;"))
    out.append(("or", "MATCH (x:V), (y:V) RETURN x.id, y.id, x.b OR y.b ORDER BY x.id, y.id;"))
    out.append(("not", "MATCH (x:V) RETURN x.id, NOT x.b ORDER BY x.id;"))
    out.append(("is-null",
                "MATCH (x:V) RETURN x.id, x.i IS NULL, x.d IS NULL, x.s IS NULL, "
                "x.b IS NULL ORDER BY x.id;"))
    out.append(("is-not-null",
                "MATCH (x:V) RETURN x.id, x.i IS NOT NULL, x.d IS NOT NULL, x.s IS NOT NULL, "
                "x.b IS NOT NULL ORDER BY x.id;"))
    out.append(("contains",
                "MATCH (x:V), (y:V) RETURN x.id, y.id, x.s CONTAINS y.s ORDER BY x.id, y.id;"))
    out.append(("to-date", "MATCH (x:DS) RETURN x.id, date(x.s) ORDER BY x.id;"))
    for index in range(len(INVALID_DATE_STRINGS)):
        out.append((f"to-date-error-{index}", f"MATCH (x:DI) WHERE x.id = {index} RETURN date(x.s);"))
    out.append(("to-date-first-error", "MATCH (x:DI) RETURN date(x.s);"))
    # One row per query, so native's error does not depend on the other rows of a batch.
    for index in range(len(ARITHMETIC_PAIRS)):
        for operator, symbol in ARITHMETIC_OPERATORS:
            out.append((f"arith-{operator}-{index}",
                        f"MATCH (a:A) WHERE a.id = {index} RETURN a.l {symbol} a.r;"))
    for index, value in enumerate(ARITHMETIC_VALUES):
        out.append((f"negate-{index}", f"MATCH (a:A) WHERE a.id = {index * len(ARITHMETIC_VALUES)} "
                                       "RETURN -a.l;"))
    out.append(("arith-first-error", "MATCH (a:A) RETURN a.l / a.r;"))
    # CASE results that cannot fail, so they do not depend on batch makeup (design D8).
    out.append(("case-string",
                "MATCH (x:V) RETURN x.id, CASE WHEN x.i > 0 THEN 'pos' WHEN x.i > -5 THEN 'small' "
                "ELSE 'neg' END ORDER BY x.id;"))
    out.append(("case-int64",
                "MATCH (x:V) RETURN x.id, CASE x.b WHEN true THEN x.i WHEN false THEN 0 END "
                "ORDER BY x.id;"))
    out.append(("count", "MATCH (x:V) RETURN count(x.i), count(x.d), count(x.s), count(x.b), count(*);"))
    out.append(("count-multiplicity",
                "MATCH (x:V), (y:W) RETURN count(x.i), count(x.d), count(x.s), count(x.b), count(*);"))
    return out


def worker(library_path: str) -> None:
    """Run the setup statements, then every query; print rows or error messages as JSON."""
    import ctypes

    from lbug_capi import (
        FlatTuple,
        QueryResult,
        Value,
        close,
        load,
        open_in_memory,
        string_result,
        version,
    )

    request = json.loads(sys.stdin.read())
    lib = load(library_path)
    database, connection = open_in_memory(lib)

    def run(query: str) -> dict:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        if not lib.lbug_query_result_is_success(ctypes.byref(result)):
            message = string_result(lib, lib.lbug_query_result_get_error_message(ctypes.byref(result)))
            lib.lbug_query_result_destroy(ctypes.byref(result))
            return {"error": message}
        columns = lib.lbug_query_result_get_num_columns(ctypes.byref(result))
        rows = []
        while lib.lbug_query_result_has_next(ctypes.byref(result)):
            row = FlatTuple()
            lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
            values = []
            for index in range(columns):
                value = Value()
                lib.lbug_flat_tuple_get_value(ctypes.byref(row), ctypes.c_uint64(index),
                                              ctypes.byref(value))
                values.append(None if lib.lbug_value_is_null(ctypes.byref(value)) else
                              string_result(lib, lib.lbug_value_to_string(ctypes.byref(value))))
                lib.lbug_value_destroy(ctypes.byref(value))
            lib.lbug_flat_tuple_destroy(ctypes.byref(row))
            rows.append(values)
        lib.lbug_query_result_destroy(ctypes.byref(result))
        return {"rows": rows}

    for statement in request["setup"]:
        answer = run(statement)
        if "error" in answer:
            raise SystemExit(f"setup failed: {statement}: {answer['error']}")
    answers = [run(query) for query in request["queries"]]
    close(lib, database, connection)
    print(json.dumps({"version": version(lib), "answers": answers}))


def run_oracle(library: Path) -> list[dict]:
    named = queries()
    request = {"setup": setup_statements(), "queries": [query for _, query in named]}
    with tempfile.TemporaryDirectory(prefix="expression-oracle-") as scratch:
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library)],
            input=json.dumps(request), text=True, capture_output=True, cwd=scratch, timeout=300)
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    return [{"name": name, "query": query, **outcome}
            for (name, query), outcome in zip(named, answer["answers"])]


# ---------------------------------------------------------------------------------------------
# Source-derived hashes: a direct port of the cited hash_functions.h formulas.

MASK = (1 << 64) - 1


def murmurhash64(x: int) -> int:
    x &= MASK
    x ^= x >> 32
    x = (x * 0xd6e8feb86659fd93) & MASK
    x ^= x >> 32
    x = (x * 0xd6e8feb86659fd93) & MASK
    x ^= x >> 32
    return x


def combine(a: int, b: int) -> int:
    return ((a * 0xbf58476d1ce4e5b9) & MASK) ^ b


def string_hash(data: bytes) -> int:
    value = 0
    whole = len(data) // 8 * 8
    for start in range(0, whole, 8):
        value = combine(value, murmurhash64(int.from_bytes(data[start:start + 8], "little")))
    return combine(value, murmurhash64(int.from_bytes(data[whole:], "little")))


def derived_hashes() -> dict:
    keys = []
    for value in (True, False):
        keys.append({"type": "BOOL", "value": value, "hash": f"{murmurhash64(int(value)):016x}"})
    for value in (0, 1, -1, 42, -7, 9223372036854775807, -9223372036854775808):
        keys.append({"type": "INT64", "value": value, "hash": f"{murmurhash64(value):016x}"})
    for value in (0, 1, -1, 10957, -25567, 2147483647, -2147483648):
        keys.append({"type": "DATE", "value": value, "hash": f"{murmurhash64(value):016x}"})
    for table, offset in ((0, 0), (0, 1), (1, 0), (3, 12345), (2**64 - 1, 2**64 - 1)):
        keys.append({"type": "INTERNAL_ID", "value": [table, offset],
                     "hash": f"{murmurhash64(offset) ^ murmurhash64(table):016x}"})
    combines = []
    for left_type, left, right_type, right in (("INT64", 42, "DATE", 10957),
                                               ("INT64", -1, "BOOL", True),
                                               ("DATE", 0, "INT64", -7)):
        left_hash = murmurhash64(int(left))
        right_hash = murmurhash64(int(right))
        combines.append({"left": {"type": left_type, "value": left},
                         "right": {"type": right_type, "value": right},
                         "hash": f"{combine(left_hash, right_hash):016x}"})
    # A null key hashes to NULL_HASH before it is combined.
    combines.append({"left": {"type": "INT64", "value": None},
                     "right": {"type": "INT64", "value": 5},
                     "hash": f"{combine(MASK, murmurhash64(5)):016x}"})
    return {
        "nullHash": f"{MASK:016x}",
        "citations": ["murmurhash64", "null-hash", "null-key-hash", "combine-hash",
                      "internal-id-hash", "bool-hash", "int64-hash", "int32-hash",
                      "keys-combine-left-to-right"],
        "stringHashes": STRING_HASH_FIXTURES,
        "keys": keys,
        "combines": combines,
    }


# ---------------------------------------------------------------------------------------------
# Cases file: the oracle and derived facts as one tab-separated record per line. Strings are
# hex-encoded UTF-8, dates are day counts, booleans are true/false, and NULL is \N.

NULL = "\\N"


def days(text: str) -> int:
    return date.fromisoformat(text).toordinal() - date(1970, 1, 1).toordinal()


def hex_text(text: str | None) -> str:
    return NULL if text is None else text.encode().hex()


def truth(value: str | None) -> str:
    if value is None:
        return NULL
    return {"True": "true", "False": "false"}[value]


def node_id(rendered: str) -> tuple[str, str]:
    table, offset = rendered.split(":")
    return table, offset


def cases(document: dict) -> list[str]:
    lines = ["# generated by tools/generate-expression-fixtures.py from expression-fixture-manifest.json"]
    for identifier, i, d, s, b in VALUE_ROWS:
        lines.append("\t".join(["row", str(identifier), NULL if i is None else str(i),
                                NULL if d is None else str(days(d)), hex_text(s),
                                NULL if b is None else str(b).lower()]))
    results = {entry["name"]: entry for entry in document["oracle"]["results"]}
    for type_name in COLUMNS:
        for x, y, *outcomes in results[f"compare-{type_name}"]["rows"]:
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                lines.append("\t".join(["compare", type_name, operator, x, y, truth(outcome)]))
    for x, y, *outcomes in results["compare-INTERNAL_ID"]["rows"]:
        for (operator, _), outcome in zip(OPERATORS, outcomes):
            lines.append("\t".join(["compare-id", operator, *node_id(x), *node_id(y),
                                    truth(outcome)]))
    for x, y, outcome in results["and"]["rows"]:
        lines.append("\t".join(["and", x, y, truth(outcome)]))
    for x, y, outcome in results["or"]["rows"]:
        lines.append("\t".join(["or", x, y, truth(outcome)]))
    for identifier, outcome in results["not"]["rows"]:
        lines.append("\t".join(["not", identifier, truth(outcome)]))
    for identifier, *outcomes in results["is-not-null"]["rows"]:
        for type_name, outcome in zip(COLUMNS, outcomes):
            lines.append("\t".join(["is-not-null", type_name, identifier, truth(outcome)]))
    for identifier, *outcomes in results["is-null"]["rows"]:
        for type_name, outcome in zip(COLUMNS, outcomes):
            lines.append("\t".join(["is-null", type_name, identifier, truth(outcome)]))
    for index, (left, right) in enumerate(ARITHMETIC_PAIRS):
        operands = [NULL if value is None else str(value) for value in (left, right)]
        for operator, _ in ARITHMETIC_OPERATORS:
            entry = results[f"arith-{operator}-{index}"]
            if "error" in entry:
                lines.append("\t".join(["arith-error", operator, *operands, entry["error"]]))
            else:
                ((value,),) = entry["rows"]
                lines.append("\t".join(["arith", operator, *operands,
                                        NULL if value is None else value]))
    for index, value in enumerate(ARITHMETIC_VALUES):
        operand = NULL if value is None else str(value)
        entry = results[f"negate-{index}"]
        if "error" in entry:
            lines.append("\t".join(["negate-error", operand, entry["error"]]))
        else:
            ((negated,),) = entry["rows"]
            lines.append("\t".join(["negate", operand, NULL if negated is None else negated]))
    lines.append("\t".join(["arith-first-error", results["arith-first-error"]["error"]]))
    for name in ("case-string", "case-int64"):
        for identifier, outcome in results[name]["rows"]:
            lines.append("\t".join([name, identifier, NULL if outcome is None else outcome]))
    for x, y, outcome in results["contains"]["rows"]:
        lines.append("\t".join(["contains", x, y, truth(outcome)]))
    for identifier, outcome in results["to-date"]["rows"]:
        text = (VALID_DATE_STRINGS + [None])[int(identifier)]
        lines.append("\t".join(["to-date", hex_text(text),
                                NULL if outcome is None else str(days(outcome))]))
    for index, text in enumerate(INVALID_DATE_STRINGS):
        lines.append("\t".join(["to-date-error", hex_text(text),
                                results[f"to-date-error-{index}"]["error"]]))
    lines.append("\t".join(["to-date-first-error", results["to-date-first-error"]["error"]]))
    for name, multiplicity in (("count", 1), ("count-multiplicity", OTHER_TABLE_ROWS)):
        (row,) = results[name]["rows"]
        for type_name, count in zip(list(COLUMNS) + ["STAR"], row):
            lines.append("\t".join(["count", type_name, str(multiplicity), count]))
    hashes = document["derivedFromSource"]
    for key in hashes["keys"]:
        value = key["value"]
        rendered = (f"{value[0]}:{value[1]}" if key["type"] == "INTERNAL_ID"
                    else str(value).lower())
        lines.append("\t".join(["hash", key["type"], rendered, key["hash"]]))
    for entry in hashes["combines"]:
        rendered = [NULL if side["value"] is None else str(side["value"]).lower()
                    for side in (entry["left"], entry["right"])]
        lines.append("\t".join(["combine", entry["left"]["type"], rendered[0],
                                entry["right"]["type"], rendered[1], entry["hash"]]))
    return lines


def cases_text(document: dict) -> str:
    return "\n".join(cases(document)) + "\n"


# ---------------------------------------------------------------------------------------------
# Manifest


def manifest(facts: list[dict], results: list[dict], cases_sha: str) -> dict:
    return {
        "schema": SCHEMA,
        "generator": "python3 tools/generate-expression-fixtures.py",
        "checker": "python3 tools/generate-expression-fixtures.py --check",
        "offlineChecker": "python3 tools/generate-expression-fixtures.py --check-offline",
        "nativeTarget": NATIVE_TARGET,
        "oracle": {
            **ORACLE_ASSET,
            "entryPoint": "lbug_connection_query on an in-memory database",
            "source": "released binary used as-is; no compilation performed",
            "setup": setup_statements(),
            "results": results,
        },
        "derivedFromSource": derived_hashes(),
        "casesFile": {"path": CASES.name, "sha256": cases_sha},
        "nativeFacts": facts,
    }


def coverage(document: dict) -> list[str]:
    problems = []
    results = {entry["name"]: entry for entry in document["oracle"]["results"]}
    if [entry["name"] for entry in document["oracle"]["results"]] != [n for n, _ in queries()]:
        problems.append("oracle results differ from the generator's query list")
    for name, entry in results.items():
        if name.startswith(("arith-", "negate-")):
            if name == "arith-first-error" and "error" not in entry:
                problems.append(f"{name}: expected an error")
            continue
        expect_error = name.startswith("to-date-error-") or name == "to-date-first-error"
        if expect_error != ("error" in entry):
            problems.append(f"{name}: expected {'an error' if expect_error else 'rows'}")
    if {row[4] for row in VALUE_ROWS} != {True, False, None}:
        problems.append("AND and NOT inputs do not cover true, false and null")
    if [fact["fact"] for fact in document["nativeFacts"]] != [fact[0] for fact in NATIVE_FACTS]:
        problems.append("nativeFacts do not match the generator's cited facts")
    return problems


def generate() -> None:
    facts = native_facts()
    results = run_oracle(oracle_library())
    ROOT.mkdir(parents=True, exist_ok=True)
    draft = manifest(facts, results, "")
    text = cases_text(draft)
    document = manifest(facts, results, hashlib.sha256(text.encode()).hexdigest())
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    CASES.write_text(text)
    MANIFEST.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n")
    print(f"wrote {MANIFEST.relative_to(REPO)} ({len(facts)} facts, {len(results)} queries) and "
          f"{CASES.relative_to(REPO)} ({text.count(chr(10))} lines)")


def check(offline: bool) -> None:
    recorded = json.loads(MANIFEST.read_text())
    problems = coverage(recorded)
    cited = [(fact["fact"], fact["path"], fact["text"]) for fact in recorded["nativeFacts"]]
    if cited != [tuple(fact[:3]) for fact in NATIVE_FACTS]:
        problems.append("manifest nativeFacts do not match the generator's cited facts")
    expected_text = cases_text(recorded)
    if not CASES.is_file() or CASES.read_text() != expected_text:
        problems.append(f"{CASES.name} is stale or was hand-edited")
    if recorded != manifest(recorded["nativeFacts"], recorded["oracle"]["results"],
                            hashlib.sha256(expected_text.encode()).hexdigest()):
        problems.append("manifest is stale or was hand-edited")
    if not offline and not problems:
        if native_facts() != recorded["nativeFacts"]:
            problems.append("cited native lines moved or changed at the tag")
        if run_oracle(oracle_library()) != recorded["oracle"]["results"]:
            problems.append("the oracle no longer reproduces the recorded results")
    for problem in problems:
        print(f"FAIL {problem}")
    if problems:
        raise SystemExit(1)
    mode = "offline" if offline else "cited lines and oracle results reproduced"
    print(f"expression fixtures OK ({len(cited)} facts, {mode})")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(sys.argv[2])
    elif sys.argv[1:] == ["--check"]:
        check(offline=False)
    elif sys.argv[1:] == ["--check-offline"]:
        check(offline=True)
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
