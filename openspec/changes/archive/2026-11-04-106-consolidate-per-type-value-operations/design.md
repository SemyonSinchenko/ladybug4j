# Design

## Context

See proposal.md for the motivation. These facts about the current tree (2026-11-04, after change
105) constrain the approach. Paths are abbreviated: **P** = `processor/src/main/java/.../processor/`,
**F** = `function/src/main/java/.../function/`.

- **Value forms that exist today.** `VectorLayout.Form` (common) is `{BOOLEAN, FIXED_WIDTH, UTF8,
  INTERNAL_ID, UNSUPPORTED}` plus a byte width. `RowBuffer.Kind` (P/RowBuffer.java:57) re-states it
  as `{FIXED, BOOLEAN, STRING, INTERNAL_ID}` and every consumer then switches on an `int` width with
  a throwing `default`. `AggregateFunction.Value` (F/aggregate/AggregateFunction.java:110) is a third
  vocabulary, `{BOOL, INT64, INT32, STRING}`, for `MIN`/`MAX` state. `OrderKeys.KeyKind`
  (P/OrderKeys.java:55) is a fourth, `{BOOL, INT64, DATE, STRING}`, chosen from `LogicalTypeId` by an
  if-chain.
- **Row layout** (`RowBuffer`, unchanged by this change):
  - validity: Arrow polarity, one bit per row, `ceil(rows/64)*8` bytes;
  - fixed width: little-endian values at `row * width` (width 16: low long, then high long);
  - boolean: bit-packed in hash-table and sort-run buffers (`packedBooleans`), one byte in result
    buffers;
  - internal ID: two `int64[rows]` arrays, table ID in `values`, offset in `offsets`;
  - UTF-8: `int64[rows+1]` end offsets plus an owned, growable out-of-line byte heap.
- **Hash.** `F/hash/KeyHash` holds the scalar per-overload hash (`murmur64`, `ofBool`, `ofSigned`,
  `ofUnsigned`, `ofDouble`, `ofFloat`, `ofInternalId`, `ofString`, `combine`, `NULL`), with the
  leaf mixers in `StringKernels` (`murmur64`, `combine`, `hash`). `VectorHashFunctions.hash`
  (:136) switches over `PhysicalTypeId` per column into 13 per-type loops, each with its own
  selection-form switch. `AggregateWorker.scalarHash` (P/AggregateWorker.java:315) is a scalar copy of
  that switch for flat keys, and the test helper `KeyHashTest.scalarHash` is a third copy.
  `HashJoinBuild`/`HashJoinProbe` hard-code the internal-ID case.
- **Equality.** `F/hash/KeyEquality` (`ofBool`, `ofInteger`, `ofDouble`, `ofFloat`, `ofInternalId`,
  `ofString` via `StringKernels.equals`) is called from four `PhysicalTypeId` switches:
  `VectorKeyEquality.equalsAt` (:65, per batch) and `HashTable.storedKeyEquals` (:788, stored vs
  vector), `probeKeyEquals` (:840, vector vs vector) and `keysEqual` (:906, stored vs stored), all
  three per row and per key inside the `findOrAppend` chain walk and the merge. Each repeats the
  null outcome. `ComparisonDefinitions` (F/kernel) already has `equalsBool`, `equalsInt64`,
  `equalsInt32`, `equalsString` (`compareBytes == 0`) and `equalsInternalId`, and no FLOAT/DOUBLE
  definition.
- **The unsupported key list** (`ANY, INT128, INTERVAL, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE,
  UINT128, JSON, LIST, ARRAY, STRUCT, POINTER`) is repeated in VHF:154, VHF:183
  (`requireKeyLayout`), VKE:92, HT:813, HT:865, HT:931 and AggregateWorker:336. `HashTable`
  (:173–184) admits keys through `VectorLayout.forPhysicalType` and rejects `INT128` separately.
