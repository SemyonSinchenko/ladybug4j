# Design

## Context

See proposal.md for motivation and the declared function tranche. Change 108 is
archived at `archive/2026-11-04-108-add-nested-value-vectors`; no later change is
required. Inspection on 2026-11-04 established these starting points:

- `LogicalType` and `catalog.LogicalTypeFrame` preserve parameterized types.
  `StorageMetadata.ColumnChunkData.listData()` contains `sizeChunk`, `dataChunk`,
  `offsetChunk` in native serialization order. `StorageMetadataReader` already
  validates nested metadata. `Column` still opens only scalar execution forms;
  `NodeTable.scanVectorLayouts` delegates to `Column.layoutOf`.
- `NestedVectors.layoutOf`, LIST/FIXED_LIST `ValueVector` children, independent
  child domains, recursive pool lifetime and bounded views already exist.
  `function.row.NestedValues` owns structural copy, comparison, hash and equality;
  `KeyShape` resolves complete schemas. `RowBuffer`, result collection, hash keys
  and sort payloads already use this machinery. Do not rebuild them.
- `Transformer` rejects list operators, list literals and lambda arguments.
  `ExpressionBinder` tests `TypeSupport.QUERY`, and `FunctionRegistry.comparison`
  derives implementation admission from the contract rows. Raising the parent
  rows therefore needs recursive admission and descriptor updates together.
  `ListLambdaEvaluator` is currently a placeholder.
- `KernelDescriptor`, `KernelMethod`, `KernelEmitter`, the build-time
  `InterpreterKernelGenerator`, and the independent row reference evaluator
  implement the change 105 single-source rule. Their existing ABI supports
  scalar leaves, not schema-resolved list operands or variable-child outputs.
- `ResultBatch`/`ResultStreamReader` already carry complete types and recursively
  export internal list and fixed-size-list results. Nested strings use int32
  UTF-8 offsets; top-level scalar strings use large_utf8. Preserve both.

Native checkout was verified at tag `v0.22.1`. Evidence read here:
`src/storage/table/list_column.cpp` (size UINT32, end offset UINT64, start=end-size,
consecutive fast path and nonconsecutive gather path), `list_chunk_data.cpp`,
`src/function/list/list_creation.cpp`, `list_extract_function.cpp`,
`list_slice_function.cpp`, `list_contains_function.cpp`, `list_position_function.cpp`,
`list_concat_function.cpp`, `list_append_function.cpp`, `list_range_function.cpp`,
`list_filter.cpp`, `list_transform.cpp`, `src/function/array/array_value.cpp`,
`src/include/function/list/functions/list_extract_function.h`, both
`vector_list_functions.h` and `vector_array_functions.h`,
`src/parser/transform/transform_expression.cpp`, and `scripts/antlr4/Cypher.g4`.
Existing fixture provenance includes `contract-types-native-facts.md` and the
`typed-decl-db` catalog fixture. That fixture proves declarations/metadata, not
the full new decode coverage; add committed decode evidence.

## Goals / Non-Goals

**Goals:** connect the existing nested foundation to native node scans and a
precise Q1 function subset, keep complete schemas through every boundary, and
make child growth, cancellation, allocation and error order observable in tests.

**Non-Goals:** the proposal lists excluded functions and later capabilities.
No new nested ORDER BY encoding, general runtime cast system, new scalar query
type, second value hierarchy, SIMD flavor, spill system or dependency is needed.
Structural support for other nested shapes from 108 remains available internally.

## Decisions

### D1. Contract authorization and separate admission dimensions

The operator accepted finding F1 on 2026-11-04: only LIST and ARRAY change from
NONE to QUERY with provenance `109`, and only the Types.java entry of
`contract.sha256` is regenerated. `Limits`, `NativeFormat`, other type rows and
HUMAN_OWNED stay unchanged. The proposal and contract delta preserve this approval
in committed planning state for the implementer.

Resolve three dimensions independently, once per schema: readable storage,
query-admitted descendants, and key/comparison admissibility. Query descendants
are LIST/ARRAY and existing QUERY leaves: BOOL, INT64, DATE, STRING, INTERNAL_ID.
Native scans may also decode existing scan-capable fixed-width leaves, without
making their containing types legal query inputs. Existing RESULT-only leaf
restrictions also remain intact. Reject STRUCT/MAP/UNION, graph and extension
descendants at admission; do not let the parent's QUERY row bypass these checks.
Use the existing KeyShape/KeyType boundary for keys; do not infer nested schemas
from physical IDs. Keep MIN/MAX and ORDER BY key admission explicit.

