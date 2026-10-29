# Proposal

Depends on: 35-export-results-via-arrow-c-data.

## Why

A mid-run review after change 35 found one storage defect and two structural limits.
Each is cheaper to fix now than after the operator and clause changes build on top
of it:

- **Cancellation can break the open database.** On a query timeout, `Task`
  (`processor/Task.java:101`) cancels the remaining workers with `cancel(true)`, which
  interrupts them. `PageFile` reads through one shared `FileChannel`
  (`storage/PageFile.java:67`, `:287`). `FileChannel` is an `InterruptibleChannel`, so
  an interrupt during `channel.read` closes the channel for the whole database. Every
  later page miss then fails, and nothing handles `ClosedByInterruptException`.
  `storage/wal/WalInput.java:40` has the same exposure.
- **`LogicalType` cannot carry type parameters.** `record LogicalType(LogicalTypeId id)`
  throws for DECIMAL and every nested type except NODE and REL
  (`common/types/LogicalType.java:24-41`). Changes 65 (DECIMAL), 78 (LIST, ARRAY) and
  79 (STRUCT, MAP, UNION) would each have to redesign it across every module. The
  aggregate, DISTINCT and ORDER BY key encodings (changes 43–45) would then be reopened
  as well.
- **The binder and planner handle only one query part.**
  - `QueryBinder` rejects anything but one single query without parts, clears one flat
    scope, and casts every reading clause to `MatchClause` unchecked
    (`binder/QueryBinder.java:53-62`).
  - `BinderScope` has no save and restore.
  - `Planner.singlePart` rejects UNION, multi-part queries and several reading clauses
    (`planner/Planner.java:205-222`). It has no previous-plan input and no
    correlation context.

  Changes 66–70 (WITH, UNWIND, OPTIONAL MATCH, UNION and cross product, EXISTS and
  COUNT subqueries) would each have to do this restructuring first. This change does
  it once, so each of them adds only its own semantics.

## What Changes

- **Interrupt-safe storage I/O.**
  - Query cancellation becomes cooperative. No execution path interrupts a thread that
    may be reading storage. Timed-out workers observe the cancellation flag and are
    abandoned as today, without `cancel(true)`.
  - An interrupt of any thread, including a caller or client thread, must not close or
    invalidate a database's shared file handles. This applies to the page file and the
    WAL input.
  - The mechanism is a design decision recorded in this change: a non-interruptible
    positional read path, or containment that keeps interrupts away from storage reads.
    Reopening a closed channel is not acceptable, because change 38 holds an `fcntl`
    lock on that file and closing any channel releases the process's lock.
  - Tests:
    - interrupt a worker and a caller thread in the middle of page reads, then check
      that later queries on the same database succeed;
    - a timed-out query leaves the database usable;
    - the WAL inspector stays usable after an interrupt.
- **Parameterized logical types.**
  - `LogicalType` gains the native `ExtraTypeInfo` shape:
    - DECIMAL precision and scale;
    - LIST child;
    - ARRAY child and size;
    - STRUCT fields;
    - MAP key and value;
    - UNION fields.
  - Equality and hashing are structural, with cached hash codes, and native names are
    rendered as native does.
  - The catalog reader decodes these extra type infos from version-47 catalogs instead
    of rejecting them. Columns of these types stay unsupported for scanning and binding,
    and fail with the existing deterministic diagnostics.
  - Database open validates the storage metadata of nested columns, as native writes it.
    Once the catalog decodes, open reaches the nested column chunks. Those chunks store no
    value pages of their own; their child chunks do. Open-time chunk validation recurses
    into the list size, data, and offset chunks and the struct field chunks, and checks
    each one against the declared type. A database with nested columns then opens, and
    scanning those columns refuses with the stable unsupported diagnostic. Value decoding
    stays in changes 78 and 79.
  - Declared `u64` counts and lengths in catalog and storage-metadata frames are bounded
    as unsigned values, so a count with its high bit set is rejected instead of passing
    as a negative `long`.
  - Widths, physical-type derivation and support levels are still read from the
    contract surface. Logical and physical type IDs keep their values.
  - No edit to the human-owned contract files is expected. If one turns out to be
    needed, stop and propose it to the maintainer.
  - Every behavioral switch stays exhaustive (change 30).
  - Tests:
    - round-trip of every `ExtraTypeInfo` shape;
    - catalog decode of nested and DECIMAL column declarations from a small
      compatibility fixture;
    - the same fixture opens, and each parameterized column refuses a scan before any
      page read;
    - synthetic malformed nested chunk metadata and high-bit counts are rejected;
    - binder rejection unchanged.
- **Multi-part binder and planner structure, without new clauses.**
  - Binder:
    - native-shaped `saveScope`/`restoreScope` (`binder.h:332-333` at `v0.21.1`);
    - reading clauses are dispatched with an exhaustive switch instead of a cast;
    - the projection body is bound by one routine that `RETURN` uses now and `WITH`
      can reuse.
  - Planner:
    - follows native `planSingleQuery` → `planQueryPart(part, prevPlan)` over every
      part;
    - adds a correlation context for planning a query-graph collection in a new
      context (native `planQueryGraphCollectionInNewContext`);
    - plans a regular query as a list of single queries.
  - User-visible rejections stay where they are today. WITH, UNWIND, OPTIONAL MATCH,
    UNION and subqueries are still refused by the parser with the same stable codes.
    Rejections that move from the planner to the binder keep their codes.
  - Tests:
    - single-part plans, binding goldens and native-oracle corpora are unchanged;
    - planner unit tests over hand-built multi-part `NormalizedSingleQuery` and
      multi-query inputs check part ordering and previous-plan threading;
    - binder unit tests cover scope save and restore.

## Non-goals

- New executable clauses or types. WITH, UNWIND, OPTIONAL MATCH, UNION and subqueries
  stay in changes 66–70; DECIMAL and the nested types stay in 65, 78 and 79.
- The general hash table (change 36), streaming results (change 37) and file locking
  (change 38).
- The remaining items of the change 25 report.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `storage/page-access`: shared file handles survive thread interrupts.
- `storage/wal-read`: WAL inspection survives thread interrupts.
- `processor/pipeline-runtime`: cancellation is cooperative and never interrupts
  storage reads.
- `common/vector-memory` (logical types) and `catalog/native-metadata-read`: extra
  type information is represented and decoded.
- `storage/native-node-scan`: nested column chunk metadata validates at open.
- `binder/query-binding` and `planner/logical-query`: multi-part structure, scope save
  and restore, and correlation context. The supported surface is unchanged.

## Impact

`storage`, `processor`, `common`, `catalog`, `binder` and `planner`. Support-matrix
delta: no capability changes status. The catalog-level scope text of DECIMAL, LIST,
ARRAY, STRUCT, MAP and UNION may change to say that their declarations decode. The
`NodeTable` scope text says that nested columns open but refuse scans. The unused
`NestedTypes` placeholder and its `LBJ-catalog-nested-types` entry are removed.
