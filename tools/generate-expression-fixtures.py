#!/usr/bin/env python3
"""Generate/check the scalar expression-engine fixtures (stage 18, tasks 1.1 and 1.2).

Stdlib-only. Three kinds of facts:

* `nativeFacts`: the v0.22.1 source lines the scalar expression engine relies on (evaluator
  families, result-state resolution, eager child evaluation, select, the AND, OR and NOT truth
  tables, checked INT64 arithmetic, checked and wrapping arithmetic and casts over the other
  integer widths,
  comparison null and order rules, IS NOT NULL, the date conversion message, counts, hashing,
  the floating comparisons, arithmetic, power, casts and hashes, and the 128-bit and decimal
  arithmetic, casts, messages and hashes, and the timestamp unit conversions, their silent
  wraps and the date floor),
  each located with `git show v0.22.1:<path>` in the ladybug/ checkout.
* `oracle`: results and exact error messages of a fixed query list, run by the released
  `liblbug` v0.22.1 through its C API (exact query text) on an in-memory database built from a
  fixed list of `CREATE` statements.
  Floating results are recorded as their raw IEEE bits (lowercase hex), read through
  `lbug_value_get_float`/`_double`, never through the value's text.
  The P4 Arrow capture records the data bytes native exports for narrow negative decimals.
  Exact-numeric results are checked against reference rules of native's semantics; a native
  result that differs is recorded as `beyond-native` with the value Ladybug4j returns instead.
  DATE and timestamp values are written through the typed parameter binds and read back raw
  through `lbug_value_get_date`/`_timestamp*`, next to native's value text; a cast or parsed
  constant whose unit multiplication native wraps is recorded as `beyond-native` with the
  message Ladybug4j fails with. A `CONTAINS` with the empty needle, which native never finds, is
  recorded as `beyond-native` with Ladybug4j's true (change 135.17 D4). Ladybug4j applies a UTC offset for every timestamp type, while
  native's TIMESTAMP parser ignores it (change 135.17 D14): a TIMESTAMP constant whose offset
  changes the value is recorded as `beyond-native` with the value Ladybug4j returns, the
  TIMESTAMP_TZ capture of the same text, and one the offset wraps fails with the parse message.
  INTERVAL operands are bound as typed parameters and read back raw through
  `lbug_value_get_interval` (change 144). A reference rule states Ladybug4j's result for every
  case; where native differs the record is `interval-*-beyond-native`. Inputs on which native
  crashes (a zero divisor, `micros` overflow in `+` or `-`, the text of `micros` at its minimum)
  and `*`, which native does not define, never reach the oracle: their results are the rule's.
* `derivedFromSource`: fixed-width, floating and internal-ID key hashes. They have no Cypher-visible
  native function at the tag, so they are computed here from the cited native formula and are
  not oracle-captured. A NaN key whose bits are not the canonical NaN also records the hash
  Ladybug4j computes, the canonical NaN's (`beyond-native`, change 135.17 D2: grouping makes every
  NaN one key).

`expression-cases.tsv` is a line-oriented rendering of the oracle and derived facts for the Java
tests; it is generated from the manifest and checked against it.

Usage:
    python3 tools/generate-expression-fixtures.py                  # rerun the oracle, rewrite both files
    python3 tools/generate-expression-fixtures.py --check          # re-cite every line at the tag and rerun the oracle
    python3 tools/generate-expression-fixtures.py --check-offline  # manifest, cases file, and coverage only
    python3 tools/generate-expression-fixtures.py --rewrite-cases  # cases file from the recorded results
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
    # Exact numerics (change 123).
    ("int128-hash", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(key.low) ^ murmurhash64(key.high);", 1),
    ("uint128-hash", "src/include/function/hash/hash_functions.h",
     "result = murmurhash64(key.low) ^ murmurhash64(key.high);", 2),
    ("int128-add-overflow-message", "src/common/types/int128_t.cpp",
     'throw common::OverflowException("INT128 is out of range: cannot add.");'),
    ("int128-subtract-rejects-minimum-result", "src/common/types/int128_t.cpp",
     "if (lhs.high == INT64_MIN && lhs.low == 0) {"),
    ("int128-subtract-overflow-message", "src/common/types/int128_t.cpp",
     'throw common::OverflowException("INT128 is out of range: cannot subtract.");'),
    ("int128-multiply-negates-operands", "src/common/types/int128_t.cpp",
     "bool lhs_negative = lhs.high < 0;", 1),
    ("int128-divide-negates-operands", "src/common/types/int128_t.cpp",
     "bool lhs_negative = lhs.high < 0;", 2),
    ("int128-multiply-overflow-message", "src/common/types/int128_t.cpp",
     'throw common::OverflowException("INT128 is out of range: cannot multiply.");'),
    ("int128-negate-minimum-message", "src/include/common/types/int128_t.h",
     'throw common::OverflowException("INT128 is out of range: cannot negate INT128_MIN");'),
    ("uint128-add-overflow-check", "src/common/types/uint128_t.cpp",
     "if (lhs.high > UINT64_MAX - rhs.high - overflow ||"),
    ("uint128-add-overflow-message", "src/common/types/uint128_t.cpp",
     'throw common::OverflowException("UINT128 is out of range: cannot add.");'),
    ("int128-to-uint128-negative-message", "src/common/types/int128_t.cpp",
     '"Cannot cast negative INT128 value {} to UINT128", common::TypeUtils::toString(*this)));'),
    ("to-uint128-negative-message", "src/common/types/uint128_t.cpp",
     'throw common::OverflowException("Cannot cast negative value to UINT128.");'),
    ("uint128-to-int128-range-message", "src/common/types/uint128_t.cpp",
     'throw common::OverflowException(std::format("Value {} is not within INT128 range.",'),
    ("floating-to-int128-ignores-failure", "src/include/function/cast/functions/cast_functions.h",
     "common::Int128_t::tryCastTo(input, result);"),
    ("floating-to-uint128-ignores-failure", "src/include/function/cast/functions/cast_functions.h",
     "common::UInt128_t::tryCastTo(input, result);"),
    ("decimal-add-scale-adjustment", "src/function/vector_arithmetic_functions.cpp",
     "s = min(p, DECIMAL_PRECISION_LIMIT) - max(p1 - s1, p2 - s2);", 1),
    ("decimal-add-overflow-message", "src/function/vector_arithmetic_functions.cpp",
     'throw OverflowException("Decimal Addition result is out of range");'),
    ("decimal-subtract-overflow-message", "src/function/vector_arithmetic_functions.cpp",
     'throw OverflowException("Decimal Subtraction result is out of range");'),
    ("decimal-multiply-precision-message", "src/function/vector_arithmetic_functions.cpp",
     '"Resulting precision of decimal multiplication greater than 38");'),
    ("decimal-to-integer-intermediate-type", "src/include/function/cast/functions/cast_decimal.h",
     "using T = typename pickDecimalPhysicalType<SRC, DST>::RES;", 1),
    ("decimal-to-integer-overflow-message", "src/include/function/cast/functions/cast_decimal.h",
     'throw OverflowException(std::format("Cast Failed: {} is not in {} range",'),
    ("floating-to-decimal-rounds-then-converts",
     "src/include/function/cast/functions/cast_decimal.h",
     "output = (DST)((double)pow10s[scale] * input + roundconst);"),
    ("integer-to-decimal-narrows-before-check",
     "src/include/function/cast/functions/cast_decimal.h",
     "output = (DST)(pow10s[scale] * input);"),
    ("to-decimal-overflow-message", "src/include/function/cast/functions/cast_decimal.h",
     'throw OverflowException(std::format("To Decimal Cast Failed: {} is not in {} range",'),
    ("decimal-rescale-overflow-message", "src/include/function/cast/functions/cast_decimal.h",
     '"Decimal Cast Failed: input {} is not in range of {}",'),
    ("timestamp-multiply-generic-template", "src/include/function/arithmetic/multiply.h",
     "result = left * right;"),
    ("timestamp-ms-to-micros-wraps", "src/common/types/timestamp_t.cpp",
     "function::Multiply::operation(ms, Interval::MICROS_PER_MSEC, microSeconds);"),
    ("timestamp-sec-to-micros-wraps", "src/common/types/timestamp_t.cpp",
     "function::Multiply::operation(sec, Interval::MICROS_PER_SEC, microSeconds);"),
    ("timestamp-micros-to-nanos-wraps", "src/common/types/timestamp_t.cpp",
     "function::Multiply::operation(timestamp.value, Interval::NANOS_PER_MICRO, result);"),
    ("timestamp-nanos-to-micros-truncates", "src/common/types/timestamp_t.cpp",
     "return fromEpochMicroSeconds(ns / 1000);"),
    ("timestamp-to-date-floors", "src/common/types/timestamp_t.cpp",
     "return date_t((timestamp.value + (timestamp.value < 0)) / Interval::MICROS_PER_DAY -"),
    ("date-to-micros-unchecked", "src/common/types/timestamp_t.cpp",
     "result.value = date.days * Interval::MICROS_PER_DAY + time.micros;"),
    ("date-to-nanos-through-micros", "src/include/function/cast/functions/cast_functions.h",
     "result = common::timestamp_ns_t{common::Timestamp::getEpochNanoSeconds(result)};"),
    ("timestamp-checked-multiply-message", "src/function/arithmetic/multiply.cpp",
     'throw common::OverflowException{std::format("Value {} * {} is not within INT64 range.",'),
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
    return statements + exact_setup_statements()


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
    out += exact_queries()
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
    return out + temporal_queries()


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


# ---------------------------------------------------------------------------------------------
# Exact numerics (change 123): INT128, UINT128 and DECIMAL of every physical width.

INT128_RANGE = (-(2**127), 2**127 - 1)
UINT128_RANGE = (0, 2**128 - 1)
# Operands of the pair tables X_INT128 and X_UINT128: extremes, zero, small values, and values
# whose low word is all ones or zero, so that carries cross the 64-bit words.
INT128_PAIR_VALUES = [-(2**127), 2**127 - 1, 0, 1, -1, 2, -7, 2**64 - 1, 2**64, -(2**64), None]
UINT128_PAIR_VALUES = [0, 1, 2, 7, 2**64 - 1, 2**64, 2**127, 2**128 - 1, None]
# One decimal pair table XD_<physical type> per physical width: (precision, scale).
DECIMAL_WIDTHS = {"INT16": (4, 2), "INT32": (9, 3), "INT64": (18, 4), "INT128": (38, 10)}
# DECIMAL(38, 10) * DECIMAL(38, 10) fails at binding, so table XD_MUL multiplies a DECIMAL(20, 5)
# by a DECIMAL(17, 3) into DECIMAL(38, 8), over INT128 and INT64 operands.
DECIMAL_MULTIPLY = ((20, 5), (17, 3))
DECIMAL_OPERATORS = [("ADD", "+"), ("SUBTRACT", "-"), ("MULTIPLY", "*"), ("MODULO", "%")]
DECIMAL_CAST_TARGETS = [(4, 2), (9, 3), (18, 4), (38, 10), (3, 1), (18, 0), (38, 0)]
# Integer and floating cast tables of the earlier changes that also feed the exact targets.
EXACT_INTEGER_SOURCES = ["INT64", "UINT64", "INT8"]
EXACT_FLOATING_SOURCES = FLOATING_TYPES
INTEGER_RANGES = {"INT64": INT64_RANGE, **INTEGER_WIDTHS, "INT128": INT128_RANGE,
                  "UINT128": UINT128_RANGE}


def decimal_name(precision: int, scale: int) -> str:
    return f"DECIMAL({precision}, {scale})"


def decimal_text(units: int, scale: int) -> str:
    """Native DecimalType::insertDecimalPoint over the scaled integer's text."""
    if scale == 0:
        return str(units)
    sign, digits = ("-", str(-units)) if units < 0 else ("", str(units))
    if scale > len(digits):
        return f"{sign}0.{'0' * (scale - len(digits))}{digits}"
    whole = digits[:len(digits) - scale] or "0"
    return f"{sign}{whole}.{digits[len(digits) - scale:]}"


def decimal_pair_units(precision: int, scale: int) -> list:
    """Zero, one unit of either sign, 1.25, -1.10, 2.25, the largest magnitude of either sign,
    then null, as scaled integers."""
    hundredth = 10 ** (scale - 2)
    largest = 10**precision - 1
    return [0, 1, -1, 125 * hundredth, -110 * hundredth, 225 * hundredth, largest, -largest, None]


def decimal_pairs(precision: int, scale: int) -> list:
    values = decimal_pair_units(precision, scale)
    return [(left, right) for left in values for right in values]


def decimal_multiply_pairs() -> list:
    (left_p, left_s), (right_p, right_s) = DECIMAL_MULTIPLY
    lefts = decimal_pair_units(left_p, left_s)
    rights = decimal_pair_units(right_p, right_s)
    return [(left, right) for left in lefts for right in rights]


