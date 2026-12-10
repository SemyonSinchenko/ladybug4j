#!/usr/bin/env python3
"""Generate/check the binder oracle fixtures (stage 12, design D10).

Stdlib-only. The oracle is the released v0.22.1 liblbug shared library (shared loading in
lbug_oracle.py). Each corpus entry runs in its own child process against a throwaway
in-memory database holding only its schema (the benchmark schema, or the integer-width,
floating-type, exact-numeric or temporal schema for entries with `schema: int-widths`,
`schema: float-types`, `schema: exact-types` or `schema: temporal-types`): `lbug_connection_prepare` binds and
plans the exact query text, and a successfully prepared statement is executed on the empty
tables so the result reports native column names, LogicalTypeID codes (with `DECIMAL(p, s)` from the
Arrow schema for decimal columns, whose code carries no precision), and the native renderings
of up to MAX_ROWS result rows (constant projections produce one row, which pins folding). Errors
keep their exact message and the phase (prepare or execute) that raised them.

Usage:
    python3 tools/generate-binder-fixtures.py            # rerun the oracle, rewrite expected.json + manifest
    python3 tools/generate-binder-fixtures.py --check    # verify committed fixtures (no oracle)
    python3 tools/generate-binder-fixtures.py --rewrite-skeletons  # corpus fields over the recorded oracle (no oracle)
    python3 tools/generate-binder-fixtures.py --capture-new  # as --rewrite-skeletons, running the oracle for new entries only
    python3 tools/generate-binder-fixtures.py --worker <lib>   # internal: one entry, JSON on stdin/stdout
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
    EXACT_TYPES_SCHEMA,
    TEMPORAL_TYPES_SCHEMA,
    INTERVAL_TYPES_SCHEMA,
    FLOAT_TYPES_SCHEMA,
    INT_WIDTHS_SCHEMA,
    SCHEMA_FILE,
    benchmark_schema,
    oracle_library,
    read_restricted_yaml,
    sha,
)

ROOT = REPO / "fixtures/native-v49/binder"
CORPUS = ROOT / "corpus.yaml"
EXPECTED = ROOT / "expected.json"
MANIFEST = ROOT / "binder-fixture-manifest.json"
SCHEMA = "ladybug4j.binder-fixture-manifest/1"
EXPECTED_SCHEMA = "ladybug4j.binder-oracle-expectations/1"
ORACLE = {
    **ORACLE_ASSET,
    "entryPoint": "lbug_connection_prepare, then lbug_connection_execute, on an in-memory "
    "database holding only the entry's schema",
    "source": "released binary used as-is; no compilation performed",
}

MAX_ROWS = 3

# Native message prefix -> outcome; a successfully executed statement is `bound`.
PREFIXES = {
    "Binder exception: ": "binder-error",
    "Catalog exception: ": "catalog-error",
    "Conversion exception: ": "conversion-error",
    "Runtime exception: ": "runtime-error",
    "Overflow exception: ": "overflow-error",
}
# A native exception without a class prefix (plain `common::Exception`).
PLAIN_ERROR = "plain-error"
# A query on which Ladybug4j departs from native on purpose (native-failure): an internal native
# failure, a binder error for a deliberate extension such as COUNT over DECIMAL (change 123, I3), or
# a native defect, a query native answers wrongly (change 135.15, N1); unit tests pin its result.
BEYOND_NATIVE = "beyond-native"
INTENTS = {"bound", "unsupported", BEYOND_NATIVE, PLAIN_ERROR, *PREFIXES.values()}
FIELDS = {
    "id",
    "intent",
    "query",
    "query-file",
    "feature",
    "native-failure",
    "span",
    "span-occurrence",
    "parameters",
    "schema",
    "note",
}
# The schemas an entry may bind against; an entry without `schema` uses the benchmark schema.
DEFAULT_SCHEMA = "benchmark"
SCHEMAS = {
    DEFAULT_SCHEMA: benchmark_schema,
    "int-widths": lambda: list(INT_WIDTHS_SCHEMA),
    "float-types": lambda: list(FLOAT_TYPES_SCHEMA),
    "exact-types": lambda: list(EXACT_TYPES_SCHEMA),
    "temporal-types": lambda: list(TEMPORAL_TYPES_SCHEMA),
    "interval-types": lambda: list(INTERVAL_TYPES_SCHEMA),
}
# Parameter value types a corpus entry may bind, as `{name: {type: value}}`; `ANY` is an
# untyped null, a DATE value is an ISO date string, a timestamp value is its stored int64 count
# in the type's unit, an INTERVAL value is its [months, days, micros], and a `DECIMAL(p, s)` value
# is decimal text.
PARAMETER_TYPES = {
    "BOOL": bool,
    "INT64": int,
    "INT32": int,
    "INT16": int,
    "INT8": int,
    "UINT64": int,
    "UINT32": int,
    "UINT16": int,
    "UINT8": int,
    "INT128": int,
    "DOUBLE": float,
    "FLOAT": float,
    "DATE": str,
    "TIMESTAMP": int,
    "TIMESTAMP_SEC": int,
    "TIMESTAMP_MS": int,
    "TIMESTAMP_NS": int,
    "TIMESTAMP_TZ": int,
    "INTERVAL": list,
    "STRING": str,
    "ANY": type(None),
    # A list of JSON values typed as native types a list parameter (change 156.3).
    "LIST": list,
}
# The value range of each integer parameter type.
PARAMETER_RANGES = {
    "INT64": (-(2**63), 2**63 - 1),
    "INT32": (-(2**31), 2**31 - 1),
    "INT16": (-(2**15), 2**15 - 1),
    "INT8": (-(2**7), 2**7 - 1),
    "UINT64": (0, 2**64 - 1),
    "UINT32": (0, 2**32 - 1),
    "UINT16": (0, 2**16 - 1),
    "UINT8": (0, 2**8 - 1),
    "INT128": (-(2**127), 2**127 - 1),
    "TIMESTAMP": (-(2**63), 2**63 - 1),
    "TIMESTAMP_SEC": (-(2**63), 2**63 - 1),
    "TIMESTAMP_MS": (-(2**63), 2**63 - 1),
    "TIMESTAMP_NS": (-(2**63), 2**63 - 1),
    "TIMESTAMP_TZ": (-(2**63), 2**63 - 1),
}
# The decimal parameter type `DECIMAL(p, s)`; its value is decimal text.
DECIMAL_PARAMETER = re.compile(r"DECIMAL\(([1-9]|[12][0-9]|3[0-8]), ([0-9]|[1-3][0-9])\)")
# The LogicalTypeID code of DECIMAL; its columns also record the Arrow schema's precision and scale.
DECIMAL_TYPE_ID = 41
UINT128_TYPE_ID = 43
# An `unsupported` entry whose native oracle crashes the process, or reports an internal error
# (a message native's own text marks as unreachable), names that failure: Ladybug4j then fails
# with the entry's stable feature instead of reproducing the defect.
CRASH = "crash"
NATIVE_FAILURES = {
    CRASH: CRASH,
    "internal-error": "runtime-error",
    "assertion": PLAIN_ERROR,
    "binder-error": "binder-error",
    # Native binds and answers the query, with a result that is a native defect.
    "defect": "bound",
    # Native rejects the query with a binder error whose message is a defect (it names the wrong
    # function); Ladybug4j rejects it with a corrected message, which unit tests pin.
    "error-message": "binder-error",
    # Native folds a constant to a wrapped value; Ladybug4j rejects it with an overflow error
    # (unsigned negation, change 135.17 D10), which unit tests pin.
    "wraps": "bound",
    # Native folding fails with an overflow error although the exact result is representable;
    # Ladybug4j binds it (change 135.17 D11), and unit tests pin the value.
    "overflow-error": "overflow-error",
}
# The message prefix of a failed native assertion (UNREACHABLE_CODE, DASSERT).
ASSERTION_PREFIX = "Assertion failed in file "
UNSUPPORTED_FEATURES = {
    "LBJ-binder-unsupported-expressions",
    "LBJ-binder-unsupported-casts",
    "LBJ-binder-unsupported-types",
    "LBJ-binder-unsupported-patterns",
    "LBJ-function-unsupported-builtin",
    "LBJ-function-table-functions",
}
# Coverage the corpus must keep (task 1.3); prefixes of entry ids.
REQUIRED_ID_PREFIXES = [
    "benchmark-q",
    "cmp-int64-",
    "cmp-string-",
    "cmp-date-",
    "cmp-bool-",
    "cmp-node-internal-id",
    "cmp-mismatch-",
    "cmp-null-",
    "and-",
    "is-not-null-",
    "contains-",
    "contains-mismatch-",
    "date-valid-",
    "date-invalid-",
    "count-",
    "count-star",
    "count-distinct-",
    "group-",
    "nested-aggregate",
    "aggregate-in-where",
    "order-",
    "skip-",
    "limit-",
    "label-",
    "rel-type-",
    "rel-self-loop",
    "rel-undirected",
    "variable-unknown",
    "reuse-",
    "anonymous-",
    "disconnected-",
    "property-",
    "inline-map-",
    "literal-null",
    "unicode-",
    "shared-constant",
    "function-unknown",
    "unsupported-",
    "struct-",
    "map-",
    "union-",
    "or-",
    "is-null-",
    "arith-",
    "case-",
    "param-",
    "int-width-",
    "float-",
    "exact-literal-",
    "exact-type-name-",
    "exact-common-",
    "exact-arith-",
    "exact-cast-",
    "exact-fold-",
    "exact-aggregate-",
    "exact-param-",
    "temporal-type-name-",
    "temporal-literal-",
    "temporal-common-",
    "temporal-compare-",
    "temporal-cast-",
    "temporal-aggregate-",
    "temporal-param-",
    "interval-type-",
    "interval-literal-",
    "interval-cast-",
    "interval-compare-",
    "interval-overload-",
    "interval-aggregate-",
    "interval-param-",
]

# Task 1.1: the v0.22.1 source lines the binder port relies on, as (fact, path, text[, occurrence]);
# the 1-based occurrence picks among repeated lines. `generate` re-reads each line with
# `git show v0.22.1:<path>` from the ladybug/ checkout; `--check` only verifies the manifest.
NATIVE_FACTS = [
    ("unique expression names", "src/binder/binder.cpp",
     'return "_" + std::to_string(lastExpressionId++) + "_" + name;'),
    ("boolean simplification before folding", "src/binder/expression_binder.cpp",
     "expression = simplifyExpression(expression);"),
    ("constant folding condition", "src/binder/expression_binder.cpp",
     "if (ConstantExpressionVisitor::needFold(*expression)) {"),
    ("folded literal keeps the original rendering as alias", "src/binder/expression_binder.cpp",
     "result->setAlias(expression->toString());"),
    ("forceCast allocates a type-name literal", "src/binder/expression_binder.cpp",
     "expression_vector{expression, createLiteralExpression(Value(targetType.toString()))};"),
    ("string literal cast to DATE folds", "src/binder/expression_binder.cpp",
     "expression->dataType == LogicalType::STRING() && LogicalTypeUtils::isDate(targetType)) {"),
    ("implicit cast message", "src/binder/expression_binder.cpp",
     '"Expression {} has data type {} but expected {}. Implicit cast is not supported.",'),
    ("scope insert never overwrites", "src/binder/binder_scope.cpp",
     "nameToExprIdx.insert({varName, expressions.size()});"),
    ("node label literal consumes an expression id", "src/binder/bind/bind_graph_pattern.cpp",
     "queryNode->setLabelExpression(function::LabelFunction::rewriteFunc(input));"),
    ("rel label literal consumes an expression id", "src/binder/bind/bind_graph_pattern.cpp",
     "queryRel->setLabelExpression(function::LabelFunction::rewriteFunc(input));"),
    ("undirected rel direction variable", "src/binder/bind/bind_graph_pattern.cpp",
     "queryRel->getUniqueName() + InternalKeyword::DIRECTION));"),
    ("left arrow makes the right node the source", "src/binder/bind/bind_graph_pattern.cpp",
     "srcNode = rightNode;"),
    ("reused relationship variable", "src/binder/bind/bind_graph_pattern.cpp",
     '" to relationship with same name is not supported.");'),
    ("label reuse replaces entries of an unlabelled node", "src/binder/bind/bind_graph_pattern.cpp",
     "queryNode->setEntries(otherNodeEntries.first);"),
    ("node inline map values are force cast", "src/binder/bind/bind_graph_pattern.cpp",
     "boundRhs = expressionBinder.forceCast(boundRhs, boundLhs->dataType);"),
    ("rel inline map values are implicitly cast, then stored", "src/binder/bind/bind_graph_pattern.cpp",
     "queryRel->addPropertyDataExpr(propertyName, std::move(boundRhs));"),
    ("table entries sorted by table ID", "src/binder/bind/bind_graph_pattern.cpp",
     "return a->getTableID() < b->getTableID();"),
    ("unknown table message (node labels; repeated for rel types)",
     "src/binder/bind/bind_graph_pattern.cpp",
     'throw BinderException(std::format("Table {} does not exist.", name));', 1),
    ("node label kind message", "src/binder/bind/bind_graph_pattern.cpp",
     'std::format("Cannot bind {} as a node pattern label.", entry->getName()));'),
    ("rel label kind message", "src/binder/bind/bind_graph_pattern.cpp",
     '"Cannot bind {} as a relationship pattern label.", entry->getName()));'),
    ("self-loop rewrite", "src/binder/bind/read/bind_match.cpp",
     "auto newDst = createQueryNode(dst->getVariableName(), dst->getEntries());"),
    ("self-loop predicates conjoined first", "src/binder/bind/read/bind_match.cpp",
     "where = expressionBinder.combineBooleanExpressions(ExpressionType::AND, predicate, where);"),
    ("inline maps conjoined with WHERE after the self-loop predicates",
     "src/binder/bind/read/bind_match.cpp",
     "where = expressionBinder.combineBooleanExpressions(ExpressionType::AND, predicate,", 2),
    ("query graph merge order", "src/binder/query/query_graph.cpp",
     "queryGraphToAdd.merge(queryGraph);"),
    ("implicit grouping keys extended by internal IDs", "src/binder/bind/bind_projection_clause.cpp",
     "augmentedGroupByExpressions.push_back(node.getInternalID());"),
    ("ORDER BY scope reset after aggregation or DISTINCT", "src/binder/bind/bind_projection_clause.cpp",
     "if (boundProjectionBody.hasAggregateExpressions() || boundProjectionBody.isDistinct()) {"),
    ("ORDER BY after aggregation or DISTINCT also sees an aliased item by its text",
     "src/binder/bind/bind_projection_clause.cpp",
     "addOrderByNamesToScope(projectionList);"),
    ("nested aggregation message", "src/binder/bind/bind_projection_clause.cpp",
     'std::format("Expression {} contains nested aggregation.", expr.toString()));'),
    ("SKIP/LIMIT must be literal", "src/binder/bind/bind_projection_clause.cpp",
     '"The number of rows to skip/limit must be a parameter/literal expression.");'),
    ("parameter without a value", "src/main/client_context.cpp",
     'throw Exception("Parameter " + key + " not found.");'),
    ("untyped null parameter SKIP/LIMIT", "src/common/exception/message.cpp",
     'return std::format("Cannot evaluate {} as a valid {} number.", exprName, skipOrLimit);'),
    ("parameters inside a parsed lambda body cannot be copied",
     "src/include/parser/expression/parsed_parameter_expression.h",
     "inline std::unique_ptr<ParsedExpression> copy() const override { UNREACHABLE_CODE; }"),
    ("SKIP/LIMIT value check at mapping", "src/binder/expression/expression_util.cpp",
     'auto errorMsg = "The number of rows to skip/limit must be a non-negative integer.";'),
    ("comparison type mismatch message", "src/binder/bind_expression/bind_comparison_expression.cpp",
     'throw BinderException(std::format("Type Mismatch: Cannot compare types {} and {}",'),
    ("node comparison rewritten to internal IDs", "src/binder/bind_expression/bind_comparison_expression.cpp",
     "newChildren.push_back(child->constCast<NodeOrRelExpression>().getInternalID());"),
    ("zero-argument aggregate gets a counter prefix", "src/binder/bind_expression/bind_function_expression.cpp",
     "uniqueExpressionName = binder->getUniqueExpressionName(uniqueExpressionName);", 1),
    ("COUNT of a single-table primary key counts the internal ID",
     "src/binder/bind_expression/bind_function_expression.cpp",
     "if (auto internalID = rewritePrimaryKeyToInternalID(*child, binder->scope, context)) {"),
    ("rewritten primary-key COUNT keeps the property text as alias",
     "src/binder/bind_expression/bind_function_expression.cpp",
     "internalID->setAlias(property.toString());"),
    ("missing property message", "src/binder/bind_expression/bind_property_expression.cpp",
     '"Cannot find property " + propertyName + " for " + child.toString() + ".");'),
    ("unknown variable message", "src/common/exception/message.cpp",
     'return std::format("Variable {} is not in scope.", varName);'),
    ("unknown function message", "src/catalog/catalog.cpp",
     'std::string message = std::format("function {} does not exist.", entryName);'),
    ("function mismatch message", "src/function/built_in_function_utils.cpp",
     'std::string result = std::format("Function {} did not receive correct arguments:\\n", name);'),
    ("COUNT node/rel argument rewrite", "src/function/aggregate/count.cpp",
     "return arg->constCast<NodeExpression>().getInternalID();"),
    ("date parsing", "src/common/types/date_t.cpp",
     'throw ConversionException("Error occurred during parsing date. Given: \\"" +'),
    ("DATE alias of TO_DATE", "src/include/function/cast/vector_cast_functions.h",
     "using alias = CastToDateFunction;"),
]


def read_corpus() -> list[dict]:
    return read_restricted_yaml(CORPUS, FIELDS)


def span_offset(query: str, text: str, occurrence: int) -> int:
    """The code-point offset of the requested occurrence of `text` in `query`, or -1."""
    position = -1
    for _ in range(occurrence + 1):
        position = query.find(text, position + 1)
        if position < 0:
            return -1
    return len(query[:position])


def resolve(entry: dict) -> dict:
    """Validate one corpus entry and return its expectation skeleton with the exact query."""
    ident = entry.get("id")
    intent = entry.get("intent")
    if not ident or intent not in INTENTS:
        raise SystemExit(f"corpus entry {entry}: needs an id and an intent in {sorted(INTENTS)}")
    if ("query" in entry) == ("query-file" in entry):
        raise SystemExit(f"{ident}: needs exactly one of query or query-file")
    query = entry["query"] if "query" in entry else (REPO / entry["query-file"]).read_text()
    if "\x00" in query:
        raise SystemExit(f"{ident}: NUL bytes cannot pass through the C API")
    if (intent == "unsupported") != ("feature" in entry):
        raise SystemExit(f"{ident}: feature is required exactly for unsupported entries")
    if "feature" in entry and entry["feature"] not in UNSUPPORTED_FEATURES:
        raise SystemExit(f"{ident}: unknown unsupported feature {entry['feature']}")
    if "native-failure" in entry and (
        intent not in {"unsupported", BEYOND_NATIVE}
        or entry["native-failure"] not in NATIVE_FAILURES
    ):
        raise SystemExit(
            f"{ident}: native-failure needs intent unsupported or {BEYOND_NATIVE} and one of "
            f"{sorted(NATIVE_FAILURES)}"
        )
    if (intent == BEYOND_NATIVE) != ("native-failure" in entry and intent != "unsupported"):
        raise SystemExit(f"{ident}: a {BEYOND_NATIVE} entry needs a native-failure")
    is_error = intent not in {"bound", "unsupported", BEYOND_NATIVE}
    if is_error != ("span" in entry):
        raise SystemExit(f"{ident}: span is required exactly for error entries")
    result = {"id": ident, "intent": intent, "query": query}
    if "schema" in entry:
        if entry["schema"] not in SCHEMAS or entry["schema"] == DEFAULT_SCHEMA:
            raise SystemExit(f"{ident}: schema must be one of {sorted(set(SCHEMAS) - {DEFAULT_SCHEMA})}")
        result["schema"] = entry["schema"]
    if "parameters" in entry:
        result["parameters"] = check_parameters(ident, entry["parameters"])
    if "query-file" in entry:
        result["queryFile"] = entry["query-file"]
    if "feature" in entry:
        result["feature"] = entry["feature"]
    if "native-failure" in entry:
        result["nativeFailure"] = entry["native-failure"]
    if is_error:
        occurrence = int(entry.get("span-occurrence", "0"))
        offset = span_offset(query, entry["span"], occurrence)
        if offset < 0:
            raise SystemExit(f"{ident}: span occurrence {occurrence} not found in the query")
        if "span-occurrence" not in entry and query.count(entry["span"]) != 1:
            raise SystemExit(f"{ident}: ambiguous span text needs span-occurrence")
        result["span"] = {"text": entry["span"], "startOffset": offset}
    elif "span-occurrence" in entry:
        raise SystemExit(f"{ident}: span-occurrence without span")
    return result


def list_elements_valid(elements: list) -> bool:
    for element in elements:
        if isinstance(element, list):
            if not list_elements_valid(element):
                return False
        elif element is not None and type(element) not in (bool, int, float, str):
            return False
        elif type(element) is int and not -(2**63) <= element < 2**63:
            return False
    return True


def check_parameters(ident: str, parameters) -> dict:
    if not isinstance(parameters, dict):
        raise SystemExit(f"{ident}: parameters must be a JSON object")
    for name, typed in parameters.items():
        if not name or not isinstance(typed, dict) or len(typed) != 1:
            raise SystemExit(f"{ident}: parameter {name!r} needs exactly one {{type: value}}")
        ((type_name, value),) = typed.items()
        expected = str if DECIMAL_PARAMETER.fullmatch(type_name) else PARAMETER_TYPES.get(type_name)
        if expected is None or type(value) is not expected:
            raise SystemExit(f"{ident}: parameter {name!r} has no valid {type_name} value")
        if type_name == "LIST" and not list_elements_valid(value):
            raise SystemExit(f"{ident}: parameter {name!r} is not a list of null, bool, int,"
                             " float, str and lists")
        if type_name == "INTERVAL" and not (
            len(value) == 3
            and all(type(field) is int for field in value)
            and all(-(2**31) <= field < 2**31 for field in value[:2])
            and -(2**63) <= value[2] < 2**63
        ):
            raise SystemExit(f"{ident}: parameter {name!r} is not [months, days, micros]")
        low, high = PARAMETER_RANGES.get(type_name, (None, None))
        if low is not None and not low <= value <= high:
            raise SystemExit(f"{ident}: parameter {name!r} is outside the {type_name} range")
    return parameters


def wanted_outcome(entry: dict) -> str:
    """The oracle outcome an entry's intent requires."""
    if entry["intent"] not in {"unsupported", BEYOND_NATIVE}:
        return entry["intent"]
    return NATIVE_FAILURES.get(entry.get("nativeFailure"), "bound")


