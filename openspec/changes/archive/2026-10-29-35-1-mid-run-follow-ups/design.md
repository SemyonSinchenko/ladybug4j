# Design

## Context

See `proposal.md` for the motivation. The facts below shape the approach. Native line numbers
are at tag `v0.21.1` (commit `17a70e51`), read with `git show v0.21.1:<path>`. The `ladybug/`
working tree is checked out at `v0.21.2-103`, so its line numbers can differ.

**Interrupts and storage I/O.**
- `PageFile` opens one `FileChannel` (`READ`) per database (`Database.java:152`). It reads only
  with positional `channel.read(dest, offset)` (`PageFile.java:286-296`), into either a heap
  `byte[]` or a direct buffer over a governed frame. Every `IOException` becomes
  `FormatException("page read failed at file offset N")`, and that includes
  `ClosedByInterruptException`.
- An interrupt-triggered close does not set `PageFile.closed`. The database looks open while
  every later page read fails. `WalInput` (`storage/wal/WalInput.java:40-79`) has the same shape.
- Three code paths interrupt threads that may be reading:
  - `Task.java:101` calls `cancel(true)` on workers that are left over after the join timeout;
  - `TaskScheduler.java:88` calls `shutdownNow()` from `Database.close` (`Database.java:399`);
  - any external interrupt of the caller thread. That thread is the task coordinator, and it reads
    pages while it builds shared state and finalizes.
- Two cooperative waits misreport an interrupt:
  - `BufferManager.java:212` throws `FormatException`;
  - `BufferManager.java:666` throws `IllegalStateException`.
  `QueryExecutionException` already maps a `CancellationException` cause to
  `LBJ-processor-execution-cancelled` (`QueryExecutionException.java:63`).
- Native reads with `pread` on a raw descriptor (`local_file_system.cpp:447-503`). It cancels only
  through a flag (`task_scheduler.cpp:79-88`).
- `--enable-native-access=ALL-UNNAMED` is already set for `main` (the application and its tests),
  `storage` tests, and `benchmark`. `NativeProcessGateTest` allows `Linker.nativeLinker()` with
  `defaultLookup()`.

**Logical types.**
- `record LogicalType(LogicalTypeId id)` (`common/types/LogicalType.java:24`) rejects DECIMAL and
  every nested ID except NODE and REL. Only `binder` uses the record. Downstream modules work on
  `LogicalTypeId` or `PhysicalTypeId`.
- `storage/CatalogReader.readLogicalType` (`:617-667`):
  - it decodes DECIMAL precision and scale into the catalog's own
    `LogicalTypeFrame.ExtraTypeInfo.DecimalOpaque`, which renders `DECIMAL(18,3)` without a space;
  - it rejects physical LIST, ARRAY and STRUCT through `NestedTypes.reject`;
  - it rejects UDT through `ExtensionTypes.reject`.
- The same reader decodes type frames in four places: type entries, property definitions, value
  literals, and storage-metadata column chunks (`StorageMetadataReader.java:232`). The
  storage-metadata reader already handles LIST, ARRAY and STRUCT child chunks (`:251-263`).
- Native layout (`types.cpp`):
  - `serialize` writes `u8 id`, `u8 physical`, `u8 category`, then the extra info (`:755-762`);
  - `deserialize` dispatches on the category first (UDT), then on the **physical** type: LIST
    reads a child, ARRAY reads a child and `u64 numElements`, STRUCT reads a `u64`-counted vector
    of `(u64-length name, type)` fields. DECIMAL reads `u32 precision` and `u32 scale`
    (`:764-795`);
  - a MAP is LIST of `STRUCT(KEY, VALUE)` (`:1493-1500`). A UNION is a STRUCT whose first field
    is `tag UINT16` (`:1482-1487`);
  - `toString` is at `:598-681`.