def decimal_cast_units(precision: int, scale: int) -> list:
    """Cast sources of XC_DECIMAL tables as scaled integers: zero, one unit, halves and values
    ending in 5 at every dropped digit of the targets (0.5, 1.5, 2.5, 12.35, 0.005), large
    values that overflow narrower targets, and the largest magnitude, each of either sign,
    within the type's range, then null."""
    largest = 10**precision - 1
    candidates = [0, 1]
    for text in ("0.5", "1.5", "2.5", "12.35", "0.005", "0.125", "99.95", "127.5", "255.5",
                 "32767.5"):
        whole, fraction = text.split(".")
        if len(fraction) <= scale:
            candidates.append(int(whole + fraction) * 10 ** (scale - len(fraction)))
    candidates += [10 ** (precision - 1) + 5, largest]
    values = []
    for magnitude in candidates:
        for value in (magnitude, -magnitude):
            if abs(value) <= largest and value not in values:
                values.append(value)
    return values + [None]


INT128_CAST_VALUES = [0, 1, -1, 127, 128, -129, 255, 256, 32767, 65535, 2**31 - 1, 2**32,
                      2**63 - 1, 2**63, -(2**63) - 1, 2**64 - 1, 2**64, 9999, 10000, -99999,
                      10**18, 10**28, 2**127 - 1, -(2**127), None]
UINT128_CAST_VALUES = [0, 1, 255, 256, 2**63, 2**64 - 1, 2**64, 9999, 10**28, 2**127 - 1, 2**127,
                       2**128 - 1, None]
EXACT_TARGETS = ["INT64", *INTEGER_WIDTHS, "INT128", "UINT128", "FLOAT", "DOUBLE",
                 *(decimal_name(p, s) for p, s in DECIMAL_CAST_TARGETS)]
NEW_EXACT_TARGETS = ["INT128", "UINT128", *(decimal_name(p, s) for p, s in DECIMAL_CAST_TARGETS)]


def exact_cast_tables() -> list[tuple[str, str, list]]:
    """(table, source type, values) of the XC_ cast tables; decimal values are scaled integers."""
    tables = [("XC_INT128", "INT128", INT128_CAST_VALUES),
              ("XC_UINT128", "UINT128", UINT128_CAST_VALUES)]
    for physical, (precision, scale) in DECIMAL_WIDTHS.items():
        tables.append((f"XC_D_{physical}", decimal_name(precision, scale),
                       decimal_cast_units(precision, scale)))
    return tables


def decimal_type(type_name: str) -> tuple[int, int] | None:
    if not type_name.startswith("DECIMAL("):
        return None
    precision, scale = type_name[len("DECIMAL("):-1].split(", ")
    return int(precision), int(scale)


def exact_literal(value, type_name: str) -> str:
    """A Cypher expression of the given exact type: a cast of a literal, or of decimal text."""
    decimal = decimal_type(type_name)
    if decimal is not None:
        return f'CAST("{decimal_text(value, decimal[1])}" AS {type_name})'
    return f"CAST({value} AS {type_name})"


def exact_setup_statements() -> list[str]:
    statements = []
    for table, left_type, right_type, pairs, _ in exact_pair_tables():
        statements.append(f"CREATE NODE TABLE {table}(id INT64 PRIMARY KEY, l {left_type}, "
                          f"r {right_type});")
        for index, (left, right) in enumerate(pairs):
            fields = f"id: {index}" + "".join(
                f", {name}: {exact_literal(value, type_name)}"
                for name, value, type_name in (("l", left, left_type), ("r", right, right_type))
                if value is not None)
            statements.append(f"CREATE (:{table} {{{fields}}});")
    for table, type_name, values in exact_cast_tables():
        statements.append(f"CREATE NODE TABLE {table}(id INT64 PRIMARY KEY, v {type_name});")
        for index, value in enumerate(values):
            field = "" if value is None else f", v: {exact_literal(value, type_name)}"
            statements.append(f"CREATE (:{table} {{id: {index}{field}}});")
    return statements


def exact_pair_tables() -> list[tuple[str, str, str, list, list]]:
    """(table, left type, right type, pairs, operators) of the exact arithmetic pair tables."""
    tables = [("X_INT128", "INT128", "INT128",
               [(l, r) for l in INT128_PAIR_VALUES for r in INT128_PAIR_VALUES],
               ARITHMETIC_OPERATORS),
              ("X_UINT128", "UINT128", "UINT128",
               [(l, r) for l in UINT128_PAIR_VALUES for r in UINT128_PAIR_VALUES],
               ARITHMETIC_OPERATORS)]
    for physical, (precision, scale) in DECIMAL_WIDTHS.items():
        name = decimal_name(precision, scale)
        operators = [op for op in DECIMAL_OPERATORS if not (physical == "INT128" and op[0] == "MULTIPLY")]
        tables.append((f"XD_{physical}", name, name, decimal_pairs(precision, scale), operators))
    (lp, ls), (rp, rs) = DECIMAL_MULTIPLY
    tables.append(("XD_MUL", decimal_name(lp, ls), decimal_name(rp, rs), decimal_multiply_pairs(),
                   [("MULTIPLY", "*")]))
    return tables


def exact_queries() -> list[tuple[str, str]]:
    """Comparisons and decimal negation cannot fail, so each runs once over its whole pair
    table; arithmetic, 128-bit negation and casts can fail, so they run once per row."""
    out = []
    for table, left_type, _, pairs, operators in exact_pair_tables():
        if table != "XD_MUL":
            tests = ", ".join(f"a.l {symbol} a.r" for _, symbol in OPERATORS)
            negate = ", -a.l" if left_type.startswith("DECIMAL") else ""
            out.append((f"exact-compare-{table}",
                        f"MATCH (a:{table}) RETURN a.id, {tests}{negate} ORDER BY a.id;"))
        for index in range(len(pairs)):
            for operator, symbol in operators:
                out.append((f"exact-arith-{table}-{operator}-{index}",
                            f"MATCH (a:{table}) WHERE a.id = {index} RETURN a.l {symbol} a.r;"))
    for table, values in (("X_INT128", INT128_PAIR_VALUES), ("X_UINT128", UINT128_PAIR_VALUES)):
        for index in range(len(values)):
            out.append((f"exact-negate-{table}-{index}",
                        f"MATCH (a:{table}) WHERE a.id = {index * len(values)} RETURN -a.l;"))
    for table, _, values in exact_cast_tables():
        for index in range(len(values)):
            for target in EXACT_TARGETS:
                out.append((f"exact-cast-{table}-{target}-{index}",
                            f"MATCH (c:{table}) WHERE c.id = {index} RETURN CAST(c.v AS {target});"))
    for source in EXACT_INTEGER_SOURCES:
        for index in range(len(cast_values(source))):
            for target in NEW_EXACT_TARGETS:
                out.append((f"exact-cast-C_{source}-{target}-{index}",
                            f"MATCH (c:C_{source}) WHERE c.id = {index} "
                            f"RETURN CAST(c.v AS {target});"))
    for source in EXACT_FLOATING_SOURCES:
        for index in range(len(floating_cast_values())):
            for target in NEW_EXACT_TARGETS:
                out.append((f"exact-cast-FC_{source}-{target}-{index}",
                            f"MATCH (c:FC_{source}) WHERE c.id = {index} "
                            f"RETURN CAST(c.v AS {target});"))
    return out


# P4: native exports a narrow decimal through its INT128 path without sign extension; the
# worker captures the 16 data bytes of each column's first row.
ARROW_DECIMAL_QUERY = ("RETURN CAST(-1.5 AS DECIMAL(4, 1)), CAST(-1.5 AS DECIMAL(9, 1)), "
                       "CAST(-1.5 AS DECIMAL(18, 1)), CAST(-1.5 AS DECIMAL(38, 1)), "
                       "CAST(1.5 AS DECIMAL(4, 1));")


def truncating_divide(left: int, right: int) -> int:
    quotient = abs(left) // abs(right)
    return quotient if (left < 0) == (right < 0) else -quotient


def round_half_away(units: int, digits: int) -> int:
    """Drop `digits` decimal digits of a scaled integer, rounding half away from zero."""
    if digits == 0:
        return units
    magnitude = (abs(units) + 5 * 10 ** (digits - 1)) // 10**digits
    return -magnitude if units < 0 else magnitude


def exact_cast_rule(source: str, value, target: str):
    """Ladybug4j's cast result as ("value", text) or ("fail",), or None for a floating target,
    whose bits only the oracle defines. `value` is an integer, a decimal's scaled integer, or a
    floating source's raw bits."""
    if target in FLOATING_TYPES:
        return None
    source_decimal = decimal_type(source)
    target_decimal = decimal_type(target)
    if source in FLOATING_TYPES:
        number = floating_value(value, source)
        if math.isnan(number) or math.isinf(number):
            return ("fail",)
        if target_decimal is not None:
            precision, scale = target_decimal
            scaled = float(10**scale) * number + (-0.5 if number < 0 else 0.5)
            if math.isinf(scaled) or abs(math.trunc(scaled)) >= 10**precision:
                return ("fail",)
            units = math.trunc(scaled)
            if abs(units) >= 10**precision:
                return ("fail",)
            return ("value", decimal_text(units, scale))
        # Ladybug4j rounds half to even first, then checks the range (change 135.17, D11).
        low, high = INTEGER_RANGES[target]
        rounded = round(number)
        return ("value", str(rounded)) if low <= rounded <= high else ("fail",)
    if target_decimal is not None:
        precision, scale = target_decimal
        if source_decimal is None:
            units = value * 10**scale
        elif source_decimal[1] <= scale:
            units = value * 10 ** (scale - source_decimal[1])
        else:
            units = round_half_away(value, source_decimal[1] - scale)
        if abs(units) >= 10**precision:
            return ("fail",)
        return ("value", decimal_text(units, scale))
    if source_decimal is not None and target == "UINT128" and value < 0:
        # A negative decimal fails before rounding. Native also fails every INT128-backed decimal;
        # Ladybug4j casts a non-negative one (change 135.17, D11).
        return ("fail",)
    integer = value if source_decimal is None else round_half_away(value, source_decimal[1])
    low, high = INTEGER_RANGES[target]
    return ("value", str(integer)) if low <= integer <= high else ("fail",)


def decimal_result_type(operator: str, left: tuple, right: tuple) -> tuple[int, int]:
    """Native resultingParams of the decimal overloads (vector_arithmetic_functions.cpp)."""
    (p1, s1), (p2, s2) = left, right
    if operator in ("ADD", "SUBTRACT"):
        precision = min(38, max(s1, s2) + max(p1 - s1, p2 - s2) + 1)
        scale = min(precision, max(s1, s2))
        if max(p1 - s1, p2 - s2) < min(38, precision) - scale:
            scale = min(precision, 38) - max(p1 - s1, p2 - s2)
        return precision, scale
    if operator == "MULTIPLY":
        return p1 + p2 + 1, s1 + s2
    precision = min(38, min(p1 - s1, p2 - s2) + max(s1, s2))
    return precision, min(precision, max(s1, s2))


def exact_arith_rule(left_type: str, right_type: str, operator: str, left: int, right: int):
    """The expected outcome of a non-null pair as ("value", text) or ("fail",)."""
    left_decimal = decimal_type(left_type)
    if left_decimal is not None:
        right_decimal = decimal_type(right_type)
        precision, scale = decimal_result_type(operator, left_decimal, right_decimal)
        if operator == "MULTIPLY":
            units = left * right
        else:
            left_units = left * 10 ** (scale - left_decimal[1])
            right_units = right * 10 ** (scale - right_decimal[1])
            if operator == "ADD":
                units = left_units + right_units
            elif operator == "SUBTRACT":
                units = left_units - right_units
            elif right_units == 0:
                return ("fail",)
            else:
                units = left_units - truncating_divide(left_units, right_units) * right_units
        return ("value", decimal_text(units, scale)) if abs(units) < 10**precision else ("fail",)
    low, high = INTEGER_RANGES[left_type]
    # Native negates negative INT128 operands of *, / and % first, so an INT128_MIN operand
    # fails, and its subtraction rejects an INT128_MIN result; Ladybug4j returns every exact
    # result in range (change 135.17, D11; see int128_minimum_answer).
    if operator in ("DIVIDE", "MODULO") and right == 0:
        return ("fail",)
    result = {"ADD": left + right, "SUBTRACT": left - right, "MULTIPLY": left * right,
              "DIVIDE": truncating_divide(left, right) if right else 0,
              "MODULO": left - truncating_divide(left, right) * right if right else 0}[operator]
    return ("value", str(result)) if low <= result <= high else ("fail",)


def unsigned_negate_message(type_name: str, value: int) -> str:
    """Ladybug4j's message for negating a non-zero unsigned value: the message of `0 - value`
    for the type (change 135.17, D10)."""
    if type_name == "UINT128":
        return "Overflow exception: UINT128 is out of range: cannot subtract."
    return f"Overflow exception: Value 0 - {value} is not within {type_name} range."


