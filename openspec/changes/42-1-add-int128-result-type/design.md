# Design

## Context

See `proposal.md` (Why). The current state:

- `Types.LogicalTypeId.INT128` is `TypeSupport.CATALOG`, with Arrow format `DECIMAL128_38_0`
  already recorded. `VectorLayout.forPhysicalType(INT128)` returns an unsupported layout.
- Support classes gate behavior by equality with `QUERY`: `ExpressionBinder` (aggregate
  arguments, property types, `requireBenchmarkType`), `QueryBinder` (ordering, grouping, and
  `DISTINCT` keys), and `FunctionRegistry` (an overload is implemented only for `QUERY` types).
  `storage.Column` decodes only `SCAN` and `QUERY` types.
- The parser already produces `LiteralValue.Int128Value` by the native `INT64 → INT128 →
  UINT128` rule. `ExpressionBinder.bindLiteral` rejects it through `UnsupportedLiterals`.
- `RowBuffer` fixed-width columns handle widths 8, 4, 2, and 1. `ResultStreamReader.Layout` has
  `FIXED_8` … `FIXED_1`. `ArrowExport.Mapping` is a `switch` over the logical type.
  `ResultBatch` exposes `getLong`, `getDouble`, and similar accessors.

## Goals / Non-Goals

**Goals:**
- `INT128` can be produced by a literal now, and by `SUM` in change 43. It is collected,
  streamed, read through `ResultBatch`, and exported zero-copy.
- No behavior claims for `INT128` beyond returning it.

**Non-Goals:**
- Everything listed under the proposal's non-goals. In particular, no comparison or hash
  kernel, and no storage decode.

## Decisions

### D1. A `RESULT` support class rather than `QUERY`

`QUERY` would make `FunctionRegistry` mark every comparison overload over `INT128` as
implemented with `PRIMITIVE_LANES`. It would also let the binder accept `INT128` keys, which
the hash table rejects, and make `storage.Column` attempt a decode it does not have. Each of
these would be a false support claim. A separate class keeps every existing `== QUERY` gate
correct without touching it, and makes the binder's input rejection a single check.

- `TypeSupport.RESULT(SupportStatus.PARTIAL, "produced by literals and functions and returned;
  stored values are not read; no operation takes it as input")`.
- `INT128` row: `TypeSupport.RESULT`, since `"42.1"`.
- This is a human-owned contract edit. The maintainer approved it with the change-43 split,
  so this change updates `Types.java` and `contract.sha256` together. The exhaustiveness gate
  (change 30) lists every `switch` over `TypeSupport` to extend.
- *Alternative:* `QUERY` plus ad-hoc `INT128` exclusions in each gate. Rejected because the
  exclusions would scatter, and the support matrix would claim `IMPLEMENTED`.

### D2. Layout: a 16-byte fixed width

`VectorLayout.forPhysicalType(INT128)` returns `fixedWidth(16, true)`. `ValueVector` gains
`setInt128(position, low, high)`, `int128Low(position)`, and `int128High(position)` using
`NativeLayouts.LE_LONG` at `16·i` and `16·i + 8`. No `BigInteger` exists on any execution
path. `RowBuffer` and `ResultStreamReader` gain width 16 (`FIXED_16`). Arrow `decimal128` is
little-endian two's complement in 16 bytes, so export is the same buffer.

### D3. Java and Python access

`ResultBatch` gains `getInt128Low` and `getInt128High` for the hot path, plus
`getBigInteger(row, column)` for API and diagnostic callers, which is where Java `String` and
boxed values are allowed. The Python side imports `decimal128(38, 0)`. pyarrow renders it
without a decimal point in `table` and `csv` output. The `json` writer emits it as a JSON
number, as for integers, so `_json_column` adds the decimal-with-scale-0 case.

### D4. Literal binding and the input gate

`bindLiteral` maps `Int128Value` to `BoundValue.Int128Value(low, high)` with type `INT128`.
`LiteralExpressionEvaluator` accepts `INT128` and fills the vector through D2. `UINT128` and
`DOUBLE` literals keep their `UnsupportedLiterals` rejection.

The input gate is one binder method, `requireNotResultOnly(expression, use)`. It is called
where an expression becomes a function, operator, or aggregate argument, a `WHERE` predicate
input, or an ordering, grouping, or `DISTINCT` key. Most of these paths already reject
non-`QUERY` types. The method makes the `RESULT` case explicit and gives one stable message,
`LBJ-binder-unsupported-types` with `INT128 is returned only: <expression>`.

### D5. Support matrix

`UNSUPPORTED_LITERALS` scope drops `INT128`. The Arrow-export entry scope lists `INT128`.
`support-matrix.json` and `build-manifest.json` are regenerated.

## Risks / Trade-offs

- [A fifth support class adds vocabulary] → It is the smallest honest description of a
  return-only type. Change 65 moves `INT128` to `QUERY`, and `RESULT` may then have no row. If
  so, change 65 removes the class with a spec delta.
- [`getBigInteger` allocates per call] → It is an API-boundary accessor. Hot consumers use the
  word accessors. Arrow export does not call it.