- **Copy-out.** The fixed-width switch over 16/8/4/2/1 appears in RowBuffer:375, :450 (per row),
  :509, :837 (no 16), JoinPayloads:108 (no 16, per flat row), :145 (no 16),
  HashAggregateScan:374 (no 16, per row) and QueryPrimaryKeyLookup:326. The string copy-out
  protocol (sum lengths, `reserveUtf8`, copy, int32 end offsets, `commitUtf8`) is written in
  `RowBuffer.copyStrings`/`gatherStrings`, `JoinPayloads.writeStrings` and
  `HashAggregateScan.writeKey`. `JoinPayloads` and `HashAggregateScan.writeKey` both gather column
  values from hash-table chunks by entry reference, one chunk lookup per row.
  `HashAggregateScan.writeKey` reports `rows * 8` copied bytes for every fixed width.
  `AggregateMerge.applyValue` (:148) switches on `Kind` per distinct row.
- **ORDER BY.** `OrderKeys.encode` (:178) switches once per key and batch over `KeyKind` and writes
  byte-comparable keys (null byte, big-endian sign-flipped values, 12-byte string prefix plus length
  byte, all inverted for descending). `compare`/`compareUnstored` compare bytes and have no type
  switch. Admission is `KeyKind.of(LogicalTypeId)`, used by `PhysicalMapper.requireOrderBy` (:230).
- **MIN/MAX.** `AggregateFunction.offer` (:525) switches on `Value` per row inside the
  `updateEach`/`updateAll` loops and compares with `Boolean/Long/Integer.compare`; string order is
  `compareToStored` (:608) over a 16-byte Utf8View state.
- **Kernel contract (change 105).** Every `public static` method of a
  `function/kernel/*Definitions.java` class is a definition: primitive, `MemorySegment` and
  `ErrorSink` parameters, a primitive return, statements plus one final `return`, no `new`,
  `switch`, `throw`, instance calls (other than on the sink) or unqualified calls
  (`KernelBodyExtractor`). Every method of such a class is checked, so private helpers are not
  allowed there. Bodies go into `KernelBodies` with one `FINGERPRINT`, pinned in
  `KernelDescriptorsTest.kernelVersionsArePinned` and part of every fused-stage cache key. Change
  105's loop renderers emit value loads by physical type themselves; definitions hold value
  semantics only.
- **Dependencies.** `processor → function`, `codegen → function, processor`. Code that change 142's
  generated stages must inline has to live in `function`.
- **Registry.** `FunctionContracts` has support entries `KEY_HASH` (`KeyHash`), `KEY_EQUALITY`
  (`KeyEquality`), `VECTOR_HASH_FUNCTIONS` and `VECTOR_KEY_EQUALITY`, with rows in
  `docs/not-for-humans/architecture-map.md` (:260–263). Their scope texts name `KeyHash` and
  `KeyEquality`.

## Goals / Non-Goals

**Goals:**
- Each value form has one owner for its storage geometry, store, load and copy-out. Each key type
  has one hash and one equality definition, and one `MIN`/`MAX` order.
- Exactly one switch over `PhysicalTypeId` decides which physical types can be keys, and exactly one
  switch over `VectorLayout.Form` decides the row value form. Every other per-type switch in the
  touched code is over the two new closed enums, exhaustive and without `default`, at a pinned site.
- No per-row type switch inside a batch loop.
- Byte-identical stored rows, ORDER BY keys and hash values; the same query results, errors and
  allocation budgets.

**Non-Goals:**
- Merging `JoinPayloads`' window protocol with `RowBuffer`'s range copy. They stay two loops that
  call the same per-value accessors.
- Restructuring `findOrAppend` or the merge into column-at-a-time equality.
- Unifying the copied-bytes accounting of every path beyond the two copy paths merged here (see
  D6). The remaining inconsistencies (Boolean counts in `RowBuffer` range vs gather vs
  `appendRows`) stay as they are.
- New order-key types (unsigned, floating point): admission stays `BOOL`, `INT64`, `DATE`,
  `STRING`.

## Decisions

### D1. Two closed enums in a new package `function.row`
New package `io.github.semyonsinchenko.ladybug4j.function.row` (with `package-info.java`) holds:

