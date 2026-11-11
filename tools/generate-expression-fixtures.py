#!/usr/bin/env python3
"""Generate/check the scalar expression-engine fixtures (stage 18, tasks 1.1 and 1.2).

Stdlib-only. Three kinds of facts:

* `nativeFacts`: the v0.22.1 source lines the scalar expression engine relies on (evaluator
  families, result-state resolution, eager child evaluation, select, the AND, OR and NOT truth
  tables, checked INT64 arithmetic, checked and wrapping arithmetic and casts over the other
  integer widths,
  comparison null and order rules, IS NOT NULL, the date conversion message, counts, hashing,
  and the floating comparisons, arithmetic, power, casts and hashes),
  each located with `git show v0.22.1:<path>` in the ladybug/ checkout.
* `oracle`: results and exact error messages of a fixed query list, run by the released
  `liblbug` v0.22.1 through its C API (exact query text) on an in-memory database built from a
  fixed list of `CREATE` statements.
  Floating results are recorded as their raw IEEE bits (lowercase hex), read through
  `lbug_value_get_float`/`_double`, never through the value's text.
* `derivedFromSource`: fixed-width, floating and internal-ID key hashes. They have no Cypher-visible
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
import math
import struct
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
    ("add-int8-overflow-message", "src/function/arithmetic/add.cpp",
     'throw common::OverflowException{std::format("Value {} + {} is not within INT8 range.",'),
    ("add-uint8-overflow-message", "src/function/arithmetic/add.cpp",
     'throw common::OverflowException{std::format("Value {} + {} is not within UINT8 range.",'),
    ("add-uint64-overflow-message", "src/function/arithmetic/add.cpp",
     'throw common::OverflowException{std::format("Value {} + {} is not within UINT64 range.",'),
    ("negate-int8-overflow-message", "src/function/arithmetic/negate.cpp",
     'throw common::OverflowException{std::format("Value {} cannot be negated within INT8 range.",'),
    ("negate-unsigned-wraps", "src/include/function/arithmetic/negate.h",
     "result = -input;"),
    ("cast-int8-overflow-message", "src/include/function/cast/functions/cast_functions.h",
     'throw common::OverflowException{std::format("Value {} is not within INT8 range",'),
    ("cast-uint64-overflow-message", "src/include/function/cast/functions/cast_functions.h",
     'throw common::OverflowException{std::format("Value {} is not within UINT64 range",'),
    ("cast-int64-overflow-message", "src/include/function/cast/functions/cast_functions.h",
     'throw common::OverflowException{std::format("Value {} is not within INT64 range",', 1),
    ("murmurhash64-takes-uint64", "src/include/function/hash/hash_functions.h",
     "inline common::hash_t murmurhash64(uint64_t x) {"),
    ("int16-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const int16_t& key, common::hash_t& result) {"),
    ("int8-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const int8_t& key, common::hash_t& result) {"),
    ("uint64-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const uint64_t& key, common::hash_t& result) {"),
    ("uint32-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const uint32_t& key, common::hash_t& result) {"),
    ("uint16-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const uint16_t& key, common::hash_t& result) {"),
    ("uint8-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const uint8_t& key, common::hash_t& result) {"),
    ("less-than-negates-greater-equals", "src/include/function/comparison/comparison_functions.h",
     "GreaterThanEquals::operation(left, right, result, leftVector, rightVector);"),
    ("less-equals-negates-greater", "src/include/function/comparison/comparison_functions.h",
     "GreaterThan::operation(left, right, result, leftVector, rightVector);"),
    ("power-is-c-pow", "src/include/function/arithmetic/arithmetic_functions.h",
     "result = pow(left, right);"),
    ("modulo-is-fmod", "src/include/function/arithmetic/modulo.h",
     "result = fmod(left, right);"),
    ("float-to-integer-range-check", "src/include/function/cast/functions/numeric_cast.h",
     "if (!(value >= min && value < max)) {"),
    ("float-to-integer-rounds-half-even", "src/include/function/cast/functions/numeric_cast.h",
     "result = std::nearbyint(value);"),
    ("float-to-double-unchecked", "src/include/function/cast/functions/numeric_cast.h",
     "result = double(input);"),
    ("double-to-float-unchecked", "src/include/function/cast/functions/numeric_cast.h",
     "result = float(input);"),
    ("cast-int32-overflow-message", "src/include/function/cast/functions/cast_functions.h",
     'throw common::OverflowException{std::format("Value {} is not within INT32 range",'),
    ("double-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const double& key, common::hash_t& result) {"),
    ("float-hash", "src/include/function/hash/hash_functions.h",
     "inline void Hash::operation(const float& key, common::hash_t& result) {"),
    ("floating-zero-hash", "src/include/function/hash/hash_functions.h",
     "if (key == 0) {", 1),
    ("double-hash-bits", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(*reinterpret_cast<const uint64_t*>(&key));"),
    ("float-hash-bits", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(*reinterpret_cast<const uint32_t*>(&key));"),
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
# Integer widths other than INT64 (change 121), by native type name: (minimum, maximum). Each
# width gets an operand pair table I_<type> holding every ordered pair of its values, captured
# per comparison, arithmetic operator and negation.
INTEGER_WIDTHS = {
    "INT32": (-(2**31), 2**31 - 1),
    "INT16": (-(2**15), 2**15 - 1),
    "INT8": (-(2**7), 2**7 - 1),
    "UINT64": (0, 2**64 - 1),
    "UINT32": (0, 2**32 - 1),
    "UINT16": (0, 2**16 - 1),
    "UINT8": (0, 2**8 - 1),
}
INT64_RANGE = (-(2**63), 2**63 - 1)
# Cast targets; a SERIAL target holds an INT64 value.
CAST_TARGETS = ["INT64", *INTEGER_WIDTHS, "SERIAL"]


def width_values(type_name: str) -> list:
    """Minimum, maximum, 0, +-1, +-2 and null, within the type's range."""
    low, high = INTEGER_WIDTHS[type_name]
    values = []
    for value in (low, high, 0, 1, -1, 2, -2):
        if low <= value <= high and value not in values:
            values.append(value)
    return values + [None]