def agrees(entry: dict, oracle: dict) -> bool:
    """Whether the oracle record shows the outcome the entry's intent requires."""
    if oracle["outcome"] != wanted_outcome(entry):
        return False
    if entry.get("nativeFailure") == "assertion":
        return oracle["message"].startswith(ASSERTION_PREFIX)
    return True


def classify(answer: dict) -> dict:
    if "crash" in answer:
        return {
            "outcome": CRASH,
            "signal": answer["crash"],
            "phase": None,
            "message": None,
            "columns": None,
            "rows": None,
        }
    message = answer["message"]
    if message is None:
        return {
            "outcome": "bound",
            "phase": None,
            "message": None,
            "columns": answer["columns"],
            "rows": answer["rows"],
        }
    outcome = next(
        (outcome for prefix, outcome in PREFIXES.items() if message.startswith(prefix)), PLAIN_ERROR
    )
    return {"outcome": outcome, "phase": answer["phase"], "message": message, "columns": None, "rows": None}


# Oracle access


def worker(library_path: str) -> None:
    """Prepare and execute one query on its empty schema; print the outcome as JSON."""
    import ctypes

    from lbug_capi import (
        FlatTuple,
        arrow_formats,
        bind_parameters,
        LogicalType,
        PreparedStatement,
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
    for ddl in request["schema"]:
        result = QueryResult()
        lib.lbug_connection_query(ctypes.byref(connection), ddl.encode(), ctypes.byref(result))
        ok = lib.lbug_query_result_is_success(ctypes.byref(result))
        lib.lbug_query_result_destroy(ctypes.byref(result))
        if not ok:
            raise SystemExit(f"schema statement failed: {ddl}")
    answer = {"version": version(lib), "phase": None, "message": None, "columns": None, "rows": None}
    statement = PreparedStatement()
    lib.lbug_connection_prepare(
        ctypes.byref(connection), request["query"].encode(), ctypes.byref(statement)
    )
    if not lib.lbug_prepared_statement_is_success(ctypes.byref(statement)):
        answer["phase"] = "prepare"
        answer["message"] = string_result(
            lib, lib.lbug_prepared_statement_get_error_message(ctypes.byref(statement))
        )
    else:
        bind_parameters(lib, statement, request["parameters"])
        result = QueryResult()
        lib.lbug_connection_execute(
            ctypes.byref(connection), ctypes.byref(statement), ctypes.byref(result)
        )
        if lib.lbug_query_result_is_success(ctypes.byref(result)):
            columns = []
            for index in range(lib.lbug_query_result_get_num_columns(ctypes.byref(result))):
                name = ctypes.c_void_p()
                lib.lbug_query_result_get_column_name(
                    ctypes.byref(result), ctypes.c_uint64(index), ctypes.byref(name)
                )
                data_type = LogicalType()
                lib.lbug_query_result_get_column_data_type(
                    ctypes.byref(result), ctypes.c_uint64(index), ctypes.byref(data_type)
                )
                type_id = lib.lbug_data_type_get_id(ctypes.byref(data_type))
                lib.lbug_data_type_destroy(ctypes.byref(data_type))
                columns.append({"name": string_result(lib, name.value), "typeId": type_id})
            if any(column["typeId"] == DECIMAL_TYPE_ID for column in columns):
                # Native's Arrow schema fails for a UINT128 column, so an entry returns decimal
                # and UINT128 columns in separate entries.
                if any(column["typeId"] == UINT128_TYPE_ID for column in columns):
                    raise SystemExit("an entry may not return both DECIMAL and UINT128 columns")
                for column, arrow in zip(columns, arrow_formats(lib, result)):
                    if column["typeId"] == DECIMAL_TYPE_ID:
                        precision, scale = arrow.removeprefix("d:").split(",")
                        column["type"] = f"DECIMAL({precision}, {scale})"
            answer["columns"] = columns
            rows = []
            while len(rows) < MAX_ROWS and lib.lbug_query_result_has_next(ctypes.byref(result)):
                row = FlatTuple()
                lib.lbug_query_result_get_next(ctypes.byref(result), ctypes.byref(row))
                values = []
                for index in range(len(columns)):
                    value = Value()
                    lib.lbug_flat_tuple_get_value(
                        ctypes.byref(row), ctypes.c_uint64(index), ctypes.byref(value)
                    )
                    if lib.lbug_value_is_null(ctypes.byref(value)):
                        values.append(None)
                    else:
                        values.append(string_result(lib, lib.lbug_value_to_string(ctypes.byref(value))))
                    lib.lbug_value_destroy(ctypes.byref(value))
                lib.lbug_flat_tuple_destroy(ctypes.byref(row))
                rows.append(values)
            answer["rows"] = rows
        else:
            answer["phase"] = "execute"
            answer["message"] = string_result(
                lib, lib.lbug_query_result_get_error_message(ctypes.byref(result))
            )
        lib.lbug_query_result_destroy(ctypes.byref(result))
    lib.lbug_prepared_statement_destroy(ctypes.byref(statement))
    close(lib, database, connection)
    print(json.dumps(answer))


def run_oracle(library: Path, query: str, parameters: dict, schema: str) -> dict:
    request = {"query": query, "parameters": parameters, "schema": SCHEMAS[schema]()}
    with tempfile.TemporaryDirectory() as scratch:
        result = subprocess.run(
            [sys.executable, "-I", str(Path(__file__).resolve()), "--worker", str(library)],
            input=json.dumps(request),
            text=True,
            capture_output=True,
            cwd=scratch,
            timeout=60,
        )
    if result.returncode < 0:
        # The worker process was killed by a signal inside native code.
        return {"crash": -result.returncode}
    if result.returncode:
        raise SystemExit(f"oracle worker failed ({result.returncode}): {result.stderr}")
    answer = json.loads(result.stdout)
    if answer["version"] != ORACLE["reportedVersion"]:
        raise SystemExit(f"wrong oracle version {answer['version']!r}")
    return answer


# Generation and checking


def native_facts() -> list[dict]:
    """Locate every cited source line at the pinned tag (needs the ladybug/ checkout)."""
    facts = []
    sources: dict[str, list[str]] = {}
    for fact, path, text, *occurrence in NATIVE_FACTS:
        if path not in sources:
            shown = subprocess.run(
                ["git", "-C", str(REPO / "ladybug"), "show", f"{NATIVE_TARGET['tag']}:{path}"],
                capture_output=True,
                text=True,
                timeout=60,
            )
            if shown.returncode:
                raise SystemExit(f"git show {NATIVE_TARGET['tag']}:{path} failed: {shown.stderr}")
            sources[path] = shown.stdout.splitlines()
        lines = [n for n, line in enumerate(sources[path], 1) if text in line]
        wanted = occurrence[0] if occurrence else 1
        if len(lines) < wanted or (not occurrence and len(lines) != 1):
            raise SystemExit(f"native fact {fact!r}: {len(lines)} matching lines in {path}")
        facts.append({"fact": fact, "path": path, "line": lines[wanted - 1], "text": text})
    return facts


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
        if not oracle or not agrees(entry, oracle):
            raise SystemExit(f"{entry['id']}: oracle outcome disagrees with intent {entry['intent']}")
        if (oracle["columns"] is None) != (oracle["outcome"] != "bound"):
            raise SystemExit(f"{entry['id']}: exactly the bound entries record columns")
        if oracle["rows"] is not None and len(oracle["rows"]) > MAX_ROWS:
            raise SystemExit(f"{entry['id']}: more than {MAX_ROWS} recorded rows")
        answer = (
            {"crash": oracle.get("signal")}
            if oracle["outcome"] == CRASH
            else {
                "message": oracle["message"],
                "phase": oracle["phase"],
                "columns": oracle["columns"],
                "rows": oracle["rows"],
            }
        )
        recomputed = classify(answer)
        if oracle != recomputed or (oracle["message"] is not None) != (oracle["phase"] is not None):
            raise SystemExit(f"{entry['id']}: oracle record is inconsistent with its message")
    for prefix in REQUIRED_ID_PREFIXES:
        if not any(ident.startswith(prefix) for ident in ids):
            raise SystemExit(f"corpus lacks required coverage {prefix}*")
    features = {entry.get("feature") for entry in corpus} - {None}
    if features != UNSUPPORTED_FEATURES:
        raise SystemExit(f"corpus lacks unsupported features {sorted(UNSUPPORTED_FEATURES - features)}")
    benchmark = sorted(ident for ident in ids if ident.startswith("benchmark-q"))
    if benchmark != [f"benchmark-q{n:02d}" for n in range(1, 31)]:
        raise SystemExit("corpus must hold exactly the 30 benchmark queries")


def generate() -> None:
    library = oracle_library()
    corpus = read_corpus()
    facts = native_facts()
    entries = []
    for entry in corpus:
        skeleton = resolve(entry)
        skeleton["oracle"] = classify(
            run_oracle(
                library,
                skeleton["query"],
                skeleton.get("parameters", {}),
                skeleton.get("schema", DEFAULT_SCHEMA),
            )
        )
        if not agrees(skeleton, skeleton["oracle"]):
            raise SystemExit(
                f"{skeleton['id']}: oracle says {skeleton['oracle']} but intent is "
                f"{skeleton['intent']}; fix the corpus entry"
            )
        entries.append(skeleton)
    check_entries(corpus, entries)
    EXPECTED.write_text(json.dumps(expectations_document(entries), indent=2, ensure_ascii=False) + "\n")
    MANIFEST.write_text(json.dumps(manifest(facts), indent=2) + "\n")
    print(f"wrote {EXPECTED.relative_to(REPO)} ({len(entries)} entries)")


def rewrite_skeletons(capture_new: bool = False) -> None:
    """Rewrites expected.json and the manifest from corpus.yaml over the recorded oracle records,
    without the native library: for a change to an entry's intent, native-failure or note (an
    entry moved to beyond-native), never to its query, parameters or schema, which need a new
    capture. With `capture_new`, an entry with no recorded oracle (a new id) runs the oracle; the
    recorded entries are kept as they are."""
    recorded = json.loads(MANIFEST.read_text())
    previous = {entry["id"]: entry for entry in json.loads(EXPECTED.read_text())["entries"]}
    library = oracle_library() if capture_new else None
    entries = []
    for entry in read_corpus():
        skeleton = resolve(entry)
        old = previous.get(skeleton["id"])
        if old is None:
            if library is None:
                raise SystemExit(f"{skeleton['id']}: no recorded oracle; use --capture-new")
            skeleton["oracle"] = classify(
                run_oracle(
                    library,
                    skeleton["query"],
                    skeleton.get("parameters", {}),
                    skeleton.get("schema", DEFAULT_SCHEMA),
                )
            )
            if not agrees(skeleton, skeleton["oracle"]):
                raise SystemExit(
                    f"{skeleton['id']}: oracle says {skeleton['oracle']} but intent is "
                    f"{skeleton['intent']}; fix the corpus entry"
                )
            entries.append(skeleton)
            continue
        for key in ("query", "parameters", "schema", "queryFile"):
            if skeleton.get(key) != old.get(key):
                raise SystemExit(f"{skeleton['id']}: {key} changed; rerun the generator")
        skeleton["oracle"] = old["oracle"]
        if not agrees(skeleton, skeleton["oracle"]):
            raise SystemExit(
                f"{skeleton['id']}: recorded oracle {skeleton['oracle']} disagrees with intent "
                f"{skeleton['intent']}"
            )
        entries.append(skeleton)
    check_entries(read_corpus(), entries)
    EXPECTED.write_text(json.dumps(expectations_document(entries), indent=2, ensure_ascii=False) + "\n")
    MANIFEST.write_text(json.dumps(manifest(recorded["nativeFacts"]), indent=2) + "\n")
    print(f"rewrote {EXPECTED.relative_to(REPO)} ({len(entries)} entries) from the recorded oracle")


def manifest(facts: list[dict]) -> dict:
    return {
        "schema": SCHEMA,
        "checker": "python3 tools/generate-binder-fixtures.py --check",
        "generator": "python3 tools/generate-binder-fixtures.py",
        "nativeTarget": NATIVE_TARGET,
        "oracle": ORACLE,
        "oracleChoice": (
            "liblbug C API instead of lbug_cli: the v0.22.1 shell rewrites query text before "
            "Connection::query, and only the C API reports column LogicalTypeID codes"
        ),
        "catalogFixture": (
            "Java tests bind against fixtures/native-v49/catalog/bench-schema-only-db, built "
            "from the same schema input, entries with schema int-widths against "
            "fixtures/native-v49/catalog/int-widths-schema-only-db, built from intWidthsSchema, "
            "entries with schema float-types against "
            "fixtures/native-v49/catalog/float-types-schema-only-db, built from floatTypesSchema, "
            "entries with schema exact-types against "
            "fixtures/native-v49/catalog/exact-types-schema-only-db, built from exactTypesSchema, "
            "and entries with schema temporal-types against "
            "fixtures/native-v49/catalog/temporal-types-schema-only-db, built from "
            "temporalTypesSchema"
        ),
        "files": {
            path.name: {"sha256": sha(path), "size": path.stat().st_size}
            for path in (CORPUS, EXPECTED)
        },
        "schemaInput": {
            "path": str(SCHEMA_FILE.relative_to(REPO)),
            "sha256": sha(SCHEMA_FILE),
        },
        "intWidthsSchema": list(INT_WIDTHS_SCHEMA),
        "floatTypesSchema": list(FLOAT_TYPES_SCHEMA),
        "exactTypesSchema": list(EXACT_TYPES_SCHEMA),
        "temporalTypesSchema": list(TEMPORAL_TYPES_SCHEMA),
        "intervalTypesSchema": list(INTERVAL_TYPES_SCHEMA),
        "nativeFacts": facts,
    }


def check() -> None:
    recorded = json.loads(MANIFEST.read_text())
    if recorded != manifest(recorded.get("nativeFacts", [])):
        raise SystemExit("FAIL: binder fixture manifest is stale or the fixtures were hand-edited")
    cited = [(fact["fact"], fact["path"], fact["text"]) for fact in recorded["nativeFacts"]]
    if cited != [tuple(fact[:3]) for fact in NATIVE_FACTS]:
        raise SystemExit("FAIL: manifest nativeFacts do not match the generator's cited facts")
    document = json.loads(EXPECTED.read_text())
    if {key: value for key, value in document.items() if key != "entries"} != {
        key: value for key, value in expectations_document([]).items() if key != "entries"
    }:
        raise SystemExit("FAIL: expected.json header does not match the pinned oracle")
    check_entries(read_corpus(), document["entries"])
    print(f"binder fixtures OK ({len(document['entries'])} entries)")


if __name__ == "__main__":
    if sys.argv[1:2] == ["--worker"]:
        worker(sys.argv[2])
    elif sys.argv[1:] == ["--check"]:
        check()
    elif sys.argv[1:] == ["--rewrite-skeletons"]:
        rewrite_skeletons()
    elif sys.argv[1:] == ["--capture-new"]:
        rewrite_skeletons(capture_new=True)
    elif not sys.argv[1:]:
        generate()
    else:
        raise SystemExit(__doc__)