Alternative: make every type underneath a QUERY parent queryable. Rejected:
it would implement parts of later scalar and nested changes implicitly.

### D2. Recursive native reader over existing page decode

Add a small storage-local nested column reader alongside `Column`, or make its
existing dispatch handle a resolved nested plan. Keep existing scalar codecs,
page pins, string dictionaries, scan metrics and governor as the leaf path.
Thread complete layouts through `NodeTableScanState` and reusable scan output;
relationships are not a new scan surface in this tranche.

Open validates all projected descendant metadata before reading pages. Resolve
each native parent segment's own size, end-offset, null and child chunks.
Decode parent nulls and size/end offsets into reusable primitive/off-heap scratch,
preflight referenced ranges and all output descendant counts before copying the
morsel. Use unsigned-aware checked arithmetic; never narrow UINT64 until bounded.
Native start is end-size, not the previous parent's end. Valid native ranges can
be nonconsecutive or nonmonotonic after checkpoint updates. A consecutive run can
decode in bulk; other runs gather in selected parent order. Arrow output always
has canonical base-zero monotonic int32 offsets. Null lists append no elements;
null fixed-size arrays reserve their fixed slots safely without reading absent
native payload. Validate each non-null array's size against its declaration.

Walk nested schema nodes with depth-bounded setup metadata and reusable traversal
scratch; dispatch per node or range, not per element. Shared NestedValues copies
are suitable for execution-buffer movement; storage still owns page decoding.
Avoid staging full child columns or Java list values. Large list ranges run in
bounded child batches with cancellation checks, grow output geometrically under
the database budget, and fail with a managed error if Arrow counts or the budget
cannot represent one value. Growth is permitted when capacity increases, not
on every stable-capacity batch. Count all descendant copies with existing reasons.

Alternative: reject nonmonotonic native offsets or alias native pages as Arrow
lists. Rejected: native range semantics differ, and native pages do not provide
the output layout or independent result lifetime.

### D3. Exact function and syntax tranche

Implement the following families, using native definitions for aliases, overload
order, arity, null wrappers and child-type bind functions. An ARRAY-prefixed alias
does not imply that native accepts a fixed-size ARRAY argument for every overload.

| Family | Names in this tranche | Binding/result rule |
|---|---|---|
| Construction | LIST_CREATION, ARRAY_VALUE | Common admitted child type; LIST or ARRAY with argument-count size |
| Length | SIZE, CARDINALITY | Native LIST/ARRAY overloads return INT64; other existing overloads retain their current support |
| Extraction | LIST_EXTRACT, LIST_ELEMENT | Native LIST/ARRAY overloads return the complete child type |
| Slice | LIST_SLICE, ARRAY_SLICE | Native LIST/ARRAY overloads return LIST(child) |
| Membership | LIST_CONTAINS, LIST_HAS, ARRAY_CONTAINS, ARRAY_HAS | Native LIST+element overloads, BOOL result |
| Position | LIST_POSITION, LIST_INDEXOF, ARRAY_POSITION, ARRAY_INDEXOF | Native first-match 1-based position, zero if absent |
| Concatenate | LIST_CONCAT, LIST_CAT, ARRAY_CONCAT, ARRAY_CAT | Native LIST operands and complete child resolution |
| Append | LIST_APPEND, ARRAY_APPEND, ARRAY_PUSH_BACK | Native LIST+element resolution and null rules |
| Prepend | LIST_PREPEND, ARRAY_PREPEND, ARRAY_PUSH_FRONT | Preserve native argument order and child resolution |
| Reverse | LIST_REVERSE | Preserve native child type and element nulls |
| Range | RANGE(INT64,INT64[,INT64]) | Inclusive endpoint; default step 1; zero step is a native error |
| Lambda | LIST_TRANSFORM, LIST_FILTER | LIST input; result child is body type or original child respectively |
| Comparison | six existing comparison operators | Identical complete shapes; existing nested semantics over admitted leaves |

LIST_CREATION defaults untyped empty/all-null children to INT64 as native does.
Resolve contextual empty lists and nulls with each native bind function, rather
than globally assigning an unrelated type. ARRAY_VALUE has its own native
inference (all-ANY defaults to STRING). Respect the existing positive fixed-size
layout constraint: a zero-size ARRAY request remains a deterministic unsupported
case without changing the human-owned limits or pretending it is an empty LIST.
Do not implement general numeric/string runtime casts to make mixed constructors
work; retain the existing unsupported-cast boundary when one is required.