def width_pairs(type_name: str) -> list:
    values = width_values(type_name)
    return [(left, right) for left in values for right in values]


def cast_values(type_name: str) -> list:
    """Each source value of a cast table C_<type>: every width's bounds and their neighbours,
    0 and +-1, +-2, within the source range, then null."""
    low, high = INTEGER_WIDTHS.get(type_name, INT64_RANGE)
    candidates = [0, 1, -1, 2, -2]
    for bound_low, bound_high in [INT64_RANGE, *INTEGER_WIDTHS.values()]:
        candidates += [bound_low, bound_low - 1, bound_high, bound_high + 1]
    values = []
    for value in sorted(set(candidates)):
        if low <= value <= high:
            values.append(value)
    return values + [None]


# Floating types (change 122). Operand values are Cypher DOUBLE expressions; a FLOAT column
# stores them through native's DOUBLE -> FLOAT cast. `0.0 / 0.0` is the x86-64 default NaN
# (sign bit set, native text `-nan`) and its negation the positive quiet NaN.
FLOATING_TYPES = ["FLOAT", "DOUBLE"]
FLOATING_FORMATS = {"FLOAT": ">f", "DOUBLE": ">d"}
FLOATING_EXTREMES = {
    "FLOAT": ("1e-45", "3.4028234663852886e38"),
    "DOUBLE": ("5e-324", "1.7976931348623157e308"),
}


def floating_pair_values(type_name: str) -> list:
    """The operands of an operand pair table F_<type>: NaN of both signs, signed zeros and
    infinities, the smallest subnormal and the largest finite value of both signs, small
    values and halves, then null."""
    subnormal, largest = FLOATING_EXTREMES[type_name]
    return ["0.0 / 0.0", "-(0.0 / 0.0)", "0.0", "-0.0", "1e400", "-1e400", subnormal,
            f"-{subnormal}", largest, f"-{largest}", "1.0", "-1.0", "0.5", "-0.5", "1.5", "-2.5",
            "127.6", "0.1", "3.0", None]