def int128_minimum_answer(left_type: str, operator: str, left, right) -> bool:
    """Whether native fails an INT128 operation only because of an INT128_MIN operand or result
    (change 135.17, D11), where Ladybug4j returns the exact result."""
    if left_type != "INT128" or left is None or right is None:
        return False
    low = INTEGER_RANGES["INT128"][0]
    if operator == "SUBTRACT":
        return left - right == low
    return operator in ("MULTIPLY", "DIVIDE", "MODULO") and low in (left, right)


def error_beyond_native(rule, native: dict) -> bool:
    """Whether native fails where Ladybug4j returns a value (change 135.17, D11)."""
    return rule is not None and rule != ("fail",) and "error" in native


def beyond_native(rule, native: dict) -> bool:
    """Whether native returns a value where Ladybug4j fails or returns another value."""
    return rule is not None and "error" not in native and (
        rule == ("fail",) or rule[1] != single_value(native))


def expected_text(rule) -> str:
    return "fail" if rule == ("fail",) else rule[1]


def exact_operand(value, type_name: str) -> str:
    if value is None:
        return NULL
    decimal = decimal_type(type_name)
    return decimal_text(value, decimal[1]) if decimal else str(value)


def exact_cases(results: dict) -> list[str]:
    """Exact-numeric records; 128-bit values are integer text, decimals native's decimal text,
    and floating values raw IEEE bits: `exact-compare TYPE OP l r result`, `exact-arith[-error]
    LTYPE RTYPE OP l r value-or-message`, `exact-arith-beyond-native LTYPE RTYPE OP l r
    native-value expected`, `exact-negate[-error] TYPE v value-or-message`,
    `exact-cast[-error] SOURCE TARGET v value-or-message`, `exact-cast-beyond-native SOURCE
    TARGET v native-value expected` (native wraps through a narrowing or unsigned intermediate,
    ignores a failed range check, or rounds twice; Ladybug4j returns `expected`, or fails with
    native's message for that operation when `expected` is `fail`, design P5),
    `exact-arith-error-beyond-native LTYPE RTYPE OP l r native-message expected` and
    `exact-cast-error-beyond-native SOURCE TARGET v native-message expected` (native fails, and
    Ladybug4j returns the exact `expected`: INT128_MIN operands and results, INT128-backed
    decimals cast to UINT128, and floating values that round into the target, change 135.17 D11),
    `exact-negate-beyond-native UINT128 v native-value message` (native wraps, Ladybug4j fails
    with the message of `0 - v`, change 135.17 D10), and `exact-hash TYPE v hash`."""
    lines = []
    for table, left_type, right_type, pairs, operators in exact_pair_tables():
        if table != "XD_MUL":
            decimal = left_type.startswith("DECIMAL")
            count = len(decimal_pair_units(*decimal_type(left_type))) if decimal else 0
            for identifier, *outcomes in results[f"exact-compare-{table}"]["rows"]:
                left, right = pairs[int(identifier)]
                for (operator, _), outcome in zip(OPERATORS, outcomes):
                    lines.append("\t".join(["exact-compare", left_type, operator,
                                            exact_operand(left, left_type),
                                            exact_operand(right, right_type), truth(outcome)]))
                if decimal and int(identifier) % count == 0:
                    lines.append("\t".join(["exact-negate", left_type,
                                            exact_operand(left, left_type), operand(outcomes[-1])]))
        for index, (left, right) in enumerate(pairs):
            for operator, _ in operators:
                entry = results[f"exact-arith-{table}-{operator}-{index}"]
                operands = [exact_operand(left, left_type), exact_operand(right, right_type)]
                rule = (None if left is None or right is None else
                        exact_arith_rule(left_type, right_type, operator, left, right))
                if error_beyond_native(rule, entry):
                    record = ["exact-arith-error-beyond-native", left_type, right_type, operator,
                              *operands, entry["error"], expected_text(rule)]
                elif "error" in entry:
                    record = ["exact-arith-error", left_type, right_type, operator, *operands,
                              entry["error"]]
                elif beyond_native(rule, entry):
                    record = ["exact-arith-beyond-native", left_type, right_type, operator,
                              *operands, single_value(entry), expected_text(rule)]
                else:
                    record = ["exact-arith", left_type, right_type, operator, *operands,
                              single_value(entry)]
                lines.append("\t".join(record))
    for table, type_name, values in (("X_INT128", "INT128", INT128_PAIR_VALUES),
                                     ("X_UINT128", "UINT128", UINT128_PAIR_VALUES)):
        for index, value in enumerate(values):
            entry = results[f"exact-negate-{table}-{index}"]
            if "error" in entry:
                record = ["exact-negate-error", type_name, operand(value), entry["error"]]
            elif type_name == "UINT128" and value not in (None, 0):
                record = ["exact-negate-beyond-native", type_name, operand(value),
                          single_value(entry), unsigned_negate_message(type_name, value)]
            else:
                record = ["exact-negate", type_name, operand(value), single_value(entry)]
            lines.append("\t".join(record))
    for name, source, value, target, entry in exact_cast_entries(results):
        rendered = value if source in FLOATING_TYPES else exact_operand(value, source)
        rule = None if value is None else exact_cast_rule(source, value, target)
        if error_beyond_native(rule, entry):
            lines.append("\t".join(["exact-cast-error-beyond-native", source, target,
                                    operand(rendered), entry["error"], expected_text(rule)]))
            continue
        if "error" in entry:
            lines.append("\t".join(["exact-cast-error", source, target, operand(rendered),
                                    entry["error"]]))
            continue
        if beyond_native(rule, entry):
            lines.append("\t".join(["exact-cast-beyond-native", source, target, operand(rendered),
                                    single_value(entry), expected_text(rule)]))
        else:
            lines.append("\t".join(["exact-cast", source, target, operand(rendered),
                                    single_value(entry)]))
    for key in exact_hashes():
        lines.append("\t".join(["exact-hash", key["type"], key["value"], key["hash"]]))
    return lines


def exact_cast_entries(results: dict):
    """(query name, source type, source value, target, oracle entry) of every exact cast; a
    floating source value is its raw bits as the FC_ table captured them."""
    for table, source, values in exact_cast_tables():
        for index, value in enumerate(values):
            for target in EXACT_TARGETS:
                name = f"exact-cast-{table}-{target}-{index}"
                yield name, source, value, target, results[name]
    for source in EXACT_INTEGER_SOURCES:
        for index, value in enumerate(cast_values(source)):
            for target in NEW_EXACT_TARGETS:
                name = f"exact-cast-C_{source}-{target}-{index}"
                yield name, source, value, target, results[name]
    for source in EXACT_FLOATING_SOURCES:
        sources = {int(row[0]): row[1] for row in results[f"float-cast-{source}-floating"]["rows"]}
        for index in range(len(floating_cast_values())):
            for target in NEW_EXACT_TARGETS:
                name = f"exact-cast-FC_{source}-{target}-{index}"
                yield name, source, sources[index], target, results[name]


def exact_hashes() -> list[dict]:
    """A 128-bit key hashes as murmurhash64(low) ^ murmurhash64(high); a decimal key as its
    physical integer type, sign-extended to 64 bits for the narrow widths."""
    keys = []
    for type_name, values in (("INT128", (-1, 0, 2**64, -(2**127), 2**127 - 1, 12345)),
                              ("UINT128", (0, 2**128 - 1, 2**64, 2**127))):
        for value in values:
            words = value & ((1 << 128) - 1)
            hashed = murmurhash64(words & MASK) ^ murmurhash64(words >> 64)
            keys.append({"type": type_name, "value": str(value), "hash": f"{hashed:016x}"})
    for precision, scale in ((4, 2), (9, 2), (18, 2), (38, 2)):
        for units in (-1, 0, 12345):
            if precision <= 18:
                hashed = murmurhash64(units)
            else:
                words = units & ((1 << 128) - 1)
                hashed = murmurhash64(words & MASK) ^ murmurhash64(words >> 64)
            keys.append({"type": decimal_name(precision, scale),
                         "value": decimal_text(units, scale), "hash": f"{hashed:016x}"})
    return keys


def exact_coverage(document: dict, results: dict) -> list[str]:
    """Every successful exact result agrees with the reference rules above, every failure is
    one the rules predict, and the design's edge cases are captured: P4's unextended Arrow
    bytes, P5 wraps, and P9's INT128_MIN division."""
    problems = []
    for table, left_type, right_type, pairs, operators in exact_pair_tables():
        for index, (left, right) in enumerate(pairs):
            for operator, _ in operators:
                entry = results[f"exact-arith-{table}-{operator}-{index}"]
                if left is None or right is None:
                    if "error" in entry or single_value(entry) != NULL:
                        problems.append(f"{table} {operator} {index}: null operand, non-null result")
                    continue
                rule = exact_arith_rule(left_type, right_type, operator, left, right)
                if error_beyond_native(rule, entry):
                    if not int128_minimum_answer(left_type, operator, left, right):
                        problems.append(f"{table} {left} {operator} {right}: native {entry}, "
                                        f"rule {rule} is no INT128_MIN answer (D11)")
                elif ("error" in entry) != (rule == ("fail",)) and not beyond_native(rule, entry):
                    problems.append(f"{table} {left} {operator} {right}: native {entry}, rule {rule}")
    for name, source, value, target, entry in exact_cast_entries(results):
        if value is None:
            continue
        rule = exact_cast_rule(source, value, target)
        if error_beyond_native(rule, entry):
            decimal = decimal_type(source)
            wide_decimal = decimal is not None and decimal[0] > 18 and target == "UINT128"
            rounds_in = source in FLOATING_TYPES
            if not (wide_decimal or rounds_in):
                problems.append(f"{name}: native failed, rule {rule} (no D11 answer)")
    beyond = sum(1 for _, source, value, target, entry in exact_cast_entries(results)
                 if value is not None and beyond_native(exact_cast_rule(source, value, target), entry))
    if not beyond:
        problems.append("no native wrap (design P5) captured")
    wide_decimal_answers = sum(
        1 for _, source, value, target, entry in exact_cast_entries(results)
        if value is not None and target == "UINT128" and decimal_type(source) is not None
        and decimal_type(source)[0] > 18
        and error_beyond_native(exact_cast_rule(source, value, target), entry))
    if not wide_decimal_answers:
        problems.append("no INT128-backed decimal cast to UINT128 that Ladybug4j answers (D11)")
    minimum_answers = sum(
        1 for table, left_type, right_type, pairs, operators in exact_pair_tables()
        for index, (left, right) in enumerate(pairs) for operator, _ in operators
        if int128_minimum_answer(left_type, operator, left, right)
        and error_beyond_native(exact_arith_rule(left_type, right_type, operator, left, right),
                                results[f"exact-arith-{table}-{operator}-{index}"]))
    if not minimum_answers:
        problems.append("no INT128_MIN failure that Ladybug4j answers (D11)")
    division = results[f"exact-arith-X_INT128-DIVIDE-{INT128_PAIR_VALUES.index(-1)}"]
    if "cannot negate INT128_MIN" not in division.get("error", ""):
        problems.append("INT128_MIN / -1 does not fail with the negate message (design P9)")
    arrow = document["oracle"]["arrowDecimalExport"]
    if arrow["valuesHex"][0][4:] != "0" * 28:
        problems.append("narrow negative decimal exported with sign extension; design P4 expects none")
    return problems


# ---------------------------------------------------------------------------------------------
# Temporal types (change 124). Values are stored raw: a DATE is its day count, a timestamp its
# int64 count in the type's unit. They are written through the typed C API parameter binds and
# read back through lbug_value_get_date/_timestamp*, next to native's value text. Native's unit
# multiplications wrap silently (design I2); Ladybug4j fails them (I3), so a wrapped result is a
# `beyond-native` record carrying the message Ladybug4j raises.

INT64_MIN, INT64_MAX = -(2**63), 2**63 - 1
MICROS_PER_DAY = 86_400_000_000
TEMPORAL_TYPES = ["DATE", "TIMESTAMP", "TIMESTAMP_SEC", "TIMESTAMP_MS", "TIMESTAMP_NS",
                  "TIMESTAMP_TZ"]
TIMESTAMP_TYPES = TEMPORAL_TYPES[1:]
# Microseconds per unit for SEC and MS (multiplied into microseconds), and the divisor of NS.
UNIT_MICROS = {"TIMESTAMP_SEC": 1_000_000, "TIMESTAMP_MS": 1000}
MICROS = [None, 0, 1, -1, -999, -1000, -1001, -MICROS_PER_DAY, -MICROS_PER_DAY - 1,
          1577836801000000, 1717200000000001, -62167219200000000, -62135596800000001,
          9223372036854775, 9223372036854776, -9223372036854775, -9223372036854776,
          INT64_MIN, INT64_MAX]