- **`ValueForm`**: `FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16, BOOLEAN, UTF8, INTERNAL_ID`.
  - `int byteWidth()`: 1, 2, 4, 8, 16 for the fixed forms. `RowBuffer.width(column)` today returns
    1 for `BOOLEAN`, 8 for `INTERNAL_ID` (the width of each of its two arrays) and 0 for `STRING`;
    `ValueForm.byteWidth()` returns exactly those values for those forms, so `RowBuffer.width` and
    its one remaining caller (`ResultBatch`:238) keep their meaning. The "16 bytes per internal ID"
    used by copied-byte accounting stays a caller constant.
  - `static ValueForm of(VectorLayout layout)`: the only switch over `VectorLayout.Form` for row
    storage. `FIXED_WIDTH` maps by `byteWidth()`; any other width throws
    `IllegalArgumentException("unsupported fixed width " + width)` (the message
    `RowBufferWidthTest` pins). `UNSUPPORTED` throws `IllegalArgumentException("no materialized
    layout for " + layout)` with the text `RowBuffer` uses today.
  - It replaces `RowBuffer.Kind`; the separate `width` argument disappears from every API that took
    `(Kind, width)`.
- **`KeyType`**: `BOOL, INT8, INT16, INT32, INT64, UINT8, UINT16, UINT32, UINT64, FLOAT, DOUBLE,
  STRING, INTERNAL_ID`.
  - `ValueForm form()` (e.g. `INT32 → FIXED_4`, `DOUBLE → FIXED_8`, `STRING → UTF8`).
  - `PhysicalTypeId physicalType()`.
  - `static KeyType ofOrNull(PhysicalTypeId)`: the only switch over `PhysicalTypeId` in the touched
    code that decides key admission. It names every constant: the 13 supported ones map, and `ANY,
    INT128, INTERVAL, ALP_EXCEPTION_FLOAT, ALP_EXCEPTION_DOUBLE, UINT128, JSON, LIST, ARRAY, STRUCT,
    POINTER` return `null`. `static KeyType of(PhysicalTypeId)` throws `IllegalArgumentException`
    naming the type when `ofOrNull` is null.

**Place for nested forms (change 108).** Change 108 adds constants to `ValueForm` (and, where native
allows comparison, to `KeyType`) and moves `LIST`/`STRUCT`/`ARRAY` out of the `null` group. Because
every switch over the two enums is exhaustive without `default`, the compiler lists every site to
extend, and the pinned site list (D7) is the inventory. Nothing nested is implemented or stubbed
here: no constants, no placeholder owners.

Alternatives considered:
- *Keep `RowBuffer.Kind` and the int width.* Every width switch needs a throwing `default` and
  coverage of width 16 drifts (it already has). Rejected.
- *Put `ValueForm` in `common.vector` next to `VectorLayout`.* `common` holds the vector hierarchy,
  not row-format operations; the owners must be in `function` for change 142, and keeping the enum
  next to them keeps one package. Rejected.
- *Switch hash and equality directly on `PhysicalTypeId`.* That forces the 11-constant unsupported
  list into every switch, which is the duplication being removed. Rejected.

### D2. One owner per value form: byte movement
Four final, stateless classes in `function.row`, with static methods only:

| Owner | Forms | Responsibilities |
|---|---|---|
| `FixedWidthValues` | `FIXED_1`…`FIXED_16` | geometry; store from a `VectorView` at positions; widened load (`long`, sign-extending, as `RowBuffer.getFixed` does) for widths 1–8 and the two-long load for 16; range copy, gather copy and per-value copy into a `VectorView`; vector-to-vector single-value copy |
| `BooleanValues` | `BOOLEAN` | packed and byte geometry, store, load, copies |
| `Utf8Values` | `UTF8` | end-offset geometry, append into the heap, `start`/`length` load with the existing range checks, range copy (`copyStrings`), gather copy (`gatherStrings`), the window copy of `JoinPayloads.writeStrings`, single-value append |
| `InternalIdValues` | `INTERNAL_ID` | two-long geometry, store, `tableId`/`offset` loads, copies |

Rules:
- Each owner's batch methods take segments, row numbers and positions (primitive arrays or
  `MemorySegment`s) and a `VectorView`/`ValueVector`, never a `RowBuffer` (which is in `processor`).
  Where a caller gathers across hash-table chunks (one chunk per row), the caller keeps its loop
  and calls the owner's per-value accessor; the accessor is a small static method that C2 inlines.
- Inside an owner, each batch method has one counted loop per form (per width for
  `FixedWidthValues`), chosen by one switch before the loop. No switch inside a loop.