def floating_pairs(type_name: str) -> list:
    values = floating_pair_values(type_name)
    return [(left, right) for left in values for right in values]


def floating_cast_values() -> list:
    """The sources of a cast table FC_<type>: the pair operands, more halves (native rounds
    half to even), and for every integer target width its bounds, the bounds +-1, the minimum
    -0.5 and the maximum +0.4, +0.5 (native checks the range before rounding), then null."""
    values = [v for v in floating_pair_values("DOUBLE") if v is not None]
    values += [*FLOATING_EXTREMES["FLOAT"], "-1.5", "2.5", "-0.4", "127.4", "255.5"]
    for low, high in [INT64_RANGE, *INTEGER_WIDTHS.values()]:
        # `{low}.5` is low - 0.5 for a negative low.
        for value in (f"{low - 1}.0", f"{low}.5" if low < 0 else "-0.5", f"{low}.0",
                      f"{high}.0", f"{high}.4", f"{high}.5", f"{high + 1}.0"):
            if value not in values:
                values.append(value)
    return values + [None]


# The SERIAL arithmetic overload, which native selects for an INT64 column with an INT8 column:
# table SR pairs the INT64 operands of table A with the INT8 operands.
SERIAL_PAIRS = [(left, right) for left in ARITHMETIC_VALUES for right in width_values("INT8")]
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
        "CREATE NODE TABLE SR(id SERIAL PRIMARY KEY, l INT64, r INT8);",
        "CREATE NODE TABLE C_INT64(id INT64 PRIMARY KEY, v INT64);",
    ]
    for type_name in FLOATING_TYPES:
        statements.append(f"CREATE NODE TABLE F_{type_name}(id INT64 PRIMARY KEY, l {type_name}, "
                          f"r {type_name});")
        statements.append(f"CREATE NODE TABLE FC_{type_name}(id INT64 PRIMARY KEY, v {type_name});")
    for type_name in INTEGER_WIDTHS:
        statements.append(f"CREATE NODE TABLE I_{type_name}(id INT64 PRIMARY KEY, l {type_name}, "
                          f"r {type_name});")
        statements.append(f"CREATE NODE TABLE C_{type_name}(id INT64 PRIMARY KEY, v {type_name});")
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
    # SERIAL ids are assigned in creation order, from 0.
    for left, right in SERIAL_PAIRS:
        fields = ", ".join(f"{name}: {int64_literal(value)}"
                           for name, value in (("l", left), ("r", right)) if value is not None)
        statements.append(f"CREATE (:SR {{{fields}}});")
    for type_name in INTEGER_WIDTHS:
        for index, (left, right) in enumerate(width_pairs(type_name)):
            fields = f"id: {index}" + "".join(
                f", {name}: {int64_literal(value)}"
                for name, value in (("l", left), ("r", right)) if value is not None)
            statements.append(f"CREATE (:I_{type_name} {{{fields}}});")
    for type_name in ["INT64", *INTEGER_WIDTHS]:
        for index, value in enumerate(cast_values(type_name)):
            field = "" if value is None else f", v: {int64_literal(value)}"
            statements.append(f"CREATE (:C_{type_name} {{id: {index}{field}}});")
    for type_name in FLOATING_TYPES:
        for index, (left, right) in enumerate(floating_pairs(type_name)):
            fields = f"id: {index}" + "".join(
                f", {name}: {value}" for name, value in (("l", left), ("r", right))
                if value is not None)
            statements.append(f"CREATE (:F_{type_name} {{{fields}}});")
        for index, value in enumerate(floating_cast_values()):
            field = "" if value is None else f", v: {value}"
            statements.append(f"CREATE (:FC_{type_name} {{id: {index}{field}}});")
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
    for type_name in INTEGER_WIDTHS:
        table = f"I_{type_name}"
        tests = ", ".join(f"a.l {symbol} a.r" for _, symbol in OPERATORS)
        out.append((f"int-compare-{type_name}",
                    f"MATCH (a:{table}) RETURN a.id, {tests} ORDER BY a.id;"))
        for index in range(len(width_pairs(type_name))):
            for operator, symbol in ARITHMETIC_OPERATORS:
                out.append((f"int-arith-{type_name}-{operator}-{index}",
                            f"MATCH (a:{table}) WHERE a.id = {index} RETURN a.l {symbol} a.r;"))
        count = len(width_values(type_name))
        for index in range(count):
            out.append((f"int-negate-{type_name}-{index}",
                        f"MATCH (a:{table}) WHERE a.id = {index * count} RETURN -a.l;"))
    for index in range(len(SERIAL_PAIRS)):
        for operator, symbol in ARITHMETIC_OPERATORS:
            out.append((f"int-arith-SERIAL-{operator}-{index}",
                        f"MATCH (a:SR) WHERE a.id = {index} RETURN a.l {symbol} a.r;"))
    for source in ["INT64", *INTEGER_WIDTHS]:
        for index in range(len(cast_values(source))):
            for target in CAST_TARGETS:
                out.append((f"int-cast-{source}-{target}-{index}",
                            f"MATCH (c:C_{source}) WHERE c.id = {index} "
                            f"RETURN CAST(c.v AS {target});"))
    out += floating_queries()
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