TEMPORAL_VALUES = {
    "DATE": [None, 0, -1, 1, 18262, 19875, -719528, -719162, 106751, 106752, -106752,
             106751991, 106751992, -106751991, -106751992, 200000000, -200000000],
    "TIMESTAMP": MICROS,
    "TIMESTAMP_SEC": [None, 0, 1, -1, 1577836801, -86401, 9223372036, 9223372037,
                      9223372036854, 9223372036855, -9223372036854, -9223372036855,
                      10000000000000, INT64_MIN, INT64_MAX],
    "TIMESTAMP_MS": [None, 0, 1, -1, -999, -1001, 1577836800123, 9223372036854, 9223372036855,
                     -9223372036855, 9223372036854775, 9223372036854776, -9223372036854776,
                     INT64_MIN, INT64_MAX],
    "TIMESTAMP_NS": [None, 0, 1, -1, 999, -999, -1000, -1001, 1000, 1500, -86400000000001,
                     1577836801000000000, INT64_MIN, INT64_MAX],
    "TIMESTAMP_TZ": MICROS,
}
TEMPORAL_PAIR_VALUES = [INT64_MIN, -1, 0, 1, INT64_MAX, None]
# Mixed-type rows (d, ts, sec, ms, ns, tz) whose implicit casts cannot overflow; row 0 holds
# the P9 pair (NS 1500 against TIMESTAMP 1 is equal after truncation).
TEMPORAL_MIXED_COLUMNS = list(zip(("d", "ts", "sec", "ms", "ns", "tz"), TEMPORAL_TYPES))
TEMPORAL_MIXED_ROWS = [
    (0, 1, 0, 1, 1500, 0),
    (-1, -1, -1, -1000, 1000, -1),
    (1, 86400000000, 86400, 86400000, 86400000000000, 86400000000),
    (None, None, None, None, None, None),
    (18262, 1577836800000000, 1577836800, 1577836800000, 1577836800000000999, 1577836800000000),
]
TEMPORAL_MIXED_TESTS = [("d", "ts"), ("ns", "ts"), ("sec", "ms"), ("ms", "ns"), ("tz", "ns"),
                        ("d", "tz"), ("d", "sec"), ("tz", "ts"), ("d", "ns")]
# String constants cast to each timestamp type at bind time; the second group fails to parse.
TEMPORAL_STRINGS = [
    "2024-06-01 00:00:00.000001", "1970-01-01 00:00:00-10", "2020/01/02T03:04:05.1234567Z",
    "2020-01-02", "1970-01-01 00:00:00.0046", "2020\\01\\02 03:04:05", "2020 01 02 03:04:05",
    " 2020-01-02 ", "2020-01-02  03:04:05", "2020-1-2 3:04:05", "2020-01-02T03:04:05+0130",
    "2020-01-02 03:04:05+01:30", "2020-01-02T03:04:05Z+01", "2020-01-02 03:04:05-00:30",
    "2020-01-02 03:04:05.", "1969-12-31 23:59:59.5", "1969-12-31 23:59:59.9996",
    "1969-12-31 23:59:59.999999999", "20200-01-02", "0001-01-01", "0000-01-01",
    "2262-04-11 23:47:16.854775", "2262-04-12", "1677-09-21 00:12:43.145225",
    "294247-01-10 04:00:54.775807", "294247-01-10 04:00:54.775808", "294247-12-31",
    "2020-01-02 03:04:05+14", "2020-01-02 03:04:05-23:59", "2020-01-02 03:04:05.123456-12:34",
    "2020-01-01 24:00:00", "x", "2020-01-02 03:04", "2020-01-02 03:04:05 +01",
    "2020-01-02 03:04:05+1", "2020-01-02x", "2020-02-30", "-0001-12-31 23:59:59.5",
    "2020-01-02 03:04:05 Z", "", "2020-01-02 03:60:00", "2020-01-02 03:04:60",
    "2020-01-02T", "294248-01-01", "294247-01-10 04:00:54.775807-01", "2020-01-02 ",
    "2020-01-02T03:04:05+01:3", "2020-01-02 03:04:05+0", "2020-01-02 03:04:05Z ",
]
TEMPORAL_PARSE_FORMS = ["TIMESTAMP()", *TIMESTAMP_TYPES]


def temporal_setup() -> list[tuple[str, dict]]:
    """(statement, {parameter: [type, raw value]}) of the temporal tables."""
    out = []
    for type_name in TEMPORAL_TYPES:
        out.append((f"CREATE NODE TABLE TC_{type_name}(id INT64 PRIMARY KEY, v {type_name});", {}))
        for index, value in enumerate(TEMPORAL_VALUES[type_name]):
            if value is None:
                out.append((f"CREATE (:TC_{type_name} {{id: {index}}});", {}))
            else:
                out.append((f"CREATE (:TC_{type_name} {{id: {index}, v: $v}});",
                            {"v": [type_name, value]}))
    for type_name in TIMESTAMP_TYPES:
        out.append((f"CREATE NODE TABLE TP_{type_name}(id INT64 PRIMARY KEY, l {type_name}, "
                    f"r {type_name});", {}))
        for index, (left, right) in enumerate(temporal_pairs()):
            names = [name for name, value in (("l", left), ("r", right)) if value is not None]
            fields = "".join(f", {name}: ${name}" for name in names)
            out.append((f"CREATE (:TP_{type_name} {{id: {index}{fields}}});",
                        {name: [type_name, value] for name, value in (("l", left), ("r", right))
                         if value is not None}))
    columns = ", ".join(f"{name} {type_name}" for name, type_name in TEMPORAL_MIXED_COLUMNS)
    out.append((f"CREATE NODE TABLE TM(id INT64 PRIMARY KEY, {columns});", {}))
    for index, row in enumerate(TEMPORAL_MIXED_ROWS):
        present = [(name, type_name, value)
                   for (name, type_name), value in zip(TEMPORAL_MIXED_COLUMNS, row) if value is not None]
        fields = "".join(f", {name}: ${name}" for name, _, _ in present)
        out.append((f"CREATE (:TM {{id: {index}{fields}}});",
                    {name: [type_name, value] for name, type_name, value in present}))
    return out


def temporal_pairs() -> list[tuple]:
    return [(left, right) for left in TEMPORAL_PAIR_VALUES for right in TEMPORAL_PAIR_VALUES]


def temporal_parse_call(form: str, text: str) -> str:
    literal_text = cypher_string(text)
    return f"timestamp({literal_text})" if form == "TIMESTAMP()" else f"CAST({literal_text} AS {form})"


def temporal_queries() -> list[tuple[str, str]]:
    """Queries whose DATE and timestamp results are captured raw, with native's text."""
    out = []
    for type_name in TEMPORAL_TYPES:
        out.append((f"temporal-values-{type_name}",
                    f"MATCH (c:TC_{type_name}) RETURN c.id, c.v ORDER BY c.id;"))
        for target in TEMPORAL_TYPES:
            if target != type_name:
                out.append((f"temporal-cast-{type_name}-{target}",
                            f"MATCH (c:TC_{type_name}) RETURN c.id, CAST(c.v AS {target}) "
                            "ORDER BY c.id;"))
    for type_name in TIMESTAMP_TYPES:
        tests = ", ".join(f"a.l {symbol} a.r" for _, symbol in OPERATORS)
        out.append((f"temporal-compare-{type_name}",
                    f"MATCH (a:TP_{type_name}) RETURN a.id, {tests} ORDER BY a.id;"))
    tests = ", ".join(f"x.{left} {symbol} y.{right}"
                      for left, right in TEMPORAL_MIXED_TESTS for _, symbol in OPERATORS)
    out.append(("temporal-mixed",
                f"MATCH (x:TM), (y:TM) RETURN x.id, y.id, {tests} ORDER BY x.id, y.id;"))
    for index, text in enumerate(TEMPORAL_STRINGS):
        for form in TEMPORAL_PARSE_FORMS:
            out.append((f"temporal-parse-{form}-{index}",
                        f"RETURN {temporal_parse_call(form, text)};"))
    return out


# ---------------------------------------------------------------------------------------------
# INTERVAL (change 144). Values are (months, days, micros).

INT32_MIN, INT32_MAX = -(2**31), 2**31 - 1
HOUR_MICROS = 3_600_000_000
# Equal values of different spelling, carries, each sign, and every field's extremes.
INTERVAL_COMPARE_VALUES = [
    (0, 0, 0), (1, 0, 0), (0, 30, 0), (0, 0, 720 * HOUR_MICROS), (0, 29, 24 * HOUR_MICROS),
    (0, 30, -1), (0, 29, MICROS_PER_DAY - 1), (0, 31, 0), (1, -1, 0), (-1, 0, 0), (0, -30, 0),
    (0, 0, -1), (0, 0, 1), (0, 1, 0), (0, 0, MICROS_PER_DAY), (14, 3, 14706500000),
    (INT32_MIN, 0, 0), (INT32_MAX, 0, 0), (0, INT32_MIN, 0), (0, INT32_MAX, 0),
    (0, 0, INT64_MIN), (0, 0, INT64_MAX), (INT32_MIN, INT32_MIN, INT64_MIN),
    (INT32_MAX, INT32_MAX, INT64_MAX),
]
INTERVAL_TEXT_VALUES = INTERVAL_COMPARE_VALUES + [
    (1, -2, 3), (12, 0, 0), (13, 0, 0), (-14, 0, 0), (24, 1, 1), (0, 2, 1_500_000), (0, -1, -1),
    (0, 0, 3_599_999_999), (0, 0, 36_000_000_000), (0, 0, 1000), (0, 0, 100_000), (1, 1, 1),
    (INT32_MIN, INT32_MAX, INT64_MAX), (INT32_MAX, INT32_MIN, INT64_MIN + 1),
]
INTERVAL_ARITH_VALUES = [
    (0, 0, 0), (1, 2, 10_800_000_000), (1, 0, 0), (0, 1, 0), (0, 0, 1), (-1, 0, 0), (0, -1, 0),
    (0, 0, -1), (1, -1, 0), (INT32_MAX, 0, 0), (INT32_MIN, 0, 0), (0, INT32_MAX, 0),
    (0, INT32_MIN, 0), (0, 0, INT64_MAX), (0, 0, INT64_MIN), (1, 0, 2**62),
]
INTERVAL_DIVIDENDS = INTERVAL_ARITH_VALUES + [
    (5, 0, 0), (1, 1, 0), (0, 3, 0), (0, 0, -3_600_000_000), (0, 200_000_000, 0),
    (INT32_MIN, INT32_MIN, INT64_MIN), (INT32_MAX, INT32_MAX, INT64_MAX),
]
INTERVAL_DIVISORS = [1, -1, 2, -2, 3, -3, 300_000_000, INT64_MAX, INT64_MIN, 0]
INTERVAL_FACTORS = [2, -1, 0, 1, 3, INT64_MAX, INT64_MIN]
INTERVAL_STEP_VALUES = [
    (0, 0, 0), (1, 0, 0), (-1, 0, 0), (13, 0, 0), (-13, 0, 0), (0, 1, 0), (0, -1, 0),
    (0, 0, 25 * HOUR_MICROS), (0, 0, -25 * HOUR_MICROS), (0, 0, 2_000_000), (0, 0, -1),
    (0, 0, 1), (1, 1, MICROS_PER_DAY + 1), (1, 0, 2 * HOUR_MICROS), (INT32_MAX, 0, 0),
    (INT32_MIN, 0, 0), (0, INT32_MAX, 0), (0, INT32_MIN, 0), (0, 0, INT64_MAX), (0, 0, INT64_MIN),
]
INTERVAL_STRINGS = [
    "1 day", "2 days", "1 month", "1 mon", "2 mons", "1 year", "2 yrs", "1 week", "1 quarter",
    "1 decade", "1 century", "1 millennium", "1 hour", "2 hrs", "1 minute", "3 mins", "1 second",
    "4 secs", "5 ms", "6 milliseconds", "7 us", "8 microseconds", "30 days", "720 hours",
    "29 days 24 hours", "1 year 2 mons 3 days 04:05:06.5", "1 day 2 hours", "1.5 days",
    "1.5 months", "1.5 weeks", "0.25 quarter", "1.5 years", "1.5 hours", "0.5 us", "1.999999 us",
    "04:05:06", "04:05:06.123456", "100:00:00", "999999999:59:59.999999", "@ 1 day", "  1 day  ",
    "1DAY", "1 DAY", "2147483647 days", "2147483647 months", "9223372036854775807 us",
    "0 days", "0 us",
    # Rejected forms.
    "", " ", "x", "-1 day", "1 day ago", "1", "1 fortnight", "1 day x", "2147483648 days",
    "2147483648 months", "9223372036854775808 us", "9223372036854775807 hours",
    "1000000000 years", "99:99:99", "1:2", "1000000000:00:00",
]
INTERVAL_DATES = [
    18292, 18352, 18276, 17955, 0, -3562, 106751991, INT32_MAX, INT32_MIN, -1,
]
INTERVAL_TIMESTAMPS = [
    0, 1, -1, -1_000_000, 1580511600000000, -307886400000000, INT64_MAX, INT64_MIN,
]
# Native's month step accepts these years (date_t.h:68-69).
DATE_MIN_YEAR, DATE_MAX_YEAR = -290307, 294247