- The bodies move from today's code verbatim where possible (`RowBuffer.appendFixed`, `copyRows`,
  `gatherStrings`, `copyStrings`, `appendRows`, `getFixed`, `JoinPayloads.writeFixed`/`writeStrings`,
  `HashAggregateScan.writeKey`, `QueryPrimaryKeyLookup.copy`). Do not change offsets, null handling
  or the order of writes.
- Owners allocate nothing. Copied-byte accounting stays with the callers (D6).

`RowBuffer` keeps ownership of memory (leases, growth, governor accounting, `Part`, publication) and
delegates every per-form loop to the owners through one `switch (form)` per column per operation.
Its public readers (`booleanAt`, `getFixed`, `tableIdAt`, `offsetAt`, `int128LowAt/HighAt`) become
one-line delegations or are removed where the owner accessor serves the caller directly; remove a
reader only after its last caller is gone.

Alternative: one generic owner with a `ValueForm` switch inside each per-value accessor. Rejected:
that is a per-row switch.

### D3. Value semantics are kernel definitions
New and changed definitions in `function.kernel` (all follow the change 105 shape rule):

- **`HashDefinitions`** (new), the bodies of today's `KeyHash`:
  - `hashBool(boolean value)`, `hashInteger(long widened)` (signed types pass the sign-extended
    value, unsigned types the zero-extended one; the widening is the caller's load, as today),
    `hashFloat(float value)`, `hashDouble(double value)`, `hashInternalId(long tableId, long
    offset)`, `hashString(MemorySegment data, long offset, int length)`, and
    `combine(long previous, long keyHash)`.
  - Bodies call `StringKernels.murmur64`, `StringKernels.combine` and `StringKernels.hash` exactly as
    `KeyHash` does; `-0.0` and `0.0` keep hashing as `murmur64(0)`.
  - The null hash stays `NativeFormat.HASH_NULL`; callers that used `KeyHash.NULL` use it directly.
- **`ComparisonDefinitions`** gains `equalsFloat(float, float)` and `equalsDouble(double, double)`
  (IEEE `==`). These have no descriptor yet; change 122 will name them for its `=` overloads.
  Key equality uses the existing `equalsBool`, `equalsInt64` (every integer key type, compared as the
  widened `long`, as `KeyEquality.ofInteger` does), `equalsString` and `equalsInternalId`, and the
  two new ones. No existing definition body changes, so no descriptor version changes.
- **`OrderKeyDefinitions`** (new), the value normalization of `OrderKeys.encode`:
  `normalizeInt64(long value, long mask)` returns `(value ^ Long.MIN_VALUE) ^ mask`,
  `normalizeInt32(int value, int mask)` returns `(value ^ Integer.MIN_VALUE) ^ mask`, and
  `normalizeBool(boolean value, int mask)` returns the 16-bit pattern today's BOOL arm writes. The
  null byte, the null pattern and the string prefix stay in the owners (they are byte movement).
- `MIN`/`MAX` order uses `ComparisonDefinitions.lessThan*/greaterThan*` for `BOOL`, `INT64` and
  `INT32`, and `ScalarFunctions.compareBytes`' unsigned order for strings (D5).

`KeyHash` and `KeyEquality` are deleted; every caller (main, tests, JMH) moves to the definitions.
The support entries `KEY_HASH` and `KEY_EQUALITY` keep their diagnostic IDs and statuses; their
contract names become `kernel.HashDefinitions` and `kernel.ComparisonDefinitions` (use the form the
registry uses for other subpackage classes) and their scope texts say so. Update the two
architecture-map rows. `VECTOR_HASH_FUNCTIONS` and `VECTOR_KEY_EQUALITY` scope texts replace
"through KeyHash"/"through KeyEquality" with the definition names. Regenerate `support-matrix.json`
and `build-manifest.json` with the `make` targets.

The body fingerprint changes because definitions are added. Update the pinned `bodies=` value in
`KernelDescriptorsTest.kernelVersionsArePinned`; no descriptor line of that pin changes. If any
descriptor line changes, an existing body was edited by mistake: revert it.

Alternatives considered:
- *Keep `KeyHash`/`KeyEquality` and make the definitions delegate to them.* Then the inlinable body
  is a call into a non-definition class and change 142 cannot inline the arithmetic. Rejected.
- *A separate `KeyEqualityDefinitions` with its own `equalsInt64` etc.* That is a second
  implementation of `=`, which the "one definition" invariant forbids. Rejected.
- *Make stores and loads definitions too.* A definition returns a primitive and may not call
  instance methods on a segment, so a store would need an artificial return and static wrappers
  around every `MemorySegment.get/set`. Change 105 already renders loads in its loop skeletons.
  Rejected.

### D4. Hash and equality dispatch sites
- **`VectorHashFunctions`**: `computeHash`/`combineHash` take `KeyType` instead of
  `PhysicalTypeId` (callers convert once at operator construction with `KeyType.of`). The per-type
  switch is over `KeyType`; each per-type loop calls the `HashDefinitions` method per selected row.
  `requireKeyLayout` becomes `ValueForm.of(layout) == type.form()` plus the nullable checks it makes
  today; the 11-constant list disappears. The Vector API internal-ID path, its eligibility rule and
  `KernelCoverageTest`'s pin of this file stay as they are.
- **`KeyHashing.hashAt(KeyType type, VectorView view, int position)`** (new, `function.row`): the one
  scalar "hash the value at a position" dispatch (null → `HASH_NULL`). It replaces
  `AggregateWorker.scalarHash` and `KeyHashTest.scalarHash`. It is called per flat key per batch,
  never per row of a batch loop.
- **`VectorKeyEquality.equalsAt`** takes `KeyType`; one switch over it per call; loops call the
  `ComparisonDefinitions.equals*` methods.
- **`HashTable` key equality**: the two sides of a comparison come from different places (a stored
  chunk row or a probe `VectorView`), and one method cannot take either side without an object per
  side. So `HashTable` keeps exactly **one** switch method per side combination (stored–vector,
  vector–vector, stored–stored), and:
  - each arm is one owner load per side plus one `ComparisonDefinitions.equals*` call; no arm
    contains widening, bit reinterpretation or offset arithmetic of its own;
  - the null outcome (both null and `NullKeys.EQUAL`) is computed once in one private helper used
    by all three;
  - the per-key `KeyType[]` is resolved at construction, so no `PhysicalTypeId` is consulted at
    probe time.
  These are per-candidate switches of a chain walk; they are the only per-row type switches left
  in the touched code, and D7 pins them.
- **Hash join**: `HashJoinBuild`/`HashJoinProbe` call `HashDefinitions.hashInternalId`/`combine` and
  `ComparisonDefinitions.equalsInternalId` where they called `KeyHash`/`KeyEquality`, and pass
  `KeyType.INTERNAL_ID`.

### D5. Aggregates
- `AggregateFunction.Value` is replaced by `KeyType` (`MIN`/`MAX` admit `BOOL`, `INT64`, `INT32`,
  `STRING`; every other `KeyType` and every type `KeyType.ofOrNull` rejects throws the same
  `IllegalArgumentException` text as today, so `PhysicalMapper.requireAggregate` diagnostics are
  unchanged). State widths stay: BOOL packed bit, INT64 8, INT32 4, STRING the 16-byte Utf8View plus
  `ByteStore`.
- The per-row `switch (minMax)` in `offer` moves out of the loops: `updateEach`/`updateAll` switch
  once per call on the value type and run one loop per type. `offerStored` and `addValue` follow the
  same rule. Comparisons call `ComparisonDefinitions.lessThan<Type>`/`greaterThan<Type>` (MIN keeps
  the left value on ties, as `better() < 0`/`> 0` does today). `compareToStored` keeps its Utf8View
  decoding, which resolves the stored value to a (segment, offset, length) range: the inline bytes
  inside the state segment, or the out-of-line bytes in the `ByteStore` buffer. It then calls
  `ScalarFunctions.compareBytes`, the same unsigned-byte-then-length order that `<` on strings
  uses, instead of its own `mismatch` loop.
- `AggregateWorker` uses `KeyHashing.hashAt` for flat keys and `KeyType` for unflat ones; its
  DISTINCT hash formula is unchanged.
- `AggregateMerge.applyValue` switches on `ValueForm` once per DISTINCT column, then loops.
- `HashAggregateScan.writeKey` uses the shared chunk gather of D6.

### D6. One chunk gather for join payloads and aggregate keys
`JoinPayloads` becomes the one gather of a hash-table column (key or payload part) into an output
vector, renamed `TableColumnGather` (package-private, processor):
- `write(table, part, form, column, long[] refs, int[] positions, int count, ValueVector out, int
  window)` and `writeFlat(...)` keep today's semantics (reset protocol, string window walk, nulls
  only when the output is nullable, flat single-position writes). `part` selects keys or payloads
  of the chunk (`table.keys(ref)` vs `table.payloads(ref)`).