def floating_queries() -> list[tuple[str, str]]:
    """Floating comparisons, arithmetic, negation and power cannot fail, so each runs once over
    its whole pair table; a cast to an integer type can fail, so it runs once per value."""
    out = []
    for type_name in FLOATING_TYPES:
        table = f"F_{type_name}"
        tests = ", ".join(f"a.l {symbol} a.r" for _, symbol in OPERATORS)
        out.append((f"float-compare-{type_name}",
                    f"MATCH (a:{table}) RETURN a.id, a.l, a.r, {tests} ORDER BY a.id;"))
        tests = ", ".join(f"a.l {symbol} a.r" for _, symbol in ARITHMETIC_OPERATORS)
        out.append((f"float-arith-{type_name}",
                    f"MATCH (a:{table}) RETURN a.id, {tests}, -a.l ORDER BY a.id;"))
        out.append((f"float-power-{type_name}",
                    f"MATCH (a:{table}) RETURN a.id, a.l ^ a.r ORDER BY a.id;"))
        source = f"FC_{type_name}"
        out.append((f"float-cast-{type_name}-floating",
                    f"MATCH (c:{source}) RETURN c.id, c.v, CAST(c.v AS FLOAT), "
                    "CAST(c.v AS DOUBLE) ORDER BY c.id;"))
        for index in range(len(floating_cast_values())):
            for target in CAST_TARGETS:
                out.append((f"float-cast-{type_name}-{target}-{index}",
                            f"MATCH (c:{source}) WHERE c.id = {index} "
                            f"RETURN CAST(c.v AS {target});"))
    for source in ["INT64", *INTEGER_WIDTHS]:
        out.append((f"int-to-float-cast-{source}",
                    f"MATCH (c:C_{source}) RETURN c.id, CAST(c.v AS FLOAT), CAST(c.v AS DOUBLE) "
                    "ORDER BY c.id;"))
    return out