def interval_text(value: tuple) -> str:
    """Native's IntervalToStringCast, defined also for `micros` at its minimum."""
    months, day_count, micros = value

    def part(number: int, name: str) -> str | None:
        return None if number == 0 else f"{number} {name}{'' if number == 1 else 's'}"

    years = abs(months) // 12 * (1 if months >= 0 else -1)
    parts = [part(years, "year"), part(months - years * 12, "month"), part(day_count, "day")]
    words = [text for text in parts if text]
    if micros:
        size = abs(micros)
        seconds, fraction = divmod(size, 1_000_000)
        text = f"{'-' if micros < 0 else ''}{seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"
        if fraction:
            text += "." + f"{fraction:06d}".rstrip("0")
        words.append(text)
    return " ".join(words) if words else "00:00:00"


def interval_key(value: tuple) -> tuple[int, int]:
    months, day_count, micros = value
    return 30 * months + day_count + micros // MICROS_PER_DAY, micros % MICROS_PER_DAY


def interval_compare(operator: str, left: tuple, right: tuple) -> str:
    a, b = interval_key(left), interval_key(right)
    return {"EQUALS": a == b, "NOT_EQUALS": a != b, "LESS_THAN": a < b, "LESS_THAN_EQUALS": a <= b,
            "GREATER_THAN": a > b, "GREATER_THAN_EQUALS": a >= b}[operator] and "true" or "false"


def interval_fits(value: tuple) -> bool:
    return (INT32_MIN <= value[0] <= INT32_MAX and INT32_MIN <= value[1] <= INT32_MAX
            and INT64_MIN <= value[2] <= INT64_MAX)


def interval_operand_text(type_name: str, value) -> str:
    if type_name == "INTERVAL":
        return interval_text(value)
    return str(value) if type_name == "INT64" else temporal_text(type_name, value)


def range_error(symbol: str, left_type: str, left, right_type: str, right, target: str) -> str:
    return (f"Overflow exception: Value {interval_operand_text(left_type, left)} {symbol} "
            f"{interval_operand_text(right_type, right)} is not within {target} range.")


def date_step(day_count: int, value: tuple) -> tuple[int, str | None]:
    """A day count plus an exactly negated or plain interval: months with the month-end clamp,
    then days, then micros truncated toward zero. Returns (days, month-step error)."""
    months, plus_days, micros = value
    result = day_count
    if months != 0:
        year, month, day = days_to_civil(day_count)
        year_diff = trunc_div(months, 12)
        year += year_diff
        month += months - year_diff * 12
        if month > 12:
            year, month = year + 1, month - 12
        elif month <= 0:
            year, month = year - 1, month + 12
        leap = year % 4 == 0 and (year % 100 != 0 or year % 400 == 0)
        last = [31, 29 if leap else 28, 31, 30, 31, 30, 31, 31, 30, 31, 30, 31][month - 1]
        day = min(day, last)
        if not DATE_MIN_YEAR <= year <= DATE_MAX_YEAR:
            return 0, f"Conversion exception: Date out of range: {year}-{month}-{day}."
        result = date_from_civil(year, month, day)
    return result + plus_days + trunc_div(micros, MICROS_PER_DAY), None


def date_from_civil(year: int, month: int, day: int) -> int:
    shifted_year = year - (month <= 2)
    era = shifted_year // 400
    year_of_era = shifted_year - era * 400
    month_index = month - 3 if month > 2 else month + 9
    day_of_year = (153 * month_index + 2) // 5 + day - 1
    day_of_era = year_of_era * 365 + year_of_era // 4 - year_of_era // 100 + day_of_year
    return era * 146097 + day_of_era - 719468


def negated(value: tuple) -> tuple:
    return -value[0], -value[1], -value[2]


def interval_divide(left: tuple, divisor: int) -> tuple:
    months, day_count, micros = left
    month_quotient = trunc_div(months, divisor)
    days_total = day_count + (months - month_quotient * divisor) * 30
    day_quotient = trunc_div(days_total, divisor)
    micros_total = micros + (days_total - day_quotient * divisor) * MICROS_PER_DAY
    return month_quotient, day_quotient, trunc_div(micros_total, divisor)


