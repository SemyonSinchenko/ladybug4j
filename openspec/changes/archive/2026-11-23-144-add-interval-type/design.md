# Design

## Context

See `proposal.md` for the motivation. The specs of this change hold the binding behavior; this document records why, with the evidence.

State at `647bbcd9`:

- `INTERVAL` is a `CATALOG` row of the contract: physical type `INTERVAL`, 16 bytes, Arrow format `tDu`. No decoder, kernel, key path or export reads it.
- The 128-bit path already carries two `long` words through columns, constant slots, run locals, batch slots and scratch, with a `Low`/`High` definition pair for a wide output (`KernelDescriptor.java:22`, `KernelEmitter.java:24`, `StageEmitter.java:938`).
- A hash join with a value key is rejected at mapping (`PhysicalMapper.java:224`), so query-level join keys are node IDs today. Hash tables accept value keys directly.
- Grouping already canonicalizes one type on append: every NaN (`HashTable.java:148`, `:1348`, `:2486`). Nested keys live in a per-chunk nested store and are compared through `NestedValues`.
- Export wraps result-batch buffers. `DECIMAL` widening is the model for a counted conversion (`ArrowExport.java` `widenedDecimals`). A nested column publishes its nodes unchanged (`ArrowExport.java` `nested`).

Native evidence was probed on the released `v0.22.1` CLI and read at the tag:

| Question | Native `v0.22.1` | Spark 4.0.1 |
|---|---|---|
| `1 month = 30 days` | false, and `<` is true in both directions (`interval_t.cpp:30-44`) | year-month and day-time do not compare; calendar intervals are not comparable |
| `29 days 24 hours` vs `1 month` | `<` true: `normalizeIntervalEntries` (`interval_t.cpp:340`) never carries days into months | not comparable |
| `1 month`, `30 days`, `720 hours` in DISTINCT / GROUP BY | 3 groups (field-wise) | `count(DISTINCT)` over `1 month`, `30 days` is 2; `24 hours` and `1 day` are one value within day-time |
| `ORDER BY`, `MIN`, `MAX` | follow the contradictory order | not supported on calendar intervals; day-time orders by duration |
| `INTERVAL * 2` | binder error | supported |
| `INTERVAL / 2` | cascade; `1 month 1 day / 2 = 15 days 12:00:00` | calendar `(1 month 1 day) / 2` prints `12 hours`, so its cascade differs |
| `/ -1`, negative dividend | wrong (`3 days / -1 = 00:00:00`; `-1 month / 3` wraps) because the divisor is `uint64_t` (`interval_t.cpp:71`) | correct on day-time |
| `/ 0` | process crash, SIGFPE (rc 136) | `INTERVAL_DIVIDED_BY_ZERO` |
| `micros` overflow in `+` | crash, SIGSEGV (rc 139) | `INTERVAL_ARITHMETIC_OVERFLOW` |
| `days` overflow in `+` | wraps to `-2147483648 days` | error |
| `DATE + INTERVAL` | clamps to the month end; micros truncate to days | clamps; a sub-day interval yields a `TIMESTAMP` |
| Day count overflow | wraps to a BC date | not established: the probe's error came from the Python client's `datetime` |
| Arrow format | `tDu`, which cannot hold months and days | calendar maps to `Interval(MONTH_DAY_NANO)`, day-time to `Duration(MICROSECOND)` |
| Storage | value-bearing segments uncompressed only; an empty nested child chunk is `CONSTANT` with zero values and zero pages (`column_chunk_data.cpp:360`, `column_chunk_metadata.cpp:62`); placeholder statistics 0 and `UINT64_MAX` (`column_chunk_metadata.cpp:60`, `:92`; `compression.cpp:1323`) | n/a |
| Primary key | rejected: `Invalid primary key column type INTERVAL` | n/a |

## Goals / Non-Goals

**Goals:**

- One total order, one equality and one hash for INTERVAL on every path and tier.
- No crash, wrap or undefined result reachable from a query.
- Every other type's export stays zero-copy.

**Non-Goals:**

- Matching native on the recorded divergences below.
- Run-time string casts and `DATE ± INT64` (change 145).
- A fused `CASE` with an INTERVAL result, a third result word in the emitter, or a Vector API kernel.

## Decisions

All decisions below were accepted by the maintainer on 2026-11-23.

### D1. Equality and order are normalized everywhere

```
keyDays  = 30L * months + days + floorDiv(micros, 86_400_000_000)
keyMicro = floorMod(micros, 86_400_000_000)
```

Values compare lexicographically on `(keyDays, keyMicro)`. The rule serves `=`, `<>`, `<`, `<=`, `>`, `>=`, GROUP BY, DISTINCT, join keys, ORDER BY, MIN, MAX and hashing. It diverges from native, whose order is contradictory (`a < b` and `b < a` both hold) and misses carries. Neither word can overflow: the largest `|keyDays|` over all inputs is 66,678,745,080. A check over 200,891 values (every combination of field extremes plus seeded values) confirmed the bound.

Alternative rejected: native's tuple. It is not an order, so sorting, MIN/MAX and grouping would depend on input order.