def worker(library_path: str) -> None:
    """Run the setup statements, then every query; print rows or error messages as JSON."""
    import ctypes

    from lbug_capi import (
        FLOATING_TYPES as FLOATING_VALUE_TYPES,
        FlatTuple,
        QueryResult,
        Value,
        close,
        column_types,
        floating_bits,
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
        types = column_types(lib, result)
        columns = len(types)
        rows = []
        while lib.lbug_query_result_has_next(ctypes.byref(result)):
            row = FlatTuple()
            lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
            values = []
            for index in range(columns):
                value = Value()
                lib.lbug_flat_tuple_get_value(ctypes.byref(row), ctypes.c_uint64(index),
                                              ctypes.byref(value))
                if lib.lbug_value_is_null(ctypes.byref(value)):
                    values.append(None)
                elif types[index] in FLOATING_VALUE_TYPES:
                    values.append(floating_bits(lib, value, types[index]))
                else:
                    values.append(string_result(lib, lib.lbug_value_to_string(ctypes.byref(value))))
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
    # murmurhash64 takes a uint64_t, so a signed key is sign-extended and an unsigned key is
    # zero-extended to 64 bits; SERIAL hashes as its INT64 value.
    for type_name in [*INTEGER_WIDTHS, "SERIAL"]:
        for value in width_values(type_name)[:-1] if type_name != "SERIAL" else (0, 1, 42):
            keys.append({"type": type_name, "value": value, "hash": f"{murmurhash64(value):016x}"})
    # A floating key equal to 0 (either sign) hashes as murmurhash64(0); any other key, NaN
    # included, as murmurhash64 of its raw bits zero-extended to 64 bits.
    for type_name, width in (("FLOAT", 4), ("DOUBLE", 8)):
        for value in (0.0, -0.0, 1.5, -1.5, math.inf, -math.inf, math.nan, -math.nan):
            bits = struct.pack(FLOATING_FORMATS[type_name], value).hex()
            raw = 0 if value == 0 else int(bits, 16)
            keys.append({"type": type_name, "value": bits, "hash": f"{murmurhash64(raw):016x}"})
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
                      "keys-combine-left-to-right", "murmurhash64-takes-uint64", "int16-hash",
                      "int8-hash", "uint64-hash", "uint32-hash", "uint16-hash", "uint8-hash",
                      "double-hash", "float-hash", "floating-zero-hash", "double-hash-bits",
                      "float-hash-bits"],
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
    lines += integer_width_cases(results)
    lines += floating_cases(results)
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
        kind = ("int-hash" if key["type"] in (*INTEGER_WIDTHS, "SERIAL") else
                "float-hash" if key["type"] in FLOATING_TYPES else "hash")
        lines.append("\t".join([kind, key["type"], rendered, key["hash"]]))
    for entry in hashes["combines"]:
        rendered = [NULL if side["value"] is None else str(side["value"]).lower()
                    for side in (entry["left"], entry["right"])]
        lines.append("\t".join(["combine", entry["left"]["type"], rendered[0],
                                entry["right"]["type"], rendered[1], entry["hash"]]))
    return lines


def operand(value) -> str:
    return NULL if value is None else str(value)


def single_value(entry: dict) -> str:
    ((value,),) = entry["rows"]
    return NULL if value is None else value


def integer_width_cases(results: dict) -> list[str]:
    """Integer-width records: `int-compare TYPE OP l r result`, `int-arith[-error] TYPE OP l r
    value-or-message`, `int-negate[-error] TYPE v value-or-message` and `int-cast[-error] SOURCE
    TARGET v value-or-message`; `int-hash TYPE v hash` follows with the other hashes. SERIAL
    arithmetic operands are the INT64 and INT8 values native
    casts to SERIAL."""
    lines = []
    for type_name in INTEGER_WIDTHS:
        pairs = width_pairs(type_name)
        for identifier, *outcomes in results[f"int-compare-{type_name}"]["rows"]:
            left, right = pairs[int(identifier)]
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                lines.append("\t".join(["int-compare", type_name, operator, operand(left),
                                        operand(right), truth(outcome)]))
    for type_name, pairs in [*((t, width_pairs(t)) for t in INTEGER_WIDTHS),
                             ("SERIAL", SERIAL_PAIRS)]:
        for index, (left, right) in enumerate(pairs):
            for operator, _ in ARITHMETIC_OPERATORS:
                entry = results[f"int-arith-{type_name}-{operator}-{index}"]
                record = (["int-arith-error", type_name, operator, operand(left), operand(right),
                           entry["error"]] if "error" in entry else
                          ["int-arith", type_name, operator, operand(left), operand(right),
                           single_value(entry)])
                lines.append("\t".join(record))
    for type_name in INTEGER_WIDTHS:
        for index, value in enumerate(width_values(type_name)):
            entry = results[f"int-negate-{type_name}-{index}"]
            record = (["int-negate-error", type_name, operand(value), entry["error"]]
                      if "error" in entry else
                      ["int-negate", type_name, operand(value), single_value(entry)])
            lines.append("\t".join(record))
    for source in ["INT64", *INTEGER_WIDTHS]:
        for index, value in enumerate(cast_values(source)):
            for target in CAST_TARGETS:
                entry = results[f"int-cast-{source}-{target}-{index}"]
                record = (["int-cast-error", source, target, operand(value), entry["error"]]
                          if "error" in entry else
                          ["int-cast", source, target, operand(value), single_value(entry)])
                lines.append("\t".join(record))
    return lines