def interval_rule(symbol: str, left_type: str, left, right_type: str, right) -> tuple:
    """Ladybug4j's outcome: (result type, value) or ("error", message)."""
    shape = (left_type, right_type)
    if shape == ("INTERVAL", "INTERVAL"):
        sign = 1 if symbol == "+" else -1
        value = tuple(a + sign * b for a, b in zip(left, right))
        return ("INTERVAL", value) if interval_fits(value) else (
            "error", range_error(symbol, left_type, left, right_type, right, "INTERVAL"))
    if symbol == "/":
        if right == 0:
            return "error", "Runtime exception: Divide by zero."
        value = interval_divide(left, right)
        return ("INTERVAL", value) if interval_fits(value) else (
            "error", range_error(symbol, left_type, left, right_type, right, "INTERVAL"))
    if symbol == "*":
        interval, factor = (left, right) if left_type == "INTERVAL" else (right, left)
        value = tuple(field * factor for field in interval)
        return ("INTERVAL", value) if interval_fits(value) else (
            "error", range_error(symbol, left_type, left, right_type, right, "INTERVAL"))
    if shape == ("DATE", "DATE"):
        return "INT64", left - right
    if shape == ("TIMESTAMP", "TIMESTAMP"):
        difference = abs(left - right)
        sign = -1 if left < right else 1
        return "INTERVAL", (0, sign * (difference // MICROS_PER_DAY),
                            sign * (difference % MICROS_PER_DAY))
    interval = right if right_type == "INTERVAL" else left
    if symbol == "-":
        interval = negated(interval)
    base_type = left_type if right_type == "INTERVAL" else right_type
    base = left if right_type == "INTERVAL" else right
    if base_type == "DATE":
        result, month_error = date_step(base, interval)
        if month_error:
            return "error", month_error
        if not INT32_MIN <= result <= INT32_MAX:
            return "error", range_error(symbol, left_type, left, right_type, right, "DATE")
        return "DATE", result
    day_count = base // MICROS_PER_DAY
    time = base - day_count * MICROS_PER_DAY
    result_days, month_error = date_step(day_count, interval)
    if month_error:
        return "error", month_error
    time += interval[2] - trunc_div(interval[2], MICROS_PER_DAY) * MICROS_PER_DAY
    if time >= MICROS_PER_DAY:
        time, result_days = time - MICROS_PER_DAY, result_days + 1
    elif time < 0:
        time, result_days = time + MICROS_PER_DAY, result_days - 1
    result = result_days * MICROS_PER_DAY + time
    if not INT64_MIN <= result <= INT64_MAX:
        return "error", range_error(symbol, left_type, left, right_type, right, "TIMESTAMP")
    return "TIMESTAMP", result


def interval_op_cases() -> list[tuple]:
    """(symbol, left type, left, right type, right) of every operator case."""
    out = []
    for symbol in "+-":
        out += [(symbol, "INTERVAL", l, "INTERVAL", r)
                for l in INTERVAL_ARITH_VALUES for r in INTERVAL_ARITH_VALUES]
    out += [("/", "INTERVAL", l, "INT64", r) for l in INTERVAL_DIVIDENDS for r in INTERVAL_DIVISORS]
    for factor in INTERVAL_FACTORS:
        for value in INTERVAL_ARITH_VALUES:
            out += [("*", "INTERVAL", value, "INT64", factor), ("*", "INT64", factor, "INTERVAL", value)]
    for base_type, bases in (("DATE", INTERVAL_DATES), ("TIMESTAMP", INTERVAL_TIMESTAMPS)):
        for base in bases:
            for value in INTERVAL_STEP_VALUES:
                out += [("+", base_type, base, "INTERVAL", value),
                        ("+", "INTERVAL", value, base_type, base),
                        ("-", base_type, base, "INTERVAL", value)]
        out += [("-", base_type, l, base_type, r) for l in bases for r in bases]
    return out


def interval_never_sent(case: tuple) -> bool:
    """The inputs native crashes on, and `*`, which it does not define."""
    symbol, left_type, left, right_type, right = case
    if symbol == "*" or (symbol == "/" and right == 0):
        return True
    if (left_type, right_type) == ("INTERVAL", "INTERVAL"):
        micros = left[2] + right[2] if symbol == "+" else left[2] - right[2]
        return not INT64_MIN <= micros <= INT64_MAX
    return False


def interval_oracle_cases() -> list[tuple[str, str, dict]]:
    """(name, query, {parameter: [type, raw]}) of every case the oracle runs."""
    out = []
    for index, value in enumerate(INTERVAL_TEXT_VALUES):
        out.append((f"interval-value-{index}", "RETURN $l;", {"l": ["INTERVAL", list(value)]}))
    tests = ", ".join(f"$l {symbol} $r" for _, symbol in OPERATORS)
    for x, left in enumerate(INTERVAL_COMPARE_VALUES):
        for y, right in enumerate(INTERVAL_COMPARE_VALUES):
            out.append((f"interval-compare-{x}-{y}", f"RETURN {tests};",
                        {"l": ["INTERVAL", list(left)], "r": ["INTERVAL", list(right)]}))
    for index, text in enumerate(INTERVAL_STRINGS):
        out.append((f"interval-parse-{index}", f"RETURN CAST({cypher_string(text)} AS INTERVAL);", {}))
    for index, case in enumerate(interval_op_cases()):
        if interval_never_sent(case):
            continue
        symbol, left_type, left, right_type, right = case
        parameters = {"l": [left_type, list(left) if left_type == "INTERVAL" else left],
                      "r": [right_type, list(right) if right_type == "INTERVAL" else right]}
        out.append((f"interval-op-{index}", f"RETURN $l {symbol} $r;", parameters))
    return out


def interval_field(type_name: str, value) -> str:
    return ",".join(map(str, value)) if type_name == "INTERVAL" else str(value)


def interval_native_cell(cell, type_name: str) -> tuple[str, str]:
    """(raw, native text) of a captured result; a `micros` minimum has no native text."""
    if type_name == "INTERVAL":
        return ",".join(map(str, cell[:3])), NULL if cell[3] is None else cell[3]
    if type_name == "INT64":
        return str(cell), str(cell)
    return str(cell[0]), cell[1]


def interval_outcome_fields(outcome: tuple) -> list[str]:
    """`type raw text`, or `error \\N message`, of a reference outcome."""
    if outcome[0] == "error":
        return ["error", NULL, outcome[1]]
    return [outcome[0], interval_field(outcome[0], outcome[1]),
            interval_operand_text(outcome[0], outcome[1])]


def interval_case_records(results: dict) -> list[str]:
    """Interval records, operands as `months,days,micros`, day counts or raw micros:
    `interval-value v text`, `interval-text-beyond-native v text` (native cannot format `micros`
    at its minimum), `interval-parse hex(text) v text`, `interval-parse-error hex(text) message`,
    `interval-compare OP l r result`, `interval-compare-beyond-native OP l r native result`,
    `interval-op SYMBOL LTYPE l RTYPE r TYPE raw text`, `interval-op-error SYMBOL LTYPE l RTYPE r
    message`, and `interval-op-beyond-native SYMBOL LTYPE l RTYPE r native TYPE raw text`, where
    `native` is `not-sent` for an input that never reached the oracle, `message:<text>` for a
    native error, or native's raw result, and TYPE is `error` with `\\N` and the message when
    Ladybug4j fails."""
    lines = []
    for index, value in enumerate(INTERVAL_TEXT_VALUES):
        ((cell,),) = results[f"interval-value-{index}"]["rows"]
        field = interval_field("INTERVAL", value)
        if cell[3] is None:
            lines.append("\t".join(["interval-text-beyond-native", field, interval_text(value)]))
        else:
            lines.append("\t".join(["interval-value", field, cell[3]]))
    for x, left in enumerate(INTERVAL_COMPARE_VALUES):
        for y, right in enumerate(INTERVAL_COMPARE_VALUES):
            ((*outcomes,),) = results[f"interval-compare-{x}-{y}"]["rows"]
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                native = truth(outcome)
                own = interval_compare(operator, left, right)
                fields = [operator, interval_field("INTERVAL", left), interval_field("INTERVAL", right)]
                if native == own:
                    lines.append("\t".join(["interval-compare", *fields, own]))
                else:
                    lines.append("\t".join(["interval-compare-beyond-native", *fields, native, own]))
    for index, text in enumerate(INTERVAL_STRINGS):
        entry = results[f"interval-parse-{index}"]
        encoded = text.encode().hex()
        if "error" in entry:
            lines.append("\t".join(["interval-parse-error", encoded, entry["error"]]))
        else:
            ((cell,),) = entry["rows"]
            lines.append("\t".join(["interval-parse", encoded, interval_field("INTERVAL", cell[:3]), cell[3]]))
    for index, case in enumerate(interval_op_cases()):
        symbol, left_type, left, right_type, right = case
        shape = [symbol, left_type, interval_field(left_type, left), right_type,
                 interval_field(right_type, right)]
        outcome = interval_rule(*case)
        fields = interval_outcome_fields(outcome)
        entry = results.get(f"interval-op-{index}")
        if entry is None:
            lines.append("\t".join(["interval-op-beyond-native", *shape, "not-sent", *fields]))
        elif "error" in entry:
            if outcome == ("error", entry["error"]):
                lines.append("\t".join(["interval-op-error", *shape, entry["error"]]))
            else:
                lines.append("\t".join(["interval-op-beyond-native", *shape,
                                        "message:" + entry["error"], *fields]))
        else:
            ((cell,),) = entry["rows"]
            raw, text = interval_native_cell(cell, outcome[0]) if outcome[0] != "error" else (
                interval_error_native_raw(cell), NULL)
            if outcome[0] != "error" and raw == fields[1] and text == fields[2]:
                lines.append("\t".join(["interval-op", *shape, *fields]))
            else:
                lines.append("\t".join(["interval-op-beyond-native", *shape, raw, *fields]))
    return lines


def interval_error_native_raw(cell) -> str:
    """Native's raw result where Ladybug4j fails: its value wrapped."""
    if isinstance(cell, list):
        return ",".join(map(str, cell[:3])) if len(cell) == 4 else str(cell[0])
    return str(cell)


def interval_divergence_problem(case: tuple, entry: dict | None) -> str | None:
    """A difference from native is accepted only for a recorded reason: native wraps a field or a
    DATE or TIMESTAMP result or a DATE or TIMESTAMP difference, native's division reads a negative operand as
    unsigned, or native negates a field minimum in a subtraction."""
    outcome = interval_rule(*case)
    if entry is None:
        return None
    symbol, left_type, left, right_type, right = case
    negates_minimum = symbol == "-" and right_type == "INTERVAL" and (
        INT32_MIN in right[:2] or right[2] == INT64_MIN)
    if "error" in entry:
        if outcome == ("error", entry["error"]) or (negates_minimum and outcome[0] == "error"):
            return None
        return f"{case}: native error {entry['error']}"
    ((cell,),) = entry["rows"]
    if outcome[0] == "error":
        return None
    # Native subtracts two int32 day counts in int32.
    if (left_type, right_type) == ("DATE", "DATE") and not INT32_MIN <= left - right <= INT32_MAX:
        return None
    # Native subtracts two timestamps in int64.
    if (left_type, right_type) == ("TIMESTAMP", "TIMESTAMP") and not INT64_MIN <= left - right <= INT64_MAX:
        return None
    raw, text = interval_native_cell(cell, outcome[0])
    if raw == interval_field(outcome[0], outcome[1]) and text in (NULL, interval_operand_text(outcome[0], outcome[1])):
        return None
    if symbol == "/" and (right < 0 or any(field < 0 for field in left)
                          or interval_division_wraps(left, right)):
        return None
    if negates_minimum:
        return None
    return f"{case}: native {raw} {text}, rule {outcome}"


def interval_division_wraps(left: tuple, divisor: int) -> bool:
    """Whether native's int32 day or int64 micros intermediate wraps for non-negative operands."""
    months, day_count, micros = left
    total_days = day_count + (months % divisor) * 30
    if total_days > INT32_MAX:
        return True
    return micros + (total_days % divisor) * MICROS_PER_DAY > INT64_MAX


def interval_coverage(results: dict) -> list[str]:
    problems = []
    for index, value in enumerate(INTERVAL_TEXT_VALUES):
        ((cell,),) = results[f"interval-value-{index}"]["rows"]
        if tuple(cell[:3]) != value:
            problems.append(f"interval {value}: read back {cell[:3]}")
        if cell[3] is not None and cell[3] != interval_text(value):
            problems.append(f"interval {value}: native text {cell[3]!r}, rule {interval_text(value)!r}")
    for index, text in enumerate(INTERVAL_STRINGS):
        entry = results[f"interval-parse-{index}"]
        if "error" not in entry:
            ((cell,),) = entry["rows"]
            if cell[3] != interval_text(tuple(cell[:3])):
                problems.append(f"parse {text!r}: native text {cell[3]!r}")
    for index, case in enumerate(interval_op_cases()):
        problem = interval_divergence_problem(case, results.get(f"interval-op-{index}"))
        if problem:
            problems.append(problem)
    return problems


def wrap64(value: int) -> int:
    return ((value + 2**63) % 2**64) - 2**63


def trunc_div(left: int, right: int) -> int:
    quotient = abs(left) // abs(right)
    return quotient if (left < 0) == (right < 0) else -quotient


def overflow_message(left: int, right: int) -> str:
    return f"Overflow exception: Value {left} * {right} is not within INT64 range."


def checked_multiply(left: int, right: int, failure: list) -> int:
    """Native's wrapped product; the first overflow's message is appended to `failure`."""
    product = left * right
    if not INT64_MIN <= product <= INT64_MAX and not failure:
        failure.append(overflow_message(left, right))
    return wrap64(product)


def to_micros(type_name: str, value: int, failure: list) -> int:
    if type_name == "DATE":
        return checked_multiply(value, MICROS_PER_DAY, failure)
    if type_name in UNIT_MICROS:
        return checked_multiply(value, UNIT_MICROS[type_name], failure)
    if type_name == "TIMESTAMP_NS":
        return trunc_div(value, 1000)
    return value


def from_micros(type_name: str, micros: int, failure: list) -> int:
    if type_name == "DATE":
        return micros // MICROS_PER_DAY
    if type_name in UNIT_MICROS:
        return trunc_div(micros, UNIT_MICROS[type_name])
    if type_name == "TIMESTAMP_NS":
        return checked_multiply(micros, 1000, failure)
    return micros


def temporal_cast_rule(source: str, target: str, value: int) -> tuple[int, str | None]:
    """Native's wrapped result of a cast, and the message Ladybug4j fails with, if any."""
    failure: list = []
    result = from_micros(target, to_micros(source, value, failure), failure)
    return result, (failure[0] if failure else None)


def days_to_civil(days: int) -> tuple[int, int, int]:
    """Proleptic Gregorian (year, month, day) of a day count, year 0 included."""
    shifted = days + 719468
    era = shifted // 146097
    day_of_era = shifted - era * 146097
    year_of_era = (day_of_era - day_of_era // 1460 + day_of_era // 36524
                   - day_of_era // 146096) // 365
    day_of_year = day_of_era - (365 * year_of_era + year_of_era // 4 - year_of_era // 100)
    month_index = (5 * day_of_year + 2) // 153
    day = day_of_year - (153 * month_index + 2) // 5 + 1
    month = month_index + 3 if month_index < 10 else month_index - 9
    year = year_of_era + era * 400 + (month <= 2)
    return year, month, day


def date_text(days: int) -> str:
    year, month, day = days_to_civil(days)
    suffix = ""
    if year <= 0:
        year, suffix = 1 - year, " (BC)"
    return f"{year:04d}-{month:02d}-{day:02d}{suffix}"


def temporal_text(type_name: str, value: int) -> str:
    """Native's value text: the wrapped microsecond value's date, time, trimmed fraction, and
    `+00` for TIMESTAMP_TZ."""
    if type_name == "DATE":
        return date_text(value)
    micros = to_micros(type_name, value, [])
    days = micros // MICROS_PER_DAY
    rest = micros - days * MICROS_PER_DAY
    seconds, fraction = divmod(rest, 1_000_000)
    text = f"{date_text(days)} {seconds // 3600:02d}:{seconds // 60 % 60:02d}:{seconds % 60:02d}"
    if fraction:
        text += "." + f"{fraction:06d}".rstrip("0")
    return text + ("+00" if type_name == "TIMESTAMP_TZ" else "")


def temporal_value(cell) -> tuple[str, str]:
    """(raw, text) of a captured temporal cell, `\\N` for both when null."""
    return (NULL, NULL) if cell is None else (str(cell[0]), cell[1])


def temporal_parse_entries(results: dict):
    """(index, text, form, oracle entry, expected failure) of every string constant; a parsed
    value whose microseconds wrapped fails with native's parse message, and a TIMESTAMP_NS
    value whose scaling overflows with the multiplication message (design I4). Ladybug4j applies
    the offset in every form (change 135.17 D14), so a TIMESTAMP value also fails where the
    offset parser wraps."""
    for index, text in enumerate(TEMPORAL_STRINGS):
        micros_entry = results[f"temporal-parse-TIMESTAMP_TZ-{index}"]
        for form in TEMPORAL_PARSE_FORMS:
            entry = results[f"temporal-parse-{form}-{index}"]
            failure = None
            if "error" not in entry:
                type_name = "TIMESTAMP" if form == "TIMESTAMP()" else form
                if ladybug4j_wraps(form, text):
                    failure = ("Conversion exception: Error occurred during parsing "
                               f"{type_name}. Given: \"{text}\". Expected format: "
                               "(YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])")
                elif type_name == "TIMESTAMP_NS":
                    micros = int(single_temporal(micros_entry)[0])
                    if not INT64_MIN <= micros * 1000 <= INT64_MAX:
                        failure = overflow_message(micros, 1000)
            yield index, text, form, entry, failure


# Strings whose microsecond value native wraps while parsing, by parser: `local` is
# TIMESTAMP's parser (offset ignored), `offset` the parser of the other four types (offset
# applied). The date's microseconds plus the time, or minus the offset, leave the INT64 range;
# the coverage check confirms each one from the captures.
TEMPORAL_WRAPPED_STRINGS = {
    "294247-01-10 04:00:54.775808": {"local", "offset"},
    "294247-12-31": {"local", "offset"},
    "294247-01-10 04:00:54.775807-01": {"offset"},
}


def temporal_parser(form: str) -> str:
    return "local" if form in ("TIMESTAMP()", "TIMESTAMP") else "offset"


def ladybug4j_wraps(form: str, text: str) -> bool:
    """Whether Ladybug4j's parse of `text` in `form` leaves the INT64 range: native's parser's
    wrap, and for TIMESTAMP also the offset parser's, since Ladybug4j applies the offset there
    too (change 135.17 D14)."""
    wrapped = TEMPORAL_WRAPPED_STRINGS.get(text, ())
    if temporal_parser(form) == "local":
        return bool(wrapped)
    return "offset" in wrapped


def ladybug4j_local_value(results: dict, index: int, entry: dict) -> tuple[str, str]:
    """(raw, text) Ladybug4j gives a TIMESTAMP form that native's local parser accepted: the
    TIMESTAMP_TZ capture of the same text (the offset applied, same µs unit) when the offset
    parser accepts it, else native's value (no offset can be present, as with a lone `T`)."""
    tz = results[f"temporal-parse-TIMESTAMP_TZ-{index}"]
    if "error" in tz:
        return temporal_value(single_temporal(entry))
    raw = int(single_temporal(tz)[0])
    return str(raw), temporal_text("TIMESTAMP", raw)


def single_temporal(entry: dict):
    ((cell,),) = entry["rows"]
    return cell


def temporal_cases(results: dict) -> list[str]:
    """Temporal records; values are raw (days or the int64 count in the type's unit) followed
    by native's text where a value is produced: `temporal-value TYPE raw text`,
    `temporal-cast SOURCE TARGET v raw text`, `temporal-cast-beyond-native SOURCE TARGET v
    native-raw native-text message` (native wraps a multiplication; Ladybug4j fails with
    `message`, design I3), `temporal-compare TYPE OP l r result`, `temporal-mixed LTYPE RTYPE
    OP l r result`, `temporal-parse FORM hex(text) raw text`, `temporal-parse-error FORM
    hex(text) message`, `temporal-parse-beyond-native FORM hex(text) native-raw native-text
    message`, `temporal-parse-offset-beyond-native FORM hex(text) native-raw native-text raw
    text` (a TIMESTAMP form whose offset native ignores and Ladybug4j applies, change 135.17
    D14), and `temporal-hash TYPE v hash`. FORM is a timestamp type for a cast of a string
    constant, or `TIMESTAMP()` for the `timestamp(<string>)` call."""
    lines = []
    for type_name in TEMPORAL_TYPES:
        for _, cell in results[f"temporal-values-{type_name}"]["rows"]:
            lines.append("\t".join(["temporal-value", type_name, *temporal_value(cell)]))
    for source in TEMPORAL_TYPES:
        values = TEMPORAL_VALUES[source]
        for target in TEMPORAL_TYPES:
            if target == source:
                continue
            for (_, cell), value in zip(results[f"temporal-cast-{source}-{target}"]["rows"], values):
                raw, text = temporal_value(cell)
                message = None if value is None else temporal_cast_rule(source, target, value)[1]
                if message is None:
                    lines.append("\t".join(["temporal-cast", source, target, operand(value), raw, text]))
                else:
                    lines.append("\t".join(["temporal-cast-beyond-native", source, target,
                                            str(value), raw, text, message]))
    for type_name in TIMESTAMP_TYPES:
        pairs = temporal_pairs()
        for identifier, *outcomes in results[f"temporal-compare-{type_name}"]["rows"]:
            left, right = pairs[int(identifier)]
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                lines.append("\t".join(["temporal-compare", type_name, operator, operand(left),
                                        operand(right), truth(outcome)]))
    types = dict(TEMPORAL_MIXED_COLUMNS)
    for x, y, *outcomes in results["temporal-mixed"]["rows"]:
        left_row, right_row = TEMPORAL_MIXED_ROWS[int(x)], TEMPORAL_MIXED_ROWS[int(y)]
        names = [name for name, _ in TEMPORAL_MIXED_COLUMNS]
        tests = [(left, right, operator) for left, right in TEMPORAL_MIXED_TESTS
                 for operator, _ in OPERATORS]
        for (left, right, operator), outcome in zip(tests, outcomes):
            lines.append("\t".join(["temporal-mixed", types[left], types[right], operator,
                                    operand(left_row[names.index(left)]),
                                    operand(right_row[names.index(right)]), truth(outcome)]))
    for index, text, form, entry, failure in temporal_parse_entries(results):
        encoded = text.encode().hex()
        if "error" in entry:
            lines.append("\t".join(["temporal-parse-error", form, encoded, entry["error"]]))
            continue
        raw, rendered = temporal_value(single_temporal(entry))
        if failure is None and temporal_parser(form) == "local":
            own_raw, own_text = ladybug4j_local_value(results, index, entry)
            if own_raw != raw:
                lines.append("\t".join(["temporal-parse-offset-beyond-native", form, encoded,
                                        raw, rendered, own_raw, own_text]))
                continue
        if failure is None:
            lines.append("\t".join(["temporal-parse", form, encoded, raw, rendered]))
        else:
            lines.append("\t".join(["temporal-parse-beyond-native", form, encoded, raw, rendered,
                                    failure]))
    for type_name in TIMESTAMP_TYPES:
        for value in (-1, 0, 1577836800, INT64_MIN, INT64_MAX):
            lines.append("\t".join(["temporal-hash", type_name, str(value),
                                    f"{murmurhash64(value):016x}"]))
    return lines


def temporal_coverage(results: dict) -> list[str]:
    """Every captured value, cast and text agrees with the reference rules above, and the
    design's edge cases are present: P5 remainders before the epoch, each unit's INT64 limits,
    P6's DATE beyond the TIMESTAMP range, P9's NS pair, years before 1, and native wraps."""
    problems = []
    for type_name in TEMPORAL_TYPES:
        rows = results[f"temporal-values-{type_name}"]["rows"]
        for (_, cell), value in zip(rows, TEMPORAL_VALUES[type_name]):
            if value is None:
                if cell is not None:
                    problems.append(f"{type_name}: null stored as {cell}")
            elif cell[0] != value or cell[1] != temporal_text(type_name, value):
                problems.append(f"{type_name} {value}: native {cell}, text rule "
                                f"{temporal_text(type_name, value)}")
        if not {INT64_MIN, INT64_MAX} <= set(TEMPORAL_VALUES[type_name]) and type_name != "DATE":
            problems.append(f"{type_name}: unit INT64 limits missing")
    beyond = 0
    for source in TEMPORAL_TYPES:
        for target in TEMPORAL_TYPES:
            if target == source:
                continue
            entry = results[f"temporal-cast-{source}-{target}"]
            if "error" in entry:
                problems.append(f"cast {source} -> {target}: native failed: {entry['error']}")
                continue
            for (_, cell), value in zip(entry["rows"], TEMPORAL_VALUES[source]):
                if value is None:
                    continue
                expected, message = temporal_cast_rule(source, target, value)
                beyond += message is not None
                if cell[0] != expected or cell[1] != temporal_text(target, expected):
                    problems.append(f"cast {source} {value} -> {target}: native {cell}, rule "
                                    f"{expected}")
    if not beyond:
        problems.append("no native timestamp wrap (design I2) captured")
    date_rows = results["temporal-cast-DATE-TIMESTAMP"]["rows"]
    if date_rows[TEMPORAL_VALUES["DATE"].index(200000000)][1][0] != wrap64(200000000 * MICROS_PER_DAY):
        problems.append("DATE 200000000 -> TIMESTAMP does not record native's wrapped value (P6)")
    mixed = results["temporal-mixed"]["rows"]
    tests = [(left, right, operator) for left, right in TEMPORAL_MIXED_TESTS for operator, _ in OPERATORS]
    if mixed[0][2 + tests.index(("ns", "ts", "EQUALS"))] != "True":
        problems.append("NS 1500 = TIMESTAMP 1 is not true (design P9)")
    for index, text in enumerate(TEMPORAL_STRINGS):
        tz = results[f"temporal-parse-TIMESTAMP_TZ-{index}"]
        for parser in ("local", "offset"):
            forms = [form for form in TEMPORAL_PARSE_FORMS if temporal_parser(form) == parser]
            failed = {form: "error" in results[f"temporal-parse-{form}-{index}"] for form in forms}
            if len(set(failed.values())) != 1:
                problems.append(f"parse {text!r}: {parser} forms disagree on failure {failed}")
            wrapped = parser in TEMPORAL_WRAPPED_STRINGS.get(text, ())
            entry = results[f"temporal-parse-{forms[-1]}-{index}"]
            if wrapped and ("error" in entry or int(single_temporal(entry)[0]) >= 0):
                problems.append(f"parse {text!r}: expected a wrapped negative {parser} value")
    shifted = 0
    for index, text, form, entry, failure in temporal_parse_entries(results):
        if "error" not in entry and failure is None and temporal_parser(form) == "local":
            shifted += ladybug4j_local_value(results, index, entry)[0] != single_temporal(entry)[0]
    if not shifted:
        problems.append("no TIMESTAMP constant whose offset native ignores (change 135.17 D14)")
    for _, text, form, entry, _ in temporal_parse_entries(results):
        if "error" not in entry:
            cell = single_temporal(entry)
            type_name = "TIMESTAMP" if form == "TIMESTAMP()" else form
            if cell[1] != temporal_text(type_name, cell[0]):
                problems.append(f"parse {text!r} as {form}: text {cell[1]!r}, rule "
                                f"{temporal_text(type_name, cell[0])!r}")
    return problems


def worker(library_path: str) -> None:
    """Run the setup statements, then every query; print rows or error messages as JSON."""
    import ctypes

    from lbug_capi import (
        FLOATING_TYPES as FLOATING_VALUE_TYPES,
        TIMESTAMP_SUFFIXES,
        Date,
        FlatTuple,
        Interval,
        PreparedStatement,
        Timestamp,
        arrow_first_row_bytes,
        arrow_formats,
        QueryResult,
        Value,
        close,
        column_types,
        date_raw,
        floating_bits,
        interval_raw,
        load,
        open_in_memory,
        string_result,
        timestamp_raw,
        value_text,
        version,
    )

    request = json.loads(sys.stdin.read())
    lib = load(library_path)
    database, connection = open_in_memory(lib)

    def run_bound(statement_text: str, parameters: dict) -> None:
        """Prepare a setup statement, bind {name: [type, raw]} through the typed C API binds,
        and execute it."""
        statement = PreparedStatement()
        lib.lbug_connection_prepare(ctypes.byref(connection), statement_text.encode(),
                                    ctypes.byref(statement))
        if not lib.lbug_prepared_statement_is_success(ctypes.byref(statement)):
            raise SystemExit(f"setup failed: {statement_text}")
        for name, (type_name, raw) in parameters.items():
            if type_name == "DATE":
                state = lib.lbug_prepared_statement_bind_date(ctypes.byref(statement),
                                                              name.encode(), Date(raw))
            else:
                bind = getattr(lib, f"lbug_prepared_statement_bind_timestamp"
                                    f"{TIMESTAMP_SUFFIXES[type_name]}")
                state = bind(ctypes.byref(statement), name.encode(), Timestamp(raw))
            if state != 0:
                raise SystemExit(f"binding {name} failed: {statement_text}")
        result = QueryResult()
        lib.lbug_connection_execute(ctypes.byref(connection), ctypes.byref(statement),
                                    ctypes.byref(result))
        ok = lib.lbug_query_result_is_success(ctypes.byref(result))
        lib.lbug_query_result_destroy(ctypes.byref(result))
        lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
        if not ok:
            raise SystemExit(f"setup failed: {statement_text}")

    def run(query: str, raw_temporal: bool = False) -> dict:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), query.encode(), ctypes.byref(result))
        return read_result(result, raw_temporal)

    def run_interval_case(query: str, parameters: dict) -> dict:
        """Prepare, bind {name: [type, raw]} through the typed binds, execute, and read raw."""
        statement = PreparedStatement()
        lib.lbug_connection_prepare(ctypes.byref(connection), query.encode(), ctypes.byref(statement))
        if not lib.lbug_prepared_statement_is_success(ctypes.byref(statement)):
            message = string_result(
                lib, lib.lbug_prepared_statement_get_error_message(ctypes.byref(statement)))
            lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
            return {"error": message}
        for name, (type_name, raw) in parameters.items():
            key = name.encode()
            if type_name == "INTERVAL":
                state = lib.lbug_prepared_statement_bind_interval(
                    ctypes.byref(statement), key, Interval(*raw))
            elif type_name == "DATE":
                state = lib.lbug_prepared_statement_bind_date(ctypes.byref(statement), key, Date(raw))
            elif type_name == "TIMESTAMP":
                state = lib.lbug_prepared_statement_bind_timestamp(
                    ctypes.byref(statement), key, Timestamp(raw))
            else:
                state = lib.lbug_prepared_statement_bind_int64(ctypes.byref(statement), key, raw)
            if state != 0:
                raise SystemExit(f"binding {name} failed: {query}")
        result = QueryResult()
        lib.lbug_connection_execute(ctypes.byref(connection), ctypes.byref(statement),
                                    ctypes.byref(result))
        answer = read_result(result, True, raw_integers=True)
        lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
        return answer

    def read_result(result: QueryResult, raw_temporal: bool, raw_integers: bool = False) -> dict:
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
                elif raw_temporal and types[index] == "INTERVAL":
                    fields = interval_raw(lib, value)
                    # Native's formatter negates `micros`, which its minimum does not survive.
                    text = None if fields[2] == -(2**63) else value_text(lib, value)
                    values.append([*fields, text])
                elif raw_integers and types[index] == "INT64":
                    values.append(int(value_text(lib, value)))
                elif raw_temporal and types[index] == "DATE":
                    values.append([date_raw(lib, value), value_text(lib, value)])
                elif raw_temporal and types[index] in TIMESTAMP_SUFFIXES:
                    values.append([timestamp_raw(lib, value, types[index]),
                                   value_text(lib, value)])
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
    for statement, parameters in request["temporalSetup"]:
        run_bound(statement, parameters)
    answers = [run(query, query_index >= request["firstTemporal"])
               for query_index, query in enumerate(request["queries"])]
    answers += [run_interval_case(query, parameters)
                for query, parameters in request["intervalCases"]]
    result = QueryResult()
    lib.lbug_connection_query(ctypes.byref(connection), request["arrowQuery"].encode(),
                              ctypes.byref(result))
    if not lib.lbug_query_result_is_success(ctypes.byref(result)):
        raise SystemExit("the Arrow export query failed")
    arrow = {"query": request["arrowQuery"], "formats": arrow_formats(lib, result),
             "valuesHex": arrow_first_row_bytes(lib, result, 16)}
    lib.lbug_query_result_destroy(ctypes.byref(result))
    close(lib, database, connection)
    print(json.dumps({"version": version(lib), "answers": answers, "arrow": arrow}))


def run_oracle(library: Path) -> tuple[list[dict], dict]:
    """The oracle results of every query, and the P4 Arrow export capture."""
    named = queries()
    request = {"setup": setup_statements(), "temporalSetup": temporal_setup(),
               "queries": [query for _, query in named],
               "firstTemporal": len(named) - len(temporal_queries()),
               "intervalCases": [[query, parameters]
                                 for _, query, parameters in interval_oracle_cases()],
               "arrowQuery": ARROW_DECIMAL_QUERY}
    with tempfile.TemporaryDirectory(prefix="expression-oracle-") as scratch:
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library)],
            input=json.dumps(request), text=True, capture_output=True, cwd=scratch, timeout=1500)
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr[-800:]}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE_ASSET["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    interval = interval_oracle_cases()
    results = [{"name": name, "query": query, **outcome}
               for (name, query), outcome in zip(named, answer["answers"])]
    results += [{"name": name, "query": query, "parameters": parameters, **outcome}
                for (name, query, parameters), outcome
                in zip(interval, answer["answers"][len(named):])]
    return results, answer["arrow"]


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
    # included, as murmurhash64 of its raw bits zero-extended to 64 bits. Ladybug4j hashes every
    # NaN as the canonical NaN (change 135.17, D2), recorded as `beyondNative` where it differs.
    for type_name, width in (("FLOAT", 4), ("DOUBLE", 8)):
        canonical = int(struct.pack(FLOATING_FORMATS[type_name], math.nan).hex(), 16)
        for value in (0.0, -0.0, 1.5, -1.5, math.inf, -math.inf, math.nan, -math.nan):
            bits = struct.pack(FLOATING_FORMATS[type_name], value).hex()
            raw = 0 if value == 0 else int(bits, 16)
            key = {"type": type_name, "value": bits, "hash": f"{murmurhash64(raw):016x}"}
            if math.isnan(value) and raw != canonical:
                key["beyondNative"] = f"{murmurhash64(canonical):016x}"
            keys.append(key)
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
    lines += exact_cases(results)
    lines += temporal_cases(results)
    lines += interval_case_records(results)
    for name in ("case-string", "case-int64"):
        for identifier, outcome in results[name]["rows"]:
            lines.append("\t".join([name, identifier, NULL if outcome is None else outcome]))
    # Native finds no empty needle; Ladybug4j finds it in every non-null value (change 135.17
    # D4): `contains-beyond-native x y native ladybug4j`.
    for x, y, outcome in results["contains"]["rows"]:
        expected = contains_rule(int(x), int(y))
        if outcome is not None and expected is not None and truth(outcome) != truth(expected):
            lines.append("\t".join(["contains-beyond-native", x, y, truth(outcome),
                                    truth(expected)]))
        else:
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
        if "beyondNative" in key:
            # `float-hash-beyond-native TYPE bits native-hash ladybug4j-hash`
            lines.append("\t".join(["float-hash-beyond-native", key["type"], rendered,
                                    key["hash"], key["beyondNative"]]))
            continue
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
    value-or-message`, `int-negate[-error] TYPE v value-or-message`, `int-negate-beyond-native
    TYPE v native-value message` (native wraps a non-zero unsigned value, Ladybug4j fails with the
    message of `0 - v`, change 135.17 D10) and `int-cast[-error] SOURCE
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
            if "error" in entry:
                record = ["int-negate-error", type_name, operand(value), entry["error"]]
            elif type_name.startswith("U") and value not in (None, 0):
                record = ["int-negate-beyond-native", type_name, operand(value),
                          single_value(entry), unsigned_negate_message(type_name, value)]
            else:
                record = ["int-negate", type_name, operand(value), single_value(entry)]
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


def ladybug4j_integer_cast(bits: str, source: str, target: str) -> int | None:
    """Ladybug4j's float -> integer cast (change 135.17, D11): round half to even, then require
    the rounded value in the target range; None when it fails (NaN, infinities, out of range)."""
    value = floating_value(bits, source)
    if math.isnan(value) or math.isinf(value):
        return None
    low, high = CAST_RANGES[target]
    rounded = round(value)
    return rounded if low <= rounded <= high else None


def ieee_compare(operator: str, left: str | None, right: str | None, type_name: str) -> str | None:
    """The IEEE result Ladybug4j returns for a floating comparison of raw operand bits (change
    135.17, D1): every ordered comparison and `=` with a NaN operand is false, `<>` true. None
    for a null operand. Python float comparisons are IEEE, and FLOAT widens to double exactly."""
    if left is None or right is None:
        return None
    l, r = floating_value(left, type_name), floating_value(right, type_name)
    result = {"EQUALS": l == r, "NOT_EQUALS": l != r, "LESS_THAN": l < r,
              "LESS_THAN_EQUALS": l <= r, "GREATER_THAN": l > r,
              "GREATER_THAN_EQUALS": l >= r}[operator]
    return "true" if result else "false"


def floating_cases(results: dict) -> list[str]:
    """Floating records, operands and floating values as raw IEEE bits (lowercase hex):
    `float-compare TYPE OP l r result`, `float-compare-beyond-native TYPE OP l r native-result
    expected` (native computes `<` as `!(>=)` and `<=` as `!(>)`, so a NaN operand makes them
    true; Ladybug4j returns the IEEE `expected`, change 135.17 D1), `float-arith TYPE OP l r
    value`, `float-negate TYPE v value`, `float-power TYPE l r value` (the DOUBLE overload over operands cast to DOUBLE),
    `float-cast SOURCE TARGET v value`, `float-cast-error SOURCE TARGET v message`,
    `float-cast-beyond-native SOURCE TARGET v native-value` (native's range check passes but
    the rounded value lies outside the target; Ladybug4j fails with native's overflow message
    instead, design P3), `float-cast-error-beyond-native SOURCE TARGET v native-message value`
    (native's range check of the unrounded value fails, but the rounded value fits; Ladybug4j
    returns it, change 135.17 D11), and `int-to-float-cast SOURCE TARGET v value`."""
    lines = []
    for type_name in FLOATING_TYPES:
        operands = {}
        for identifier, left, right, *outcomes in results[f"float-compare-{type_name}"]["rows"]:
            operands[identifier] = (operand(left), operand(right))
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                expected = ieee_compare(operator, left, right, type_name)
                if expected is not None and truth(outcome) != expected:
                    lines.append("\t".join(["float-compare-beyond-native", type_name, operator,
                                            *operands[identifier], truth(outcome), expected]))
                else:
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
                answer = None if value is None else ladybug4j_integer_cast(value, type_name, target)
                if "error" in entry and answer is not None:
                    record = ["float-cast-error-beyond-native", type_name, target, operand(value),
                              entry["error"], str(answer)]
                elif "error" in entry:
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


def manifest(facts: list[dict], results: list[dict], arrow: dict, cases_sha: str) -> dict:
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
            "temporalSetup": [[statement, parameters] for statement, parameters in temporal_setup()],
            "results": results,
            "arrowDecimalExport": arrow,
        },
        "derivedFromSource": derived_hashes(),
        "casesFile": {"path": CASES.name, "sha256": cases_sha},
        "nativeFacts": facts,
    }


