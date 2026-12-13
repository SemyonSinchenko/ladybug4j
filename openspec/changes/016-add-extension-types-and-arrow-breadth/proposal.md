# Proposal

Depends on: 010-add-public-api-and-jpms-modules, 014-add-function-spi.

Status: draft stub from the 2026-12-11 reset; scope to be designed.

## Why

Maintainer decision 4 approves an open EXTENSION logical type over closed physical types, and
decision 3 asks for Arrow and Parquet type breadth. Today:

- `Types.java` holds one closed logical-type row per native `LogicalTypeID` (human-owned, hash
  pinned by `ContractSurfaceTest`); `ValueVector` switches over a finite `VectorLayout` (change 05
  D5); no `default` is allowed over closed enums; `PerTypeDispatchSitesTest` pins dispatch sites.
- Precedents for Arrow extension metadata exist: graph values carry `ladybug4j.graph_value` field
  metadata (change 113), JSON exports as `arrow.json` and UUID as `arrow.uuid` (change 158).
- Missing Arrow types: Float16, fixed-size binary, large lists (list offsets are int32, change 109),
  dictionary arrays (required by `main/arrow-export`, never emitted), Decimal256.
- Native-parity export choices: decimals with precision up to 18 are widened to decimal128 by a
  counted copy (change 123 P3) instead of exporting decimal32/64 zero-copy; UINT128 has no export,
  so `SUM` over unsigned binds but cannot be returned (123 P6; decimal256(39,0) is the alternative).
  STRING exports as `large_utf8` (change 35); `Utf8View` export was never weighed.
- Nested ORDER BY keys and nested MIN/MAX are rejected because native rejects them (changes 108,
  112), although nested comparison exists. Nested NaN group keys keep native grouping, unlike the
  flat single-NaN rule (135.17).

## What Changes

- An EXTENSION logical type: a registered descriptor over a closed physical type, with name,
  parameters, Arrow extension metadata, comparison and cast hooks as function-SPI definitions. The
  `Types.java` edit is the maintainer's; exhaustive switches over physical types stay, and logical
  dispatch gets one sanctioned route to the extension registry.
- Arrow breadth on import and export: Float16, fixed-size binary, large lists, dictionary arrays,
  Decimal256 (UINT128 export), zero-copy decimal32/64; the string export form decided by measurement.
- Nested ORDER BY keys and nested MIN/MAX; nested NaN keys follow the flat rule.
- JSON as the first built-in extension type, if the design confirms it fits.
- Re-check the `Types` support rows that under-claim nested and DECIMAL decoding (35.1 open
  question; the contract edit is the maintainer's).
- Python parameters beyond `int` -> INT64 and `float` -> DOUBLE (121 P7, 122 P7).
- Plain struct-comparison name rules and quantifiers without their variable, replacing narrowings
  shaped by native quirks (112 I16, 114 P2).

## Non-goals

- Spatial types (025); new physical types.

## Capabilities

### Modified Capabilities
- `common/type-system`: EXTENSION logical type, new Arrow-backed types.
- `common/vector-layout`: large lists, dictionary and fixed-size binary forms.
- `main/arrow-export`: extension metadata, new mappings, zero-copy decimals.
- `architecture/code-rules`: the exhaustiveness rule with a sanctioned extension route.
- `processor/order-by`, `processor/hash-aggregate`, `processor/hash-table`: nested keys.
- `function/nested`, `python/embedding`: new types through the bridge.

## Impact

`common` (contract, vectors), `function`, `expression`, `processor`, `main` (export), `python`.