- `HashAggregateScan.writeKey` calls it with `positions = 0..rows-1`, `window = rows`. Results are
  identical; its copied-bytes count becomes the real width per row (`byteWidth`, 16 for internal
  IDs, string bytes plus 4 per row), the rule `JoinPayloads` already uses. No test pins the old
  `rows * 8`.
- One `switch (form)` per call, then one loop per form; `FIXED_16` is copied like every other
  width (today it throws `IllegalStateException("unsupported fixed width 16")` there, which is an
  internal error, not specified behavior).

### D7. Pinned dispatch sites
A new architecture test in `main/src/test/.../architecture/` (reuse `SwitchScanner`) lists every main-
source `switch` whose selector is a `ValueForm`, a `KeyType`, or — in the touched files — a
`PhysicalTypeId`, a `VectorLayout.Form` or an `int` byte width, by file and enclosing method. It fails
on any site not in its list and on any listed site that no longer exists. The list is the "after"
column below. The touched files are: `HashTable`, `RowBuffer`, `OrderKeys`, `SortRun`, `RunSort`,
`OrderBySink`, `OrderByScan`, `TableColumnGather`, `HashAggregateScan`, `AggregateMerge`,
`AggregateWorker`, `HashJoinBuild`, `HashJoinProbe`, `ResultBatch`, `QueryPrimaryKeyLookup`,
`AggregateFunction`, `VectorHashFunctions`, `VectorKeyEquality`, and every file of `function.row`.