def contains_rule(x: int, y: int):
    """Ladybug4j's `CONTAINS` of the VALUE_ROWS strings: byte containment, the empty needle
    contained in every value (change 135.17 D4), null for a null operand."""
    haystack, needle = VALUE_ROWS[x][3], VALUE_ROWS[y][3]
    if haystack is None or needle is None:
        return None
    return str(needle.encode() in haystack.encode())


def contains_coverage(results: dict) -> list[str]:
    """Native's `CONTAINS` equals the byte rule except for the empty needle, which native never
    finds; at least one such pair is captured."""
    problems = []
    diverged = 0
    for x, y, outcome in results["contains"]["rows"]:
        expected = contains_rule(int(x), int(y))
        if (outcome is None) != (expected is None):
            problems.append(f"contains {x} {y}: native {outcome}, rule {expected}")
        elif outcome is not None and truth(outcome) != truth(expected):
            if VALUE_ROWS[int(y)][3] != "" or truth(outcome) != "false":
                problems.append(f"contains {x} {y}: native {outcome} differs from the byte rule "
                                "without the D4 empty needle")
            diverged += 1
    if not diverged:
        problems.append("no empty-needle CONTAINS captured (change 135.17 D4)")
    return problems


def coverage(document: dict) -> list[str]:
    problems = []
    results = {entry["name"]: entry for entry in document["oracle"]["results"]}
    if [entry["name"] for entry in document["oracle"]["results"]] != [
            *(n for n, _ in queries()), *(case[0] for case in interval_oracle_cases())]:
        problems.append("oracle results differ from the generator's query list")
    for name, entry in results.items():
        if name.startswith(("arith-", "negate-", "int-arith-", "int-negate-", "int-cast-",
                            "float-cast-", "exact-", "temporal-", "interval-")) \
                and not name.endswith("-floating"):
            if name == "arith-first-error" and "error" not in entry:
                problems.append(f"{name}: expected an error")
            continue
        expect_error = name.startswith("to-date-error-") or name == "to-date-first-error"
        if expect_error != ("error" in entry):
            problems.append(f"{name}: expected {'an error' if expect_error else 'rows'}")
    problems += integer_width_coverage(results)
    problems += floating_coverage(results)
    problems += exact_coverage(document, results)
    problems += temporal_coverage(results)
    problems += interval_coverage(results)
    problems += contains_coverage(results)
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
        # Native checks the unrounded value, so a value rounding up to the lower bound fails
        # there and is answered here (change 135.17, D11). The INT64 bound minus 0.5 is no
        # double, so not every target has such a case.
        answers = sum(1 for target in CAST_TARGETS for index in range(len(floating_cast_values()))
                      if sources[index] is not None
                      and "error" in results[f"float-cast-{type_name}-{target}-{index}"]
                      and ladybug4j_integer_cast(sources[index], type_name, target) is not None)
        if not answers:
            problems.append(f"cast {type_name}: no native failure Ladybug4j answers (D11)")
        index = floating_cast_values().index("127.6")
        entry = results[f"float-cast-{type_name}-INT8-{index}"]
        if "error" in entry:
            problems.append(f"cast {type_name} 127.6 -> INT8: native failed, design P3 expects "
                            "a wrapped value")
        # Native differs from IEEE exactly where `<` or `<=` has a NaN operand (change 135.17,
        # D1); any other difference would be a native fact this generator does not know.
        differences = 0
        for _, left, right, *outcomes in results[f"float-compare-{type_name}"]["rows"]:
            for (operator, _), outcome in zip(OPERATORS, outcomes):
                expected = ieee_compare(operator, left, right, type_name)
                if expected is None or truth(outcome) == expected:
                    continue
                differences += 1
                nan = (math.isnan(floating_value(left, type_name))
                       or math.isnan(floating_value(right, type_name)))
                if not nan or operator not in ("LESS_THAN", "LESS_THAN_EQUALS"):
                    problems.append(f"compare {type_name} {left} {operator} {right}: native "
                                    f"{outcome} differs from IEEE without the D1 NaN rule")
        if not differences:
            problems.append(f"{type_name}: no NaN comparison captured where native and IEEE differ")
        nans = {value for row in results[f"float-arith-{type_name}"]["rows"] for value in row[1:]
                if value is not None and math.isnan(floating_value(value, type_name))}
        if len({value[0] for value in nans}) != 2:
            problems.append(f"{type_name}: arithmetic NaN of both signs not captured")
    return problems