List literal holes become NULL arguments. Indexing and slices lower to native
function names and defaults, including both ':' and '..'. IN reverses source
operands to LIST_CONTAINS(list, element). Preserve native raw names/spans.
The pinned grammar has no `[x IN xs | expr]` comprehension. LIST_TRANSFORM/FILTER
provide the native lambda surface; no grammar extension is needed. Leave
quantifiers and LIST_REDUCE unsupported, and do not add their AST transformation
unless needed solely to preserve an existing unsupported diagnostic.

Tests pin extraction at positive/negative/zero/out-of-range indices, inclusive
slices with clamping and reversal, membership's null-element behavior, constructor
null rules, and aliases. IN with no matching non-null element is false even when
the list contains nulls; a null search argument or null parent propagates.
Use checked integer range sizing to avoid native arithmetic hazards, retaining
native values for representable ranges and managed bounds failures otherwise.

### D4. Lambda binding and bounded child orchestration

Represent parsed/bound lambdas as immutable metadata, not query text. Add only
the needed closed AST variants and update exhaustive dispatch. Save/restore the
binder scope transactionally, bind parameters to child types, retain parent
captures as parent-domain references, and check native lambda parameter arity.
Reject a parameter name already in scope, as native does (decision I3); a
failure must also restore scope. Existing
unsupported expressions inside a body retain their own diagnostic.

Replace the ListLambdaEvaluator placeholder for transform/filter with worker-local
child-batch orchestration over the existing vector hierarchy. Reuse parameter
views, parent-position mapping, output cursors and selection scratch. A single
parent list may span several child batches. Captures broadcast from each owning
parent, not from one batch-global row. Do not publish output until all required
children have succeeded. Null/empty parents, constant bodies, nested lambdas and
tail slices need explicit tests. Define first error by expression evaluation
order, then selected parent/element traversal order, with parent row and source
context. No short-circuit optimization may suppress a required child error.

Alternative: Java streams or a per-element boxed lambda interpreter. Rejected:
per-element allocation and a second semantic engine.

### D5. Structural kernel ABI and single-source operations

Extend descriptor/emitter operand preparation to resolve complete nested layouts
once at evaluator setup. Use a worker-local borrowed structural-access context
holding bounded views, schema-resolved shared operations and reusable cursors;
per-value calls pass that context plus primitive input/output positions. Context
types must be accessible from generated code, have explicit borrow-only lifetime,
and never escape the call into generated class fields or caches. Do not pass an
owning ValueVector or an allocated value wrapper per row.

Each operation has one checked definition method in function.kernel. It can call
qualified structural helpers for range copying, comparison or output append;
helpers compose NestedValues and the existing scalar definition owners. Generate
selected-row loops using the existing generator; do not add handwritten
per-operation batch evaluators. Extend definition extraction, type checking,
fingerprint/version pins and row reference dispatch for the new ABI. Error sinks
and companion methods carry native value errors; size/memory failure is caught at
the structural boundary and cannot leak partial publication. Preflight capacity
before raw write loops. Null-aware construction/append need explicit descriptor
rules, not a blanket propagating rule that drops null elements.

Variable-child construction/traversal and lambda domain switching are initially
unfusable: their descriptor names the precise missing child-domain/output-cursor
ABI support. They still run complete build-time generated kernels, and their
scalar body/capture subregions remain eligible for fusion. Leaf predicates in
lambdas use the same kernels as ordinary predicates. If a fixed structural
operation is safely fusable, inline its extracted body through the same emitter;
otherwise record its specific ABI reason. Keep scalar behavior and tier-switch
boundaries unchanged, and include complete semantic type parameters in any key
for code that specializes on them. No broad 'all nested operations bypass the
kernel contract' exception is allowed.

### D6. Query keys, publication and metadata

Connect existing NestedValues equality/hash/comparison to the new expression
definitions. Grouping and DISTINCT use complete KeyShape and existing null keys
policy; COUNT/COUNT(DISTINCT) accept admitted shapes without introducing a new
aggregate family. Update aggregate registry admission carefully: changing QUERY
must not accidentally enable nested SUM/AVG/MIN/MAX. Keep nested ORDER BY keys
unsupported while passing nested payloads through existing sort materialization.

Use existing recursive result collection and Arrow publication. Result
materialization canonicalizes selected/sliced data once and counts it. Export
borrows parent/child result buffers, never mapped pages, without a list-specific
copy. Maintain nested UTF8 mapping, bit-packed child Booleans and recursive
validity tails. Full types flow to public QueryResult metadata; no ID-only export
inference is sufficient. Stress actual query-produced arrays through the Python
bridge, including post-database-close reads, foreign-thread release, GC and exit.

