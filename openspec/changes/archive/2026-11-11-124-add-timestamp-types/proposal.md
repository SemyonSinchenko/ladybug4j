# Proposal

Depends on: 123-add-decimal-and-int128.

## Why

The LDBC schema has 8 TIMESTAMP columns, and most real schemas have some. Today a query that touches one fails at bind time. So does any query that returns a whole node or path carrying one, e.g. `MATCH (p:Person) RETURN p`. The temporal workload of change 103 filters on `timestamp('…')` windows, which change 127's gate needs.

## What Changes

- For TIMESTAMP, TIMESTAMP_SEC, TIMESTAMP_MS, TIMESTAMP_NS and TIMESTAMP_TZ, implement each of the following:
  - native decode for every codec the type uses at `v0.22.1` (fixture-tested), in node property columns and in relationship property columns read by extend. All five are physical `INT64` and use native's `INT64` codecs;
  - binding with the native coercion rules:
    - the implicit casts DATE → TIMESTAMP and SEC/MS/NS/TZ → TIMESTAMP, and native's temporal common types for mixed comparisons;
    - `TIMESTAMP(<string literal>)` and `CAST(<string literal> AS T)` for each timestamp type, folded at bind time into a constant by native's timestamp parser, as `DATE(<string literal>)` is today;
  - comparisons and casts, through the kernel contract of change 105, so each kernel serves both the build-time interpreter and fused stages:
    - comparisons are the six comparison operators within one type. Mixed types compare in native's common type, through implicit casts;
    - explicit casts are `CAST(x AS T)` and `CAST(x, 'T')` among DATE and the five timestamp types, with native's unit conversion, rounding and overflow messages;
    - native defines no timestamp arithmetic without INTERVAL, so this change adds no arithmetic operator. All of it belongs to change 125;
  - the type's functions: `MIN`, `MAX` and `COUNT`. Native defines no `SUM` or `AVG` over timestamps;
  - query-parameter setters and mappings (change 120): Java setters for each timestamp type, the client session, and Python's `datetime.datetime` (naive as TIMESTAMP, aware as TIMESTAMP_TZ);
  - Arrow export mapping (change 35): `tsu:`, `tss:`, `tsm:`, `tsn:` and `tsu:UTC`, zero-copy;
  - native value text in the client and in Python's text output;
  - key encoding for aggregate, DISTINCT and ORDER BY (changes 43–45) through the per-type operations of change 106;
  - zone-map hints for timestamp properties compared with a timestamp constant, under the existing optimizer rule.
- Update the contract `Types` table support levels: the five timestamp rows become `QUERY`. The maintainer approves contract edits.
- Exhaustive switches (change 30) list every site to extend; none may be skipped with `default`.
- TIMESTAMP is the repository's usual example of an unsupported type in specs and tests. Those examples move to a type that stays unsupported.
- **Tests:** unit tests over in-memory sources, plus compatibility fixtures for decode and for the native-defined edge semantics: unit conversion of negative values, overflow, offsets in parsed text, value text, and ordering.

## Non-goals

- Explicit Vector API kernels, which need a decision record (change 129).
- Types outside this change. INTERVAL and every operation with an INTERVAL operand or result, such as `TIMESTAMP - TIMESTAMP`, belong to change 125. `DATE ± INT64` and `DATE - DATE` stay unimplemented.
- Temporal functions (change 126): `epoch_ms`, `to_timestamp`, `to_epoch_ms`, `date_part`, `date_trunc`, `greatest`/`least`, `current_timestamp`, `strftime`/`strptime`, and any string-to-timestamp conversion of a non-constant value.
- Casts between timestamps and `STRING` at run time, in either direction. No type has them yet.
- Casts between timestamps and numeric types, which native does not define.
- Native primary-key indexes over timestamp keys: such a key stays `SCAN` under the existing index key matrix.
- Planner statistics for timestamp columns: timestamp predicates keep the default selectivity.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `common/contract-surface`, `common/vector-memory`, `architecture/ladybug-contracts`, `catalog/native-metadata-read`, `storage/native-node-scan`, `storage/native-csr-scan`, `binder/query-binding`, `optimizer/graph-aware`, `expression/scalar-engine`, `codegen/kernel-emitter`, `codegen/query-specific-simd`, `processor/order-by`, `processor/hash-aggregate`, `main/arrow-export`, `main/client-session`, `python/embedding`, `python/cli`.

## Impact

`common`, `catalog`, `storage`, `binder`, `optimizer`, `function`, `expression`, `codegen`, `processor`, `main`, `python/`; fixture generators under `tools/`. Support matrix: the five timestamp types move from `CATALOG` to `QUERY`, and the A0 export entry names them.