CAST_RANGES = {"INT64": INT64_RANGE, "SERIAL": INT64_RANGE, **INTEGER_WIDTHS}


def floating_value(bits: str, type_name: str) -> float:
    return struct.unpack(FLOATING_FORMATS[type_name], bytes.fromhex(bits))[0]


def native_integer_cast(bits: str, source: str, target: str) -> int | None:
    """The cited native float -> integer cast: None when `min <= v < max` fails, else
    round-half-even of v, which may lie outside the target (native then converts with
    undefined behavior)."""
    value = floating_value(bits, source)
    low, high = CAST_RANGES[target]
    if not (value >= low and value < high + 1):
        return None
    return round(value)


def floating_cases(results: dict) -> list[str]:
    """Floating records, operands and floating values as raw IEEE bits (lowercase hex):
    `float-compare TYPE OP l r result`, `float-arith TYPE OP l r value`, `float-negate TYPE v
    value`, `float-power TYPE l r value` (the DOUBLE overload over operands cast to DOUBLE),
    `float-cast SOURCE TARGET v value`, `float-cast-error SOURCE TARGET v message`,
    `float-cast-beyond-native SOURCE TARGET v native-value` (native's range check passes but
    the rounded value lies outside the target; Ladybug4j fails with native's overflow message
    instead, design P3), and `int-to-float-cast SOURCE TARGET v value`."""
    lines = []
    for type_name in FLOATING_TYPES:
        operands = {}
        for identifier, left, right, *outcomes in results[f"float-compare-{type_name}"]["rows"]:
            operands[identifier] = (operand(left), operand(right))
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                lines.append("\t".join(["float-compare", type_name, operator,
                                        *operands[identifier], truth(outcome)]))
        count = len(floating_pair_values(type_name))
        for identifier, *outcomes in results[f"float-arith-{type_name}"]["rows"]:
            for (operator, _), outcome in zip(ARITHMETIC_OPERATORS, outcomes):
                lines.append("\t".join(["float-arith", type_name, operator,
                                        *operands[identifier], operand(outcome)]))
            if int(identifier) % count == 0:
                lines.append("\t".join(["float-negate", type_name, operands[identifier][0],
                                        operand(outcomes[-1])]))
        for identifier, outcome in results[f"float-power-{type_name}"]["rows"]:
            lines.append("\t".join(["float-power", type_name, *operands[identifier],
                                    operand(outcome)]))
        sources = {}
        for identifier, value, *outcomes in results[f"float-cast-{type_name}-floating"]["rows"]:
            sources[int(identifier)] = value
            for target, outcome in zip(FLOATING_TYPES, outcomes):
                lines.append("\t".join(["float-cast", type_name, target, operand(value),
                                        operand(outcome)]))
        for index in range(len(floating_cast_values())):
            value = sources[index]
            for target in CAST_TARGETS:
                entry = results[f"float-cast-{type_name}-{target}-{index}"]
                if "error" in entry:
                    record = ["float-cast-error", type_name, target, operand(value), entry["error"]]
                else:
                    native = single_value(entry)
                    expected = None if value is None else native_integer_cast(value, type_name, target)
                    low, high = CAST_RANGES[target]
                    beyond = expected is not None and not low <= expected <= high
                    kind = "float-cast-beyond-native" if beyond else "float-cast"
                    record = [kind, type_name, target, operand(value), native]
                lines.append("\t".join(record))
    for source in ["INT64", *INTEGER_WIDTHS]:
        values = cast_values(source)
        for identifier, *outcomes in results[f"int-to-float-cast-{source}"]["rows"]:
            for target, outcome in zip(FLOATING_TYPES, outcomes):
                lines.append("\t".join(["int-to-float-cast", source, target,
                                        operand(values[int(identifier)]), operand(outcome)]))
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
        if name.startswith(("arith-", "negate-", "int-arith-", "int-negate-", "int-cast-",
                            "float-cast-")) and not name.endswith("-floating"):
            if name == "arith-first-error" and "error" not in entry:
                problems.append(f"{name}: expected an error")
            continue
        expect_error = name.startswith("to-date-error-") or name == "to-date-first-error"
        if expect_error != ("error" in entry):
            problems.append(f"{name}: expected {'an error' if expect_error else 'rows'}")
    problems += integer_width_coverage(results)
    problems += floating_coverage(results)
    if {row[4] for row in VALUE_ROWS} != {True, False, None}:
        problems.append("AND and NOT inputs do not cover true, false and null")
    if [fact["fact"] for fact in document["nativeFacts"]] != [fact[0] for fact in NATIVE_FACTS]:
        problems.append("nativeFacts do not match the generator's cited facts")
    return problems