Consequence, accepted: equal intervals are not interchangeable in calendar arithmetic. `2020-01-31 + 1 month` is `2020-02-29`, and `2020-01-31 + 30 days` is `2020-03-01`. A query that groups first and then adds the canonical value computes with `1 month`.

### D2. Canonical spelling of groups, DISTINCT and MIN/MAX

```
q = micros / DAY; rem = micros - q * DAY; t = 30L * months + days + q
if (t > 0 && rem < 0) { t--; rem += DAY; }   if (t < 0 && rem > 0) { t++; rem -= DAY; }
M = clamp(t / 30, INT32); left = t - 30L * M; D = clamp(left, INT32); U = rem + (left - D) * DAY
```

`1 month`, `30 days` and `720 hours` all become `(1, 0, 0)`; `-1 µs` stays `(0, 0, -1)`. Over the same 200,891 values the result always fit the fields, preserved the key, kept one sign, and was idempotent.

A grouping table rewrites keys on append, beside the NaN rewrite. **Nested group keys are covered**: after a nested append, the rewrite walks the INTERVAL leaf nodes of the column's nested store over the leaf range that append added. The store is canonical and append-only per chunk, so this needs no redesign of the table. A leaf slot below a null parent is rewritten harmlessly and stays unread. The words fast path of "Group keys compared as words" stays closed to INTERVAL, so those keys keep the stored compare. MIN and MAX store the canonical spelling in their state. Join keys compare by D1 and keep their raw spelling.

### D3. Date and timestamp operators

The operators follow native (`date_t.cpp:42-85`, `timestamp_t.cpp:74-115`): months first with a month-end clamp, then days, then the micros truncated toward zero to whole days. A timestamp adds the signed sub-day remainder to its floored time of day, with one carry. `TIMESTAMP - TIMESTAMP` returns days and micros of one sign; the absolute difference is at most `2^64 - 1` µs, which is 213,503,982 days plus 28,909,551,615 µs, so it always fits. `DATE - DATE` returns `INT64`.

Native negates the interval for subtraction, which overflows on a field minimum. Here subtraction is exact, so a representable result never fails. Other timestamp units and `DATE` reach the `TIMESTAMP` overloads by native's implicit casts (probed; `TIMESTAMP_NS` loses its sub-microsecond digits there, as native).

`DATE - DATE` and `TIMESTAMP - TIMESTAMP` get their own implementations. `KernelDescriptors.lookup` keys on physical inputs, so otherwise they would resolve to integer `SUBTRACT` with the wrong output type.

### D4. Multiplication and division

`INTERVAL × INT64` and `INT64 × INTERVAL` are extensions beyond native, field-wise and checked, registered after every native overload, so the match tie-break keeps `NULL * 2` at `INT64`.

`INTERVAL ÷ INT64` uses native's cascade with truncating signed division for every sign combination. The day remainder times `MICROS_PER_DAY` can exceed `INT64` (`200000000 days / 300000000`), so the micros quotient uses the existing 128-bit division helpers, without allocation. For `|divisor| >= 2` every quotient field fits (checked on 300,000 seeded operands); only a field minimum divided by `-1` overflows.

No fractional factors and no `%`. `SUM`, `AVG` and unary negation stay unbound as in native.

### D5. Errors instead of crashes and wraps

Division by zero uses native's existing message. A field overflow uses `Overflow exception: Value <l> <op> <r> is not within INTERVAL range.`. A month step keeps native's `Date out of range` message; every other DATE or TIMESTAMP range failure uses the same overflow form naming the type. The low body of a wide kernel has no error sink, so the high body detects the failure of all three fields, and its failure companion recomputes which one failed. A zero divisor is replaced before dividing in both bodies, because definitions must not throw.

### D6. Arrow export is `month_day_nano`

The format is `tin`, with `nanos = micros * 1000` checked on values a consumer can see. Null slots and slots below a null parent hold arbitrary bytes and never fail. An overflow fails that batch with `LBJ-main-arrow-export-interval-range`, names the limit of about 292 years in the time part, and frees the conversion buffer. `Types.java` keeps `tDu` as the record of native's format, as `STRING` keeps `u` while export writes `U`. The only contract edit is the INTERVAL row to `QUERY`, since `144`, with the regenerated `contract.sha256`.

Alternative rejected: executing in nanoseconds. A stored value beyond the range would then fail on scan even when it is never exported.

### D7. The export conversion is counted and is INTERVAL-only

The conversion applies at the top level and to INTERVAL leaves in LIST, ARRAY, STRUCT, MAP, UNION, NODE, REL and path values, under its own copy reason. For a nested column the export replaces only the value buffer of an INTERVAL leaf node with an export-owned one; validity, offsets and all other nodes stay borrowed.

The maintainer approved amending `AGENTS.md:184` and the arrow-export requirements "Zero-copy and counted copies" and "Nested buffers publish without conversion". Task 7.5 holds the exact wording.

### D8. Scope of constants