Update registry scopes and generated support metadata together. Expose LIST/ARRAY
Q1/A0 only for admitted shapes and implemented functions, with unsupported
descendants and unlisted operations explicit. The A0 delta also preserves the
already implemented INT128 mapping in its enumerated scenario; it creates no new
INT128 operation. No human README/docs changes or compatibility notes are needed.

### D7. Evidence and verification

Extend the committed native-v49 fixture generator/manifests using the released
v0.22.1 Linux x86-64 oracle, record its URL, SHA-256, reported version and exact
generator commands. Prefer a dedicated list-scan fixture over inflating the
declaration fixture. Include native update/checkpoint generation to exercise
nonconsecutive child ranges; record actual range metadata and scan expectations.
Also cover null/empty/long values, nested LIST/ARRAY, arrays with null elements,
Boolean/date/string leaves, scan-only numeric leaves, multiple segments/groups
and selected ranges. Derive negative range/size/offset fixtures reproducibly from
those files. Format facts go into fixture provenance, not scratch references.

Semantic tests use in-memory sources, hand-derived pinned-source expectations and
seeded differential tests. Native captures are for storage and a small end-to-end
suite; use released liblbug for exact diagnostic questions. No `check` test starts
native code or requires the upstream checkout. Add ThreadMXBean allocation tests
for scans, kernels and lambdas, measuring parent and child size independently,
plus memory-denial/cancellation and recursive release tests. No performance win
is claimed and no new SIMD kernel is proposed, so no new benchmark gate or kernel
decision record is necessary.

## Risks / Trade-offs

- Parent QUERY flags can over-admit descendants or aggregates → separate recursive
  admission and negative binder/registry tests before wiring execution.
- End offsets resemble Arrow offsets but have different semantics → retain native
  size/end interpretation, fixture-test nonconsecutive ranges, canonicalize once.
- Child counts dwarf parent counts → checked counts, governed growth, bounded
  cancellation intervals and stable-capacity allocation tests.
- ABI work can duplicate the kernel engine → one definition and generated loop
  path, fingerprint checks, row reference independence and tier differential tests.
- Native functions have different null and inference rules → per-family bind/null
  metadata and source-derived tests rather than one generic list rule.
- Failed child work can retain output or corrupt a reusable cursor → transactional
  publication, reset-after-failure tests and exact-once cleanup assertions.

## Implementation Decisions

Recorded during implementation (2026-11-04); the measurements and native facts behind them come
from the released `v0.22.1` oracle and the committed fixtures named here.

- **I1. Contract.** Only the LIST and ARRAY rows changed (QUERY, `109`) and only the `Types.java`
  line of `contract.sha256`. Per-schema admission lives in `common.types.TypeAdmission`
  (query, storage); keys keep `function.row.KeyShape`. Ordered comparisons over lists require
  `KeyShape.orderable()`, whose leaves are BOOL, INT64, DATE, STRING and INTERNAL_ID; an
  INTERNAL_ID leaf orders through the scalar `ComparisonDefinitions` ID comparison, and its
  list's NULL elements are typed-null ID literals.
- **I2. Bind-time folding of list constants.** As native `foldExpression` does through
  `ExpressionEvaluatorUtils::evaluateConstantExpression`, a constant involving list values folds
  at bind through the execution engine itself: the binder calls a `binder.ConstantEvaluator`,
  whose production implementation `processor.ConstantExpressionEvaluator` maps the constant with
  `ExpressionMapper` and runs the generated kernels once under a child governor of the database
  budget that `Connection.prepare` opens only when needed. A failure is a `BinderException` with
  the native message, so `RETURN [1][0]` and `RETURN false AND ([1][0] = 1)` fail at prepare.
  A scalar result becomes a literal; a list result has no literal form here, so the expression
  stays as bound but consumes the folded literal's unique-name ID, keeping later unique names
  native. The scalar `ConstantFolder` keeps folding constants without list values. The native
  rules that read folded list literals (`isEmptyList`, `Value::allowTypeChange`, `compatible`,
  static literal casts) are emulated on constant constructors in `ListFunctionBinder`.
- **I3. Lambda scope follows native.** Native `Binder::createVariable` rejects a lambda variable
  whose name is already in scope (`Binder exception: Variable x already exists.`), including a
  nested lambda reusing its parent's variable; the binder does the same and the corpus pins it.
  The maintainer accepted this resolution (2026-11-04); the binder delta's former "Nested
  shadowing" scenario now requires the native rejection. Multi-variable lambdas `(x, y) -> ...` bind every variable to the element, as
  native does.