### Switch sites before and after

| Site today | Selector | After |
|---|---|---|
| HashTable:173–184 admission | `VectorLayout.Form` + `INT128` check | `KeyType.ofOrNull` (null → the same `QueryExecutionException.rejected` diagnostic) |
| HashTable:788 `storedKeyEquals` | `PhysicalTypeId`, per row | `KeyType`, per candidate; arms call owner load + equality definition (D4) |
| HashTable:840 `probeKeyEquals` | `PhysicalTypeId`, per row | `KeyType`, per candidate (D4) |
| HashTable:906 `keysEqual` | `PhysicalTypeId`, per entry | `KeyType`, per entry (D4) |
| HashTable:310, :1847 direct-variant checks | `PhysicalTypeId == INTERNAL_ID` | `KeyType == INTERNAL_ID` |
| VectorHashFunctions:136 `hash` | `PhysicalTypeId` | `KeyType`, per column |
| VectorHashFunctions:173 `requireKeyLayout` | `PhysicalTypeId` | removed: `ValueForm.of(layout) == type.form()` |
| VectorKeyEquality:65 `equalsAt` | `PhysicalTypeId` | `KeyType`, per call |
| AggregateWorker:319 `scalarHash` | `PhysicalTypeId` | removed: `KeyHashing.hashAt` (one `KeyType` switch) |
| RowBuffer:166, :251, :264, :327, :445, :507, :629, :834, :902 | `Kind`, `Form` | `ValueForm.of` once per column at construction; one `ValueForm` switch per operation delegating to owners |
| RowBuffer:375, :450 (per row), :509, :837 | `int` width | inside `FixedWidthValues`, one per batch method, before its loop |
| JoinPayloads:106/:108, :143/:145 | `Kind`, `int` width | `TableColumnGather`: one `ValueForm` switch per call |
| HashAggregateScan:326, :369 (per row), :374 (per row) | `Kind`, `int` width | removed: `TableColumnGather` |
| AggregateMerge:148 `applyValue` (per row) | `Kind` | `ValueForm`, per column |
| ResultBatch:221 | `Kind` | `ValueForm` |
| QueryPrimaryKeyLookup:322/:326 | `Form`, `int` width | `ValueForm` → owner single-value copy |
| OrderKeys:68 `KeyKind.of` (if-chain) | `LogicalTypeId` | `OrderKeys.formOf(LogicalTypeId)`: `BOOL→BOOLEAN`, `INT64→FIXED_8`, `DATE→FIXED_4`, `STRING→UTF8`, else `null` (one exhaustive switch over `LogicalTypeId` is not required; an if-chain or switch with every constant is fine, the admission set must stay exactly these four) |
| OrderKeys:178 `encode` | `KeyKind` | `ValueForm`, per key and batch; arms call the owners' order-key encoders, which call `OrderKeyDefinitions` per value |
| AggregateFunction:117 `Value.of`, :99, :366, :482, :525 (per row), :559 | `Value`, `PhysicalTypeId` | `KeyType`; :525 moves out of the row loop (D5) |