def generate() -> None:
    facts = native_facts()
    results, arrow = run_oracle(oracle_library())
    ROOT.mkdir(parents=True, exist_ok=True)
    draft = manifest(facts, results, arrow, "")
    text = cases_text(draft)
    document = manifest(facts, results, arrow, hashlib.sha256(text.encode()).hexdigest())
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    CASES.write_text(text)
    MANIFEST.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n")
    print(f"wrote {MANIFEST.relative_to(REPO)} ({len(facts)} facts, {len(results)} queries) and "
          f"{CASES.relative_to(REPO)} ({text.count(chr(10))} lines)")


def rewrite_cases() -> None:
    """Rewrites the cases file and its manifest checksum from the recorded oracle results and
    facts, without the native library: for a change to how records are derived, never to
    native captures."""
    recorded = json.loads(MANIFEST.read_text())
    facts = recorded["nativeFacts"]
    results = recorded["oracle"]["results"]
    arrow = recorded["oracle"]["arrowDecimalExport"]
    text = cases_text(manifest(facts, results, arrow, ""))
    document = manifest(facts, results, arrow, hashlib.sha256(text.encode()).hexdigest())
    problems = coverage(document)
    if problems:
        raise SystemExit("; ".join(problems))
    CASES.write_text(text)
    MANIFEST.write_text(json.dumps(document, indent=2, ensure_ascii=False) + "\n")
    print(f"rewrote {CASES.relative_to(REPO)} ({text.count(chr(10))} lines) from the recorded "
          "oracle results")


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
                            recorded["oracle"]["arrowDecimalExport"],
                            hashlib.sha256(expected_text.encode()).hexdigest()):
        problems.append("manifest is stale or was hand-edited")
    if not offline and not problems:
        if native_facts() != recorded["nativeFacts"]:
            problems.append("cited native lines moved or changed at the tag")
        if run_oracle(oracle_library()) != (recorded["oracle"]["results"],
                                            recorded["oracle"]["arrowDecimalExport"]):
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
    elif sys.argv[1:] == ["--rewrite-cases"]:
        rewrite_cases()
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