- **I4. Structural kernel ABI.** Definitions in `function.kernel.ListDefinitions` take borrowed
  `ValueAccess` operands plus primitive rows, and for structural outputs the batch's `ListWriter`
  or `ValueWriter` and the output position; variable-arity construction takes `ArgumentAccess`;
  list comparisons and nested element searches take a `NestedComparator` over the complete
  `KeyShape`. Every definition is one statement over `ListKernels`, which composes
  `NestedValues` (new element-level append/write entry points) and the scalar
  `ComparisonDefinitions`. Descriptors exist per list form and element physical type, carry
  `VectorCapability.STRUCTURAL`, the new `NullRule.NEVER_NULL` for constructors and
  `ErrorBehavior.RUNTIME` for extraction and ranges, and each names its fusion boundary;
  `StageIRBuilder` lowers them to UNSUPPORTED nodes that keep the descriptor, so EXPLAIN reports
  the specific reason and the region runs its build-time generated kernels while other regions
  still compile. `FunctionConversionException` became `FunctionValueException` with a
  conversion/runtime kind for native `Runtime exception:` messages.
- **I5. Casts and unimplemented overloads.** A list or array argument a function takes only as
  `LIST` (ARRAY_CONTAINS over an ARRAY, for example) needs native's runtime ARRAY->LIST cast and
  fails with the unsupported-cast diagnostic (non-goal: casts beyond the scalar rules).
  `LIST_POSITION` with an untyped NULL element is unsupported because native reaches an internal
  assertion (`type_utils.h` UNREACHABLE_CODE). `SIZE(NULL)` resolves to the unimplemented STRING
  overload, as native's matching does.
- **I6. Ranges.** Sizes are exact unsigned arithmetic; a range of more than the vector capacity
  limit fails with a managed `Runtime exception: range(...)`. Native computes the size in
  floating point and returns `[]` for `range(0, 9223372036854775807)`.
- **I7. Lambdas.** `ListLambdaEvaluator` gathers selected parents' elements into child batches of
  2048 rows; every unflat parent reference and every enclosing lambda variable the body reads is
  copied per element into the child domain, so captures broadcast from each element's own
  parent. The result's row domain is the first unflat among the list and the captures. Body
  errors follow the expression-order protocol per child batch: the first body node that fails on
  any element of the batch reports its lowest failing element, with that node's source and the
  element's parent row; the row reference evaluator reproduces the protocol over the same 2048
  element batches. Cancellation is checked before every child batch. Element movement and child
  domain fills record their copied bytes as `CopyReason.RESULT` once per batch; synthesized range
  values are not copies.
- **I8. Native list scans.** `storage.ListColumn` opens per segment the parent null chunk, the
  UINT32 size and UINT64 end-offset chunks, and the element column (recursively). Before any
  payload write it validates the whole morsel recursively: every referenced range at every
  nesting depth (unsigned end inside the segment's children, `size <= end`, array size, the
  running per-depth element total), the dictionary indexes and offsets of string elements, and
  the morsel's total string bytes after the output string domain's current bytes against the
  int32 UTF-8 offset limit, decoding only into scratch, so nested sizes, ends and string offsets are decoded twice. A
  corrupt nested range late in the morsel then fails with zero copied bytes. Every element range
  decodes in steps of at most 2048 elements with a cancellation check before each step,
  including zero-page constant codecs. It merges consecutive native ranges into one decode and decodes the others
  in row order, and writes canonical offsets. Arrays of fixed-width elements decode through one
  write view per batch; arrays of string or list elements decode packed and are spread in place
  to their slots, because native stores no elements for a null array. Fixture facts
  (`fixtures/native-v49/provenance/list-columns-wire-facts.md`): v0.22.1 checkpoints rewrite and
  compact every segment holding an updated row, so non-monotonic ranges were not producible; the
  committed `scan-list-db` has one shifted range (`lb` row 0 starts at 9461) and `li` spans three
  child segments. The gather path is exercised by semi-masked scans.
- **I9. Results and export.** Complete types flow through `ExpressionDescription`, the processor
  layouts, `ResultCollector.withTypes`, and `PhysicalPlan.columnLogicalTypes`; prepare-time export
  checks complete types. The support matrix claims A0 for LIST (`+l`) and ARRAY (`+w:<size>`)
  over query-admitted shapes.
