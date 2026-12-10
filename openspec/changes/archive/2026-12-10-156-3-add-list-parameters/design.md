# Design

## Context

Change 120 added query parameters of scalar types only, and change 153 (design D2) left list
parameters as a missing dependency. A list cannot cross today: `QueryParameters` has no list
setter, `ParameterValues.typeOf` rejects lists, `ExecutionParameters.of` accepts no list, and the
Python package rejects `list` with `LBJ-main-client-parameter-types`. `BoundValue` has only the
LABEL rewrite's `StringListValue`, and the literal evaluator only writes `LIST(STRING)`.

Native (`src/c_api/value.cpp`, `lbug_value_create_list`, the path native's Python package takes):
- A list's element type is joined element by element with `tryGetMaxParameterType`: `STRING` on
  either side gives `STRING`; otherwise `LogicalTypeUtils::tryGetMaxLogicalType`, which widens
  `INT64` to `DOUBLE`, joins nested lists element-wise, and fails for `BOOL` with `INT64`, a list
  with a scalar, or nested `INT64` with `STRING`. A failure reports `Runtime exception: Cannot
  convert Python object to Lbug value : <left>  is incompatible with <right>`.
- An empty list is `LIST(ANY)`; a null element adds nothing. `UNWIND $p` over `LIST(ANY)` gives
  no rows (the binder purges `ANY` to `STRING`), while `RETURN $p` fails at run time with an
  internal message.
- Converted values: an integer in a `DOUBLE` list is exact; `STRING` holds an integer's decimal
  text, a double's `std::to_string` text (`2.500000`), `True`/`False`, and a nested list's value
  text (`[1,a]`).
Captured with the native library (`.agents-memory` probes, then the binder corpus entries
`param-list-*`).

## Goals / Non-Goals

Goals: list parameters of `BOOL`, `INT64`, `DOUBLE` and `STRING` leaves at any depth, with null
elements, typed as native types them, through the Java API, the session facade and Python; `UNWIND
$p`, `IN $p` and list functions over them in every codegen mode.

Non-goals: lists of other leaf types (dates, timestamps, decimals, `UUID`, `BLOB`), maps, structs
and node or relationship values.

## Decisions

### D1. One compact value, typed once in Java

`function.ListConstant` holds a list parameter as primitive arrays per nesting level (validity per
level, offsets per list level, leaf `long[]`, `double[]` or UTF-8 bytes with ends), as Arrow lays a
list out, so a list of a million values is a handful of arrays, not a million objects. It is built
from a pre-order node encoding (kind, element count, integer, floating, running UTF-8 end per node)
by one typing pass that ports native's join rule above, then one layout pass that converts each
value to the final leaf type. The Java API (`QueryParameters.withList(name, List<?>)`), the session
facade and the binder corpus all go through it.

A list whose leaf type stays unknown (empty or all null) becomes a list of `STRING`, as native's
binder purges it for `UNWIND`. `RETURN $p` of an empty list therefore returns an empty list here,
where native fails with an internal error; this is defined behavior where native has none.

### D2. Primitives across the session facade

The session spec allows only primitives and strings in. `ClientSession.setListParameter` takes the
node encoding as primitive arrays (`byte[]` kinds, `int[]` counts, `long[]`, `double[]`, `byte[]`
UTF-8, `int[]` ends), and the Python package flattens a `list` or `tuple` into them. The typing rule
lives once, in Java.

### D3. Binding and execution

`BoundValue.ListValue` wraps the constant; its type is the parameter's type, so a changed element
type changes the parameter signature and the statement binds again. The mapper passes the constant
as the parameter's execution value, and the literal evaluator writes it into the one-row literal
vector level by level, strings with one reservation and one commit.

## Risks / Trade-offs

- A double converted to `STRING` uses `BigDecimal` with ties to even on the exact binary value, as
  `printf("%f")` rounds; `nan` and `inf` are written as C writes them.
- The test reader of nested values (`NestedTestValues.read`) decodes 8-byte values as `INT64`, so
  the tests check `DOUBLE` lists through element comparisons.

## Gate record

`checkFormat` passed on AWS host B. `check` on host B passed every JVM test; it failed only
`checkDatasetManifest`, which fails at HEAD as well, and `pythonTest`, because the host's Python
environment has no pytest. Locally the Python suite passed except
`test_timestamps.py::test_arrays_and_stream_released_in_either_order[True-columns]` (849 passed, 1
failed, 1 skipped). That test fails in 3 of 4 runs with the jar built from HEAD as well: its
several-batches assertion depends on worker scheduling, and this change does not touch it.