- The human-owned `Types.LogicalTypeId` gives MAP the physical type LIST, UNION, NODE and REL the
  physical type STRUCT, and DECIMAL the physical type `null`. Precision decides DECIMAL's physical
  type.
- The binder maps catalog property types through `LogicalType.fromSerialized`. A failure turns the
  property into `ANY`, and using it then rejects with
  `LBJ-binder-unsupported-types: property … of nested type` (`ExpressionBinder.java:370`).

**Binder and planner.** The research facts are in the proposal. These matter here:
- `ReadingClause` (the parser AST) is sealed and permits only `MatchClause`.
- `BindingState` holds one global pattern state for each bind (`nodes`, `rels`).
- `NormalizedQueryPart` holds only `List<BoundMatchClause>` and a non-null projection body.
- `Planner.singlePart` is also called by `JoinOrderEnumerator`, `PlanValidator`, the optimizer's
  `JoinOrderStep`, and several tests. `CardinalityEstimator` and `PlannerStatisticsCollector`
  already loop over every part.

## Goals / Non-Goals

**Goals:**
- One non-interruptible read primitive shared by the page file and the WAL input. Native also
  reads through one primitive.
- One logical-type model in `common.types`, used by the catalog decoder, the binder, and later
  changes. The catalog keeps no second extra-info vocabulary.
- Binder and planner control flow shaped like native, so changes 66–70 only add cases.

**Non-Goals:**
- No new physical operators, no union plan operator, no mapper changes. The planner may produce
  a multi-part plan only from hand-built input, and nothing executes it.
- No value decoding, vectors, or Arrow export for parameterized types.
- No `fcntl` locking (change 38). This change only keeps a single descriptor alive for the life
  of the database, so that change can lock it.
- No change to the contract files. See Open Questions.

## Decisions

### D1. Positional reads through an FFM `pread` on a descriptor the database owns

Add a small storage class, `NativeFile`. It owns one POSIX file descriptor and offers three
operations: `open(Path)`, `read(MemorySegment dest, long fileOffset)`, and an idempotent `close()`.
Its downcalls go through `Linker.nativeLinker().defaultLookup()`:
- `open(path, O_RDONLY | O_CLOEXEC)`. The path is encoded as UTF-8 in a confined arena that is
  closed before `open` returns.
- `pread` in a loop until the page is complete. `EINTR` is retried up to a small fixed count.
  `0` means a short read. Any other `errno` is a failure. `errno` is read through
  `Linker.Option.captureCallState("errno")`.
- `lseek(fd, 0, SEEK_END)` for the size, once at open. A positional `pread` is unaffected by the
  file offset.
- `close` exactly once.

`PageFile` and `WalInput` replace their `FileChannel` with `NativeFile`. The existing
`FormatException` texts and the size checks stay the same.

- **Destinations.** A direct buffer becomes `MemorySegment.ofBuffer`, which is bounded by the
  buffer, through a normal downcall. A `byte[]` becomes `MemorySegment.ofArray`, through a
  separate downcall handle built with `Linker.Option.critical(true)`, because only critical calls
  may take heap segments. Both handles are `static final`. The call sites stay monomorphic: one
  method each for heap and native destinations.
- **Why not containment.** A `FileChannel` closes itself when its thread is interrupted inside
  `begin()`/`end()`, whatever the caller does. Two forms of containment were considered:
  - clearing the interrupt flag around a read races with interrupts that arrive during the read;
  - a dedicated I/O thread adds a handoff to every miss and a second lifetime to manage.
- **Why not `RandomAccessFile`.** Its reads are not interruptible, but they go through `seek` and
  `read`, which serializes concurrent page loads. That breaks the "Concurrent page loads"
  requirement.
- **Why not reopening.** Reopening after a `ClosedByInterruptException` would release the
  change-38 `fcntl` lock. Closing any descriptor of a file drops the process's POSIX locks on it.