`interval(...)`, `duration(...)`, `CAST(<string constant> AS INTERVAL)`, `CAST(<constant interval> AS STRING)` and comparison with a STRING constant fold at bind time, with native's parser, formatter and errors. Negative text stays rejected by the parser, although native's formatter emits it, so a negative value's text does not parse back. Run-time string casts and `DATE ± INT64` stay in change 145 and fail with a clear diagnostic. A plain value kernel cannot output `STRING` today, which is the reason the run-time cast belongs with change 145's string machinery.

### D9. Representation and other rulings

- **Two words (option A).** `word0 = (months & 0xFFFFFFFFL) | ((long) days << 32)`, `word1 = micros`: the native bytes, read through the existing 128-bit path. Rejected: three arguments and three result locals (needs a third output in the emitter and every store path), unfusable kernels (the interpreter needs the same words), and a nanosecond execution form (D6).
- **Own `KeyType`.** `ValueForm` sees a 16-byte layout and would treat it as raw `FIXED_16`; every equality, hash and order dispatch goes through `KeyType.INTERVAL`. `FunctionRegistry.TEMPORAL` stays without INTERVAL, because its callers assume a stored `INT64`.
- **Statistics.** INTERVAL never reaches a zone map and has no range estimate, because native stores placeholders.
- **CASE.** A `CASE` with an INTERVAL result stays an unfused, visible fallback.
- **Oracle.** The row reference evaluator gets an independent implementation over `BigInteger` and `LocalDate`, sharing no code with the kernels.
- **Unsupported-type examples.** Examples move to `UUID`, or to `JSON` where a key must be rejected, because UUID is physically `INT128` and has a key shape.

### D10. Recording the divergences

Following changes 135.15 and 135.17, each divergence is stated in its owning requirement. In the binder corpus an entry uses intent `beyond-native` with `native-failure: defect` (native binds and answers differently) or `binder-error` (`INTERVAL * 2`, which native rejects); `tools/generate-binder-fixtures.py:152` defines those values, and `:385` requires one for every `beyond-native` entry. Value differences go into `*-beyond-native` records of the expression fixture. Inputs on which native crashes never reach the in-process oracle; their expected errors are stated by hand.

## Risks / Trade-offs

- [Native checksums differ on queries that mix spellings] → Expected under D1 and D2; the fixtures record each divergence.
- [The flip opens comparison, COUNT, MIN/MAX and scan gates at once] → The flip is one explicit task, after the paths it opens exist (task group 7).
- [A 16-byte INTERVAL taken for `INT128` by a form dispatch] → Own `KeyType`, the bitwise fast paths stay closed, and differential tests use equal values of different spelling.
- [Export failure on large time parts] → Deterministic error naming the limit. Canonical group keys hold at most one day in `micros` unless the months and days fields are saturated.
- [Division and text run twice per wide row, in Low and High] → The existing INT128 cost model; no heavy benchmark is part of this change.

## Open Questions

These were found while writing the change. Questions 1 and 4 apply the maintainer's decisions 1 and 7 and are closed. Questions 2 and 3 were not decided by the maintainer: the change takes the recommendation, and a different answer changes the named requirements.

1. **`IN`, `LIST_CONTAINS`, `LIST_POSITION` and `MAP_EXTRACT` over INTERVAL.** Decision 1 says equality is normalized "everywhere" but its list does not name them. Native compares raw fields (`list_contains([1 month], 30 days)` is false; `list_position([1 day], 24 hours)` is 0). Doing nothing is not safe: `KernelDescriptors.java:1281` registers `(list, ANY)` for `LIST_POSITION`, which returns 0 (`ListDefinitions.java:122`), so an INTERVAL element would silently report "not found". **Closed by decision 1:** the normalized rule, consistent with nested elements, which already compare through the shared nested equality.
2. **The upper bound of a DATE result.** Decision 5 says "outside its range". Native has two bounds: its month step rejects years above 294247 (`date_t.cpp:235`), while its day step accepts them (`date('294247-12-31') + interval('1 day')` is `294248-01-01`) up to the signed 32-bit day count, where it wraps. **Taken, open to maintainer review:** keep both native bounds and turn only the wrap into an error. The alternative is to reject every result past year 294247, which fails queries native answers.
3. **Join keys when value-keyed joins arrive.** Decision 1 normalizes join keys. No query reaches such a join today (`PhysicalMapper.java:224`). A correlated subquery or optional leg over a value key (`Subqueries.java:136`) must compare by identity once it is enabled, because by D1's consequence the inner expression can differ for `1 month` and `30 days`, and a normalized match would combine their results. **Taken, open to maintainer review:** no change in 144; the change that enables value-keyed correlation compares INTERVAL by all three fields for correlation keys.
4. **Further requirements amended by decision 7.** The decision names two arrow-export requirements. Six more also forbid the conversion, so the deltas amend them: arrow-export "Batch production allocates bounded memory", "Nested export allocation bound", "Query list exports retain descendants", "Query struct, map and union exports retain descendants", "Graph value exports follow nested ownership", and vector-memory "Zero-copy Arrow, FFM, and vector boundary". **Closed by decision 7:** they are direct consequences of it.