### D8. ORDER BY keys
- `OrderKeys.KeyKind` is removed. `OrderKeys` takes `List<ValueForm>`; the encoded widths (BOOL 2,
  INT64 9, DATE 5, STRING 14) come from one method `static int orderKeyBytes(ValueForm)` in
  `OrderKeys` that names every `ValueForm` and throws `IllegalArgumentException` for the forms with
  no order key (`FIXED_1`, `FIXED_2`, `FIXED_16`, `INTERNAL_ID`). Callers that used
  `KeyKind.STRING.width` (RunSort:149) use `orderKeyBytes(UTF8)`; `PhysicalMapper`, the test plans,
  `OrderByBenchmark` and the tests move to `formOf`.
- The encoders move into the owners: `BooleanValues.encodeOrderKeys`,
  `FixedWidthValues.encodeOrderKeys` (`FIXED_8` and `FIXED_4`, signed) and
  `Utf8Values.encodeOrderKeys`, each with the same signature shape as `OrderKeys.encode`'s arms
  today, writing identical bytes.
- `compare`, `compareUnstored`, `isLongString` and `compareBytes` keep their logic; their reads of a
  stored string's start and length use `Utf8Values`.

### D9. Evidence
- Golden byte tests pin what must not move: the encoded ORDER BY key of every form for ascending,
  descending and null; one stored row of every form in a hash-table chunk; and the hash of every key
  type (existing `KeyHashTest` pins).
- Existing allocation-budget tests are the steady-state evidence (they cover append, probe,
  aggregate sink and scan, order-by sink, sort and scan). Add one for `TableColumnGather` over every
  form.
- A bounded smoke JMH run before and after (`OrderByBenchmark`, `HashJoinBenchmark`,
  `AggregateBenchmark`, `VectorIdHashBenchmark`, smoke preset, GC profiler) is recorded in a
  `## Measurements (smoke)` section added to this file. This is a no-regression check, not a
  performance claim.

## Risks / Trade-offs

- [Hidden semantic drift while moving loops, e.g. sign- vs zero-extension of unsigned keys or the
  BOOL packed/byte choice] → the moves are verbatim; the golden byte tests (D9) and the existing
  `HashTableTest`/`HashTableFindOrAppendTest`/`VectorHashFunctionsTest` pins are run after every
  group.
- [C2 no longer inlining the owner accessors in the chunk-gather and chain-walk loops] → the accessors
  are small static methods; the smoke JMH (D9) compares before/after. A regression above noise is a
  stop-and-report, not a silent revert.
- [`equalsString` is `compareBytes == 0`, slower on a length mismatch than `StringKernels.equals`]
  → key equality runs after a full hash match, where lengths almost always agree; no body change in
  this change. If the smoke JMH shows a regression on string-keyed aggregation, report it; changing
  the definition body needs a descriptor version bump and is a separate decision.
- [The pinned-site test is brittle when later changes add sites] → that is its purpose: each later
  type change extends the list visibly, in its own spec delta's review.
- [16-byte payload copy now succeeds in the join and the aggregate key scan] → `INT128` keys are
  still rejected at table construction; only payload copies change from an internal error to the
  copy `RowBuffer` already performs. A test covers it (task 5.3).

## Migration Plan

Not applicable: internal refactor, no persisted state. Each task group leaves the build green.

## Measurements (smoke)

A no-regression check, not a performance claim. Same machine, same JDK, same command for "before"
and "after"; each case has 2 warmup iterations and 3 one-second measurement iterations, so the
error bars are wide and only a regression larger than them is meaningful.