def integer_width_coverage(results: dict) -> list[str]:
    """Every width records its overflow, the SERIAL overload its INT64 overflow, and every
    narrowing cast an out-of-range failure."""
    problems = []
    for type_name in [*INTEGER_WIDTHS, "SERIAL"]:
        name = "INT64" if type_name == "SERIAL" else type_name
        messages = [entry.get("error", "") for key, entry in results.items()
                    if key.startswith(f"int-arith-{type_name}-")]
        if not any(f"is not within {name} range." in message for message in messages):
            problems.append(f"{type_name}: no captured arithmetic overflow")
    for source in ["INT64", *INTEGER_WIDTHS]:
        for target in CAST_TARGETS:
            low, high = INTEGER_WIDTHS.get(source, INT64_RANGE)
            target_low, target_high = INTEGER_WIDTHS.get(target, INT64_RANGE)
            narrowing = low < target_low or high > target_high
            failed = any("error" in entry for key, entry in results.items()
                         if key.startswith(f"int-cast-{source}-{target}-"))
            if narrowing != failed:
                problems.append(f"cast {source} -> {target}: narrowing {narrowing}, failure {failed}")
    return problems


def floating_coverage(results: dict) -> list[str]:
    """Every float -> integer cast agrees with the cited native rule, every target records a
    failure, and the P3 case 127.6 -> INT8 and arithmetic NaN of both signs are captured."""
    problems = []
    for type_name in FLOATING_TYPES:
        sources = {int(row[0]): row[1]
                   for row in results[f"float-cast-{type_name}-floating"]["rows"]}
        for target in CAST_TARGETS:
            failures = 0
            for index in range(len(floating_cast_values())):
                entry = results[f"float-cast-{type_name}-{target}-{index}"]
                value = sources[index]
                expected = None if value is None else native_integer_cast(value, type_name, target)
                if "error" in entry:
                    failures += 1
                    if value is None or expected is not None:
                        problems.append(f"cast {type_name} {value} -> {target}: unexpected error")
                elif value is not None and expected is None:
                    problems.append(f"cast {type_name} {value} -> {target}: expected an error")
                elif value is not None:
                    low, high = CAST_RANGES[target]
                    if low <= expected <= high and single_value(entry) != str(expected):
                        problems.append(f"cast {type_name} {value} -> {target}: native "
                                        f"{single_value(entry)}, rule {expected}")
            if not failures:
                problems.append(f"cast {type_name} -> {target}: no captured failure")
        index = floating_cast_values().index("127.6")
        entry = results[f"float-cast-{type_name}-INT8-{index}"]
        if "error" in entry:
            problems.append(f"cast {type_name} 127.6 -> INT8: native failed, design P3 expects "
                            "a wrapped value")
        nans = {value for row in results[f"float-arith-{type_name}"]["rows"] for value in row[1:]
                if value is not None and math.isnan(floating_value(value, type_name))}
        if len({value[0] for value in nans}) != 2:
            problems.append(f"{type_name}: arithmetic NaN of both signs not captured")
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