- **Why not `sun.nio.ch.FileChannelImpl.setUninterruptible`.** It is an internal JDK API that
  needs `--add-exports`. AGENTS.md forbids internal APIs.

The interrupt status is never read or cleared by this path, so it survives the read (spec
"Interrupt flag is preserved").

### D2. Cooperative cancellation only

- `Task`: on the join timeout, abandoned workers get `cancel(false)`, or no call at all, since
  the futures are already past the queue. The cancellation flag is already raised. The timeout
  diagnostic and the suppressed first error stay as they are.
- `TaskScheduler.close` calls `shutdown()` instead of `shutdownNow()`. It still cancels queued
  jobs with `cancel(false)`, and it keeps its bounded `awaitTermination` and its "returns false
  when stuck" contract. `Database.close` already cancels every context first, so running workers
  stop at their next batch or morsel check.
- `BufferManager` page-load wait (`:212`) and frame-lock wait (`:666`): an interrupt throws
  `java.util.concurrent.CancellationException` with the same message, after restoring the flag.
  Its existing mapping makes it `LBJ-processor-execution-cancelled`. Other `isInterrupted` checks
  already throw cancellation types. `RelTableScanState.java:348,383` throws
  `IllegalStateException("CSR scan interrupted")`, and moves to `CancellationException` too.
- An architecture test fails when main sources contain `cancel(true)`, `shutdownNow(` or
  `.interrupt()` on a thread other than `Thread.currentThread()`. Restoring the caller's own flag
  stays legal.

### D3. `LogicalType` as an immutable final class with sealed `ExtraTypeInfo`

`LogicalType` becomes a `final class` with `id`, `extraTypeInfo`, and a precomputed `hash`.
Records cannot cache a derived field without exposing it as a component.
- `ExtraTypeInfo` is a sealed interface in `common.types`. It permits:
  - `None`, a singleton;
  - `DecimalTypeInfo(int precision, int scale)`;
  - `ListTypeInfo(LogicalType child)`;
  - `ArrayTypeInfo(LogicalType child, long numElements)`;
  - `StructTypeInfo(List<StructField> fields)`, with `StructField(String name, LogicalType type)`.

  It mirrors native's class set: MAP uses `ListTypeInfo`, and UNION, NODE and REL use
  `StructTypeInfo`. No MAP-only or UNION-only info classes exist.
- Factories: `of(id)` for IDs without extra info, plus `decimal`, `list`, `array`, `struct`,
  `map(key, value)` and `union(fields)`. `map` builds the `KEY`/`VALUE` struct. `union` prepends
  `tag UINT16`. `node(fields)` and `rel(fields)` cover the native forms. The existing constants
  (`INT64`, `NODE`, …) stay, with `NODE` and `REL` keeping their empty field list. All
  `new LogicalType(id)` callers move to `of(id)`.
- `of(id)` rejects DECIMAL, LIST, ARRAY, STRUCT, MAP and UNION, as native's id-only constructor
  does. It keeps today's `IllegalArgumentException`.
- The hash combines `id` with the hash of the info. Children are already constructed, so their
  hashes are already cached and construction costs O(width). `equals` checks the cached hashes
  before it compares structure.
- `physicalType()` returns `id.physicalType()` from the contract. DECIMAL is the exception: its
  physical type comes from precision (D5). The precision bounds move from
  `CatalogReader.decimalPhysicalType` to `common.types`.