- Machine: 13th Gen Intel Core i5-1335U, 12 hardware threads, 38 GiB RAM, Linux 7.2.11, x86-64,
  JDK 25.0.5 (Temurin), 256-bit preferred Vector API species (AVX2, so the internal-ID vector path
  is enabled).
- Command: `JDK_HOME=/usr/lib/jvm/temurin-25-jdk-amd64 make jmh-smoke
  INCLUDE='OrderByBenchmark|HashJoinBenchmark|AggregateBenchmark|VectorIdHashBenchmark'`
  (preset `smoke`, GC profiler).
- Raw output: `.agents-memory/106/jmh-before.log` (before) and `.agents-memory/106/jmh-after.log`
  (after). The JMH JSON is under `build/perf/`.

| Case | before time/op | before alloc/op | after time/op | after alloc/op |
|---|---|---|---|---|
| `AggregateBenchmark.aggregate` (`q12`) | 552.932 ± 1247.531 us/op | 126321.246 ± 16719.169 B/op | 466.400 ± 919.176 us/op | 126036.426 ± 16477.259 B/op |
| `AggregateBenchmark.aggregate` (`groupedCount`) | 466.643 ± 1539.372 us/op | 167968.167 ± 13036.718 B/op | 402.302 ± 841.350 us/op | 175717.997 ± 8693.448 B/op |
| `HashJoinBenchmark.query9` (`sip=true`, `direct`) | 736.885 ± 2031.157 us/op | 118776.633 ± 20107.320 B/op | 520.908 ± 1326.327 us/op | 118063.589 ± 10732.733 B/op |
| `HashJoinBenchmark.query9` (`sip=true`, `chained`) | 743.838 ± 3318.088 us/op | 118740.933 ± 21628.730 B/op | 551.351 ± 2492.090 us/op | 117965.919 ± 13169.928 B/op |
| `HashJoinBenchmark.query9` (`sip=false`, `direct`) | 661.234 ± 2885.011 us/op | 116780.152 ± 21706.594 B/op | 550.880 ± 1221.157 us/op | 116213.589 ± 8964.764 B/op |
| `HashJoinBenchmark.query9` (`sip=false`, `chained`) | 664.288 ± 2454.098 us/op | 116804.701 ± 23031.931 B/op | 557.830 ± 2203.759 us/op | 116529.252 ± 18919.357 B/op |
| `OrderByBenchmark.orderBy` (`fullSort`) | 150.253 ± 66.994 ms/op | 198788.571 ± 158802.909 B/op | 134.174 ± 29.588 ms/op | 197952.000 ± 133080.957 B/op |
| `OrderByBenchmark.orderBy` (`topTen`) | 9.154 ± 3.781 ms/op | 180138.084 ± 9308.762 B/op | 8.278 ± 4.069 ms/op | 180125.439 ± 4946.352 B/op |
| `VectorIdHashBenchmark.hashBatch` (`tables=1`, `vector=false`) | 4211.881 ± 1396.023 ns/op | 48.040 ± 0.328 B/op | 4053.580 ± 358.922 ns/op | 48.039 ± 0.328 B/op |
| `VectorIdHashBenchmark.hashBatch` (`tables=1`, `vector=true`) | 1827.358 ± 266.990 ns/op | 0.017 ± 0.138 B/op | 1887.323 ± 108.026 ns/op | 0.018 ± 0.144 B/op |
| `VectorIdHashBenchmark.hashBatch` (`tables=3`, `vector=false`) | 3985.738 ± 410.086 ns/op | 48.038 ± 0.321 B/op | 3938.967 ± 680.199 ns/op | 48.038 ± 0.312 B/op |
| `VectorIdHashBenchmark.hashBatch` (`tables=3`, `vector=true`) | 2474.992 ± 825.066 ns/op | 0.023 ± 0.182 B/op | 2398.645 ± 1105.913 ns/op | 0.023 ± 0.197 B/op |

No case is slower or allocates more per operation beyond the "before" error bars. `groupedCount`'s
after allocation (175718 B/op) is numerically above its before value (167968 B/op), but inside the
before error bar (167968 ± 13036) and inside the after one; its time is lower. That is smoke noise,
not a measured regression.
