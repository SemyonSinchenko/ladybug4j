# Proposal

Depends on: 124-add-timestamp-types.

## Why

INTERVAL completes the temporal types. Date and timestamp arithmetic (`date + interval`,
`timestamp - timestamp`) is part of the type itself, not of the function library, and the
relation predicates of change 145.1 need it. Native `v0.22.1` has defects on this type that a
read path must not copy: a contradictory order, crashes on division by zero and on overflow, and
wrapped results. The rest of the temporal function set arrives in change 145.

## What Changes

- **Decode and admission:** INTERVAL moves from CATALOG to QUERY, at the top level, inside nested
  values, and as node and relationship properties. Stored values decode uncompressed only (an empty nested child is a zero-value constant segment), as
  native writes them, and never use a zone map.
- **Equality and order:** one normalized rule everywhere (1 month = 30 days, 1 day = 24 hours), a
  recorded divergence from native. Groups, DISTINCT values, and MIN/MAX results show one canonical
  spelling, also inside nested group keys. Join keys compare normalized and keep their spelling.
- **Operators:** `DATE ± INTERVAL`, `INTERVAL + DATE`, `TIMESTAMP ± INTERVAL`,
  `INTERVAL + TIMESTAMP`, `INTERVAL ± INTERVAL`, `TIMESTAMP - TIMESTAMP`, `DATE - DATE`, as native
  defines them. `INTERVAL × INT64` and `INT64 × INTERVAL` are added beyond native, and
  `INTERVAL ÷ INT64` is correct for every sign.
- **Errors instead of native crashes and wraps:** division by zero, overflow of any interval
  field, and DATE or TIMESTAMP results out of range each fail with a stable error.
- **Constants:** `interval(...)`, `duration(...)`, `CAST(<string constant> AS INTERVAL)`,
  `CAST(<constant interval> AS STRING)` and comparison with a STRING constant fold at bind time,
  with native's parser, formatter and errors.
- **Parameters:** Java, client session and Python setters for INTERVAL.
- **Arrow export:** `month_day_nano` (`tin`), at the top level and for nested leaves, through a
  counted conversion. A value whose time part does not fit in nanoseconds fails the export with a
  deterministic error. Every other type stays zero-copy.
- **Contract:** the only edit is the INTERVAL row's support level to `QUERY` with since `144`, and
  the regenerated `contract.sha256`, approved by the maintainer. The contract keeps native's `tDu`
  as the record of native's format.
- **Tests:** native captures and fixtures first; unit, differential, allocation, and Python bridge
  stress tests.

## Non-goals

Run-time string casts to and from INTERVAL and `DATE ± INT64` (change 145); other temporal
functions (change 145); fractional interval factors, `%`, `SUM`, `AVG` and unary negation of
INTERVAL, which stay unbound as in native; explicit Vector API kernels; a fused `CASE` with an
INTERVAL result, which stays a visible fallback.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`: INTERVAL row and admission.
- `common/vector-memory`: the 16-byte interval value.
- `catalog/native-metadata-read`: INTERVAL as a decoded metadata type.
- `storage/native-node-scan`: INTERVAL column decode.
- `storage/native-csr-scan`: INTERVAL relationship properties.
- `binder/query-binding`: literals, casts, overloads, parameters, corpus entries.
- `expression/scalar-engine`: comparisons, arithmetic, errors, hashing, key equality.
- `codegen/kernel-emitter`: interval definitions over two words.
- `codegen/query-specific-simd`: interval values in generated stages.
- `processor/hash-table`: normalized keys and canonical group spelling.
- `processor/hash-aggregate`: grouping, DISTINCT, MIN and MAX.
- `processor/order-by`: normalized order.
- `optimizer/graph-aware`: no zone-map hint and no range estimate.
- `main/arrow-export`: `tin` mapping and counted conversion.
- `main/client-session`: interval parameters.
- `python/embedding`: interval values and parameters.
- `python/cli`: interval text.

## Impact

`common`, `storage`, `binder`, `function`, `expression`, `codegen`, `processor`, `planner`,
`optimizer`, `main`, `benchmark`, `python`, `tools`, and `fixtures/native-v49`. `AGENTS.md` gets
one approved wording change for the export copy.

Support-matrix delta: `INTERVAL` moves from `CATALOG` to `QUERY` (`IMPLEMENTED`, since `144`) and
gains an A0 export entry as `month_day_nano` with a counted conversion. The operator, cast, key,
aggregate and parameter scope texts name INTERVAL.