- `toString()` renders native names (spec "Native type names"). The UNION branch skips field 0.
- Every switch over `ExtraTypeInfo` is a pattern switch without `default` (change 30's gate).
- Field names are Java `String`s. They are plan-time metadata that scales with the schema, not
  with the data.

### D4. Catalog decodes into the common model

- `LogicalTypeFrame` keeps its `SerializedLogicalType identity`. Its nested
  `ExtraTypeInfo`/`DecimalOpaque` is replaced by `common.types.LogicalType type`, which is `null`
  only for frames of the extension category. Those frames still reject before a frame is built.
- `CatalogReader.readLogicalType` follows native `deserialize`. It dispatches on the UDT category
  first, then on the physical code, recursing with a `depth` argument:
  - **Bounds.** Before any read, each declared `u64` count or name length is checked against the
    reader's remaining bytes. The comparison is unsigned: a `u64` with its high bit set is negative
    as a Java `long` and must not pass a signed `count > max` check. The shared
    `PageRangeReader.readVectorCount` and `readString` and the two index-buffer length checks
    compare with `Long.compareUnsigned`. The minimum encoded size is 3 bytes per type, and 8 + 3 per struct
    field. Depth is capped by a decoder-local constant, `MAX_TYPE_NESTING_DEPTH = 32`, documented
    as a guard against hostile input. It sits next to the decoder, as AGENTS.md asks for
    structure-specific bounds.
  - **ARRAY.** `numElements` must lie in `1..Long.MAX_VALUE`. Zero, or the high bit set, is an
    invalid format. Native never writes a zero-length ARRAY: its binder rejects one.
  - **Names.** Field names must be valid UTF-8, through the existing checked string reader.
  - **Shapes.** MAP must have a two-field `KEY`/`VALUE` struct child, and UNION a first field
    `tag UINT16`. Otherwise the format is invalid.
  - **Physical code.** The frame's physical code must equal the contract's physical type for its
    logical ID, as `validateTypePair` checks today. DECIMAL's code comes from its precision.
- Every failure is a `FormatException` that names the entry and the bounded byte range.
- `NestedTypes.reject` no longer has a caller in the type-frame path, and no scan or vector site
  uses it: scans of nested columns already refuse through `Column.layoutOf` with the `NodeTable`
  diagnostic. The placeholder and its `LBJ-catalog-nested-types` support entry are removed.
- `CatalogContracts` `LogicalTypeFrame` scope text and the `LogicalType` common entry text
  change to say that parameterized declarations decode (support-matrix regeneration).

### D5. Binder keeps rejecting parameterized properties

- `GraphPatternBinder.mapType` returns the full `LogicalType` (`fromFrame`). When every
  candidate table declares an equal type, the property gets it. When the types differ, the
  existing `combineTypes` logic applies to scalar types; differing parameterized types fall back
  to `ANY`, as today.
- The use-site check at `ExpressionBinder.java:370` changes from `id() == ANY` to "`ANY`, or a
  type whose contract support is below `QUERY`". It applies only to the six parameterized IDs and
  keeps the exact message. TIMESTAMP keeps its own existing path, so no other diagnostic changes.

### D6. Binder structure

- `BinderScope` gains `copy()`. `QueryBinder` gains `saveScope()`, which returns a copy, and
  `restoreScope(BinderScope)`, which replaces the state's scope with the saved one. Native does
  the same (`binder.cpp:218-224`).
- Reading clauses dispatch through `switch (clause) { case MatchClause m -> … }`, with no
  `default`.
- The bound model gains a sealed `BoundReadingClause` that permits only `BoundMatchClause`.
  `NormalizedQueryPart` becomes `(List<BoundReadingClause> readingClauses, BoundProjectionBody
  projectionBody, Optional<BoundExpression> projectionBodyPredicate)`. The binder always sets an
  empty predicate. Consumers that read `readingClauses()` switch over the sealed type.
- `ProjectionBinder.bindReturnClause` splits into a `bindProjectionBody(body, ProjectionKind)`
  core, with `ProjectionKind` an enum of `RETURN` and `WITH`, and a `RETURN` wrapper. The `WITH`
  path is unreachable in this change. `bindProjectionBody` rejects it through the parser's
  `UnsupportedSyntax` WITH code, so no half-implemented WITH semantics exist.
- `QueryBinder.bind` drops the `IllegalArgumentException` guard. More than one single query
  rejects with the parser's UNION syntax code (40), and a non-empty `queryParts()` with the WITH
  code (41). Both go through `UnsupportedSyntax`, which `binder` can already use because it
  depends on `parser`. This is what the proposal means by "rejections that move keep their
  codes". The per-single-query `scope.clear()` moves into a loop over single queries, as native
  `bindQuery` does (`bind_query.cpp:44-62`), even though that loop runs once today.

### D7. Planner structure

- `Planner.plan(BoundStatement)` switches over the sealed statement. `planRegularQuery` plans
  each single query through `planSingleQuery`. More than one single query rejects with
  `UnsupportedPlans.reject("UNION")` after every single query has planned. No plan is returned,
  which matches the existing "Failure returns nothing" scenario.
- `planSingleQuery` runs `PropertyCollector` over every part, resets the planning state, then
  calls `planQueryPart(part, prev)` for each part on one plan builder. This follows native
  `plan_single_query.cpp:13-45`.
- `planQueryPart` plans its reading clauses (an exhaustive switch over `BoundReadingClause`),
  then `planProjectionBody`, then a `Filter` for the projection-body predicate.
- `planMatchClause`:
  - **Empty previous plan.** Plan the query-graph collection, which is today's path, unchanged.
  - **Non-empty previous plan.** `planRegularMatch`: split predicates into pushed-down and
    pulled-up by their dependence on the previous plan's schema. Derive the correlated node
    internal IDs. Plan the collection in a new context. Join with `CrossProduct` when there are no
    join IDs, and otherwise with an INNER `HashJoin` on them. Native also uses an INNER join here
    (`plan_subquery.cpp:1716-1771`). Filters for the pulled-up predicates go after the join.
  - **Optional match** still rejects with "optional match".
  - **Divergence.** Native's `tryPlanQueryPrimaryKeyLookup` and `tryPlanPropertySeededChain`
    shortcuts on a non-empty left plan are not ported. This is recorded under "Recorded planner
    divergences" in the planner divergence list of the architecture map, because a later clause
    change makes it reachable.
- **Context.** A small `PlanningContext` holds today's per-collection enumeration state. It has
  `enterNewContext()` and `exitContext(saved)`, mirroring `query_planner.cpp:69-77`. A new-context
  call saves it and installs a fresh one.
- **Callers.** `singlePart` is removed. The callers that assumed one part iterate:
  - `JoinOrderEnumerator.enumerate`, `PlanValidator.validate`, and the optimizer's
    `JoinOrderStep` loop over parts;
  - with a single-part input, they produce identical output, and the goldens prove it.
- **Rejections.** `"multi-part queries"` and `"several reading clauses in one query part"` stop
  being planner rejections, because both now plan. The binder still merges consecutive matches.

### D8. Fixture for parameterized declarations

`tools/generate-catalog-fixtures.py` gains one small database, `typed-decl-db`. It is built with
the pinned released `lbug_cli` `v0.21.1` asset, which is already pinned by SHA-256 in the manifest.

- It holds one node table with a primary key and the properties
  `d DECIMAL(18, 3)`, `d38 DECIMAL(38, 10)`, `l INT64[]`, `a STRING[3]`,
  `s STRUCT(a INT64, b STRING)`, `m MAP(STRING, INT64)`, `u UNION(x INT64, y STRING)` and
  `n STRUCT(a INT64[])[]`, and a few rows.
- The manifest records the native type names from `CALL table_info('T') RETURN *` in the CLI.
- The generator's own Python type decoder already covers these shapes, so it cross-checks the
  Java decoder.
- The fixture ships only its catalog and metadata sections. Tests rebuild a database with the
  recorded header geometry and zeroed data pages. That is enough for open, which validates page
  ranges against the file size, and for the scan refusals, which read no page.

### D9. Nested column chunks validate at open

Once the catalog decodes, database open reaches the storage metadata of nested columns. The
reader already decodes native `ListChunkData` (size, data, offset children) and `StructChunkData`
(one child per field). The open-time check, `ChunkedNodeGroup.validateSegment`, shared by node
groups and CSR groups, did not know them. It treated the LIST parent as a fixed-width chunk with
values but no pages, and rejected a valid native file as corrupt.

The `typed-decl-db` chunk tree, dumped with the generator's reference decoder, fixes these facts:
- Native `getDataTypeSizeInChunk` is zero for LIST, ARRAY and STRUCT, as for STRING and JSON
  (`compression.cpp:110-118`). The parent chunk occupies no pages, is uncompressed, declares one
  value per row, and keeps its own null chunk.
- The list size (`UINT32`) and offset (`UINT64`) chunks and every struct field chunk declare
  exactly the parent's value count.
- The list data chunk holds elements, so its count is independent of the row count. For example,
  `STRING[3]` over three rows, one of them null, declares 6 elements, not 9. No relation between
  the two counts is checked.
- ARRAY uses the LIST layout. MAP is physically LIST, and UNION is physically STRUCT.

Validation recurses through these children, bounded by the type nesting the catalog decoder has
already capped:
- A nested parent must occupy zero pages, and its null chunk is checked as before.
- The list data chunk's type must equal the declared element type. Struct field chunks must match
  the declared fields in count, order and type, by structural `LogicalType` equality.
- Each child passes the same codec, page-range and null checks as a top-level chunk.
- Failures are `FormatException`s whose text names the table, group, column and child path, for
  example `T node group 0 column 3 list data field a list size`. Top-level messages are unchanged.

Value decoding, vectors and Arrow export of nested types stay in changes 78 and 79. Scans of
these columns keep refusing in `Column.layoutOf` before any page read.

## Risks / Trade-offs

- **[Critical downcalls block safepoints for a cold heap-page read]** → Only `byte[]` callers use
  them (scan windows, ART streams, hash-index loads). Each reads one 4 KiB page. A focused JMH
  smoke over `PageFile` reads compares `FileChannel` with `pread` for direct and heap
  destinations, recorded in `measurements/page-read-smoke.md` in this change. If heap `pread` is
  measurably worse, the fallback is to move those callers onto reusable direct scratch buffers in
  this change. Running both paths in parallel is not an option.
- **[Restricted-method warnings or failures without `--enable-native-access`]** → Every launcher
  in this repo already passes the flag. The Python bridge (change 39) must pass it too. Task 1.4
  makes a missing flag at `NativeFile` class init fail with a clear `FormatException` at database
  open, not a vague linkage error later.
- **[Platform reach]** → `O_CLOEXEC`, `SEEK_END` and `errno` capture are Linux x86-64 values, the
  pinned platform. They live next to `NativeFile`, and an unsupported OS/arch fails at open.
- **[Storage metadata of nested columns may not decode at open]** → It did not: open rejected the
  LIST parent chunk as corrupt. The maintainer chose to extend this change with open-time
  validation of nested chunk metadata (D9), without value decoding.
- **[Planner restructuring changes golden output by accident]** → The 30 logical-plan goldens,
  reference plans, binding goldens, binder corpus and explain goldens are the regression net.
  None may be regenerated in this change.
- **[`LogicalType` stops being a record]** → Callers that pattern-match on the record or call
  `new LogicalType(id)` are all in `binder` and in `main` tests, and are updated in this change.

## Open Questions

- The contract's per-type rows give LIST, ARRAY, STRUCT, MAP and UNION the support level `NONE`
  ("vocabulary and diagnostics only"), and DECIMAL `CATALOG`. After this change the catalog
  decodes all six, so the per-type rows under-claim; nothing over-claims. Raising them to
  `CATALOG` would be an edit to the human-owned `Types.java`, which this change does not make. The
  maintainer can decide separately. The catalog-level `LogicalTypeFrame` scope text, which this
  change does own, states the decoding.
