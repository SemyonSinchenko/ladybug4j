# Design

## Context

See `proposal.md` for motivation. The contract is the `expression/scalar-engine` spec delta.

**Current Ladybug4j state (stages 05–17):**
- `:expression` holds only the stage-02 marker `ExpressionEvaluator`, an empty interface with the `PLACEHOLDER` entry `LBJ-expression-evaluator` (`WORKER_LOCAL`). Its Gradle build declares only `:common`. The edge table (`main/src/test/resources/dependency-edges.json`) allows `expression → common, function`. It may not reach `binder`, `planner`, or `processor`. `processor` may reach `binder` and `expression`.
- **Binder surface.** `BoundExpression` is sealed: `NodeExpression`, `RelExpression`, `PropertyExpression`, `LiteralExpression`, `ScalarFunctionExpression`, and `AggregateFunctionExpression`. Every expression has a `uniqueName`, a `LogicalType`, a `nullable` flag, a `SourceSpan`, and `render()`. Bound types are `{INTERNAL_ID, BOOL, INT64, STRING, DATE}`. The binder rejects OR, XOR, NOT, IS NULL, CASE, parameters, lists, and STARTS/ENDS WITH. It accepts `TO_DATE` only on a constant, which `ConstantFolder` folds into a `DateValue` literal.
- **Functions.** `FunctionOverload` already carries `NullRule`, `Determinism`, `SideEffect`, `ErrorBehavior`, `ScalarImplementation`, `VectorCapability`, and `codegenAbiVersion`. The implemented scalar implementations are the six comparisons, `AND`, `IS_NOT_NULL`, `CONTAINS`, `TO_DATE`, and `AGGREGATE` (COUNT and COUNT_STAR). `function.scalar.ScalarFunctions` and `DateParser.parse(byte[])` are per-value. `function.string.StringKernels` has segment-range `equals`/`contains`/`hash` plus `murmurHash64`, `combineHashScalar`, and `NULL_HASH`. `StringMorselKernels` is the only vector code over `ValueVector`: constant-needle equality and contains.
- **Vector model (stages 05, 15).**
  - `ValueVector` layouts are `BOOLEAN` (bit-packed, LSB-first), `FIXED_WIDTH(n)`, `UTF8`, and `INTERNAL_ID` (SoA uint64 table IDs and offsets).
  - `VectorView` is the per-batch raw view; `openWriteView` and `WritableRegion` form the write protocol.
  - `Validity` has single-bit, range, and count helpers, but no bitmap AND/OR.
  - `NullTracking.mayHaveNulls` is the all-valid fast-path flag.
  - `SelectionVector` forms are `ALL`, `INDEXED`, and `BITMASK`. `SelectionWriter.beginIndexed`/`beginBitmask` refine a selection in place.
  - A flat `DataChunkState` is an `INDEXED([pos])` selection with domain state `FLAT`; there is no `currIdx`.
  - `ResultSet` lives in `:processor`.
- **Cancellation.** There is no shared cancellation token. Existing kernels take cancellation between morsels (`StringMorselKernels.projectMorsels(..., BooleanSupplier cancelled, ...)`).
- **Testing.** `AllocationBudget` (common test fixtures) measures per-thread allocated bytes. `:main`'s test `RowValues` already evaluates bound expressions row by row with `ScalarFunctions`, for `LogicalPlanInterpreter`.

**Native facts at `v0.21.1`** (task 1.1 re-cites each with path and line in `fixtures/native-v47/expression/expression-fixture-manifest.json`):
- **Evaluator families** (`expression_evaluator.h`, `EvaluatorType`): `CASE_ELSE`, `FUNCTION`, `LAMBDA_PARAM`, `LIST_LAMBDA`, `LITERAL`, `PATH`, `NODE_REL` (pattern and undirected rel), and `REFERENCE`.
  - `init` initializes the children, then `resolveResultVector`.
  - `select(sel)` writes the surviving positions into `sel` in place and returns whether any survived.
- **Result state** (`resolveResultStateFromChildren`): the result shares the first unflat child's state. If every child is flat, it gets a fresh flat state of size 1.
- **Function evaluation** (`FunctionExpressionEvaluator`): every child is evaluated, left to right, before `execFunc` or `selectFunc`. There is no short-circuit, so a right-side error surfaces even when the left side is false. Without a select function, select is exec followed by `updateSelectedPos`, which keeps non-null true lanes; all-flat inputs leave `sel` untouched and return the single truth value.
- **Booleans** (`boolean_functions.h`): AND is false if either side is a non-null false, else null if either side is null, else true. Select keeps only `true`.
- **Comparisons** (`binary_function_executor.h`, `comparison_functions.h`):
  - Null on either side gives a null result; on the select path the lane is dropped. A flat null makes every row null.
  - Strings compare with `memcmp` in unsigned byte order, and on an equal prefix the longer string is greater.
  - Internal IDs compare by `tableID`, then `offset`. Dates compare as int32 day counts.
- **IS NOT NULL** (`null_functions.h`): never null.
- **CONTAINS**: the native `Find::operation` has dead branches and an unchecked empty needle. The stage-08 byte-string spec already pins the empty and over-length needle results; this stage reuses those kernels.
- **Date conversion** (`date_t.cpp` `Date::fromCString`): throws `ConversionException` with `Error occurred during parsing date. Given: "<input>". Expected format: (YYYY-MM-DD)`. The unary executor visits selected non-null lanes in selection order, and the first failure aborts the batch.
- **Counts** (`count.cpp`, `count_star.cpp`):
  - `COUNT(*)` adds the multiplicity.
  - `COUNT(x)` adds `multiplicity × countNonNull` over the selection; the result is never null.
  - Distinct inputs skip nulls (`aggregate_hash_table.cpp`).
- **Hashing** (`hash_functions.h`, `vector_hash_functions.cpp`, `processor/result/base_hash_table.cpp:32-48`; task 1.1 corrected the path, the file is not under `processor/operator`):
  - The mixer is `murmurhash64` (nullprogram), `NULL_HASH = UINT64_MAX`, and `combineHashScalar(a, b) = a × 0xbf58476d1ce4e5b9 ^ b`.
  - Integers are sign-extended to uint64 and mixed; bool is mixed as 0 or 1. `DATE` hashes through its physical `int32_t` overload.
  - An internal ID hashes as `mm(offset) ^ mm(tableID)`.
  - Strings hash as 8-byte little-endian blocks plus an always-present zero-extended tail.
  - Keys combine left to right as `combine(prev, keyHash)`.

## Goals / Non-Goals

**Goals:**
- A vector evaluator that is the semantic oracle for stages 19–22: native results, nulls, filter selections, and first errors for every implemented overload.
- Kernels that already have the loop shape stage 21 will fuse: one dispatch per batch, specialized per selection form and flat/unflat combination, and no per-row objects.
- An independent row path, so the vector evaluator itself is checked, not trusted.

**Non-Goals:**
- Physical operators, pipelines, morsels, and the full physical mapper (stage 19). This stage adds only the expression part of the mapper.
- Hash tables, distinct sets, and aggregate state (stages 20 and 22). This stage provides hash, equality, and count *inputs* only.
- OR, XOR, NOT, IS NULL, CASE, arithmetic, casts other than string-to-date, decimals, temporal arithmetic, lists, structs, regex, collation, UDFs, and extensions. The binder rejects all of them, so they stay placeholders.
- Any Vector API path. The scalar engine calls only the stage-08 *scalar* byte kernels, so it stays an oracle for the SIMD paths of stages 08 and 21.

## Decisions

### D1. Module placement

- **`:expression`** (adds the already-allowed `function` Gradle dependency; the edge table is unchanged):
  - the immutable descriptions (D2);
  - the evaluators (D3);
  - the per-batch function kernels (D5);
  - `ExpressionEvaluationException`.
- **`:function`**:
  - `function.KernelDescriptor` and its registry (D7);
  - `function.hash.VectorHashFunctions` and `VectorKeyEquality`;
  - `function.aggregate.CountInputs` (D8);
  - a segment overload of `DateParser.parse`.

  Native keeps hash and count functions in `src/function/hash` and `src/function/aggregate`. They only read `:common` vectors, so `:function` is the native-matching home, and stage 22 sinks in `:processor` can call them.
- **`:processor`**: `ExpressionMapper`, the native `processor/map/expression_mapper.cpp` counterpart, translates `BoundExpression` to descriptions (D4). This is where native puts it, and `processor` is the only module that may see both `binder` and `expression`.
- **`:processor` test fixtures**: `RowReferenceEvaluator` (D9).

*Alternative:* add an `expression → binder` edge so that evaluators consume `BoundExpression` directly. Rejected. Native evaluators do hold binder expressions, but the Java edge table deliberately keeps `expression` below the binder. A small description layer also gives stage 21 a binder-free input, and it costs one mapping pass at prepare time.

### D2. Immutable descriptions

A sealed interface `ExpressionDescription` has one record per native family:

- **`Literal(LogicalTypeId type, Object value, SourceRef source)`.** The value is a primitive box, `Utf8Constant`, or `null`. This is prepare-time data only.
- **`Reference(LogicalTypeId type, DataPos position, SourceRef source)`.**
- **`Function(FunctionOverload overload, KernelDescriptor kernel, List<ExpressionDescription> children, LogicalTypeId type, SourceRef source)`.**
- **`Unsupported(EvaluatorFamily family, SourceRef source)`.** This is the placeholder families' description. Creating an evaluator from it throws `UnsupportedFeatureException` with `LBJ-expression-<family>`.

Supporting types:
- `DataPos(int chunkPosition, int vectorPosition)` mirrors native `DataPos`. It lives in `:expression` because `:expression` cannot see `:processor`, and stage 19 reuses it.
- `SourceRef(SourceSpan-equivalent ints, String renderedText)` is captured once at mapping, so errors can name the expression without the binder.
- `EvaluatorFamily` is an enum mirroring native `EvaluatorType`.

Descriptions are immutable, cache their hash code, and are shared by all workers.

### D3. Worker-local evaluators

```java
public sealed interface ExpressionEvaluator extends AutoCloseable
    permits LiteralExpressionEvaluator, ReferenceExpressionEvaluator, FunctionExpressionEvaluator {
  ValueVector resultVector();
  boolean isResultFlat();
  void evaluate();                    // over the result row domain's current selection
  boolean select(DataChunk chunk);    // refine chunk's selection in place; see D6
  void close();                       // idempotent
}
```

`ExpressionEvaluators.create(ExpressionDescription, List<DataChunk> inputChunks, MemoryGovernor, MemoryScope)` builds the tree. It does the native `init`/`resolveResultVector` work:

- A `Reference` binds to the input vector at its `DataPos`. The chunk list is the `ResultSet.chunks()` of the caller; the evaluator does not take a `ResultSet`, because that type lives in `:processor`.
- A `Literal` owns a one-row flat vector, filled once at creation.
- A `Function` resolves its result state from its children, following native rules:
  - It shares the first unflat child's `DataChunkState`. If every child is flat, it owns a flat one-row state.
  - It rejects two unflat children whose states differ (spec: two unflat domains).
  - It allocates its result vector once, at the shared state's capacity, under the given governor and scope.

Each worker calls `create` on its own chunks. The native `clone()` is therefore unnecessary: the description is the shareable part. Failure during creation closes everything created so far.

### D4. Expression mapping

`ExpressionMapper.map(BoundExpression, Function<String, Optional<DataPos>> inputs)`. The rules, in order:

1. If the expression's unique name resolves to an input, it becomes a `Reference`. Native does the same: an expression already computed into the schema is read, not re-evaluated.
2. A `LiteralExpression` becomes a `Literal`.
3. A `ScalarFunctionExpression` with an implemented overload becomes a `Function`, with its kernel descriptor looked up by `(ScalarImplementation, child physical types)`.
4. Anything else fails:
   - an unresolvable property or node: a planner invariant error naming `render()`;
   - an unimplemented overload: `UnsupportedFeatureException` with the function name and signature;
   - an aggregate expression: a planner invariant error, because aggregates are sink inputs, not scalar expressions; the sink maps the aggregate's child.

Mapping is prepare-time and allocates nothing native.

### D5. Kernels: one dispatch per batch

`FunctionExpressionEvaluator` holds a final `kernel` field, chosen once at creation by a `switch` over the descriptor. It is one small final class per operation family:

| Kernel class | Covers |
|---|---|
| `ComparisonKernels` | the six operators over `BOOL`, `INT64`, `DATE`, `STRING`, and `INTERNAL_ID` |
| `BooleanKernels` | `AND` |
| `NullKernels` | `IS_NOT_NULL` |
| `StringContainsKernel` | `CONTAINS`, through the stage-08 scalar `StringKernels.contains` segment overload |
| `DateCastKernel` | `TO_DATE`, through a new `DateParser.parse(MemorySegment, long, int)` |

Each kernel entry has the shape `(VectorView[] inputs, boolean[] flat, SelectionVector sel, VectorView out)`. For a batch it then:

1. Reads `mayHaveNulls` and the flat positions once.
2. Branches once on:
   - the selection form: `ALL` is a counted loop from `start`; `INDEXED` loops over the int32 position segment; `BITMASK` walks words with `Long.numberOfTrailingZeros`;
   - the flat/unflat combination: a flat operand is hoisted into a local before the loop;
   - the all-valid case.
3. Runs a primitive loop.

The comparison operator is a `switch` hoisted outside the loop, one loop per operator, so there is no per-value dispatch. Validity is computed at selected positions only. For an all-valid batch with no nullable operand, `fillAllValid` publishes validity for the whole window, and per-row bit writes are skipped.

`AND` evaluates its children eagerly, as native does (D6), then combines per row:
- `value = l & r`;
- `valid = (lValid & rValid) | (lValid & !l) | (rValid & !r)`.

These are word-at-a-time over `ALL` selections and per position otherwise. This is the only place the three-valued table lives: a `BooleanAlgebra` helper with `and(long lVal, long lValid, long rVal, long rValid)` word functions, which stage 21 templates reuse.

**String rows.** A string kernel binds the data segment once per batch and reads each selected row's offsets. Unselected rows are never read, which is why spec scenario "unselected garbage" holds. Before the loop, offsets are validated only at selected positions: monotonic per row and inside the data buffer. That check is done once per batch in the same selection-form loop.

*Alternative:* call `ScalarFunctions` per row. Rejected: it is per-value code with boxed tri-state bytes and `Utf8Constant` operands, and it is exactly what the row oracle uses (D9), so the oracle would not be independent.

### D6. Evaluation, select, and error order

**`evaluate()`** evaluates the children left to right, then runs the kernel over the result domain's current selection.

**`select(chunk)`** evaluates the expression, then refines the selection:
- *All-flat result:* return the truth of the single value (valid and true), and leave the selection alone.
- *Unflat result:* write survivors through `chunk.selectionWriter()`.
  - Indexed: `beginIndexed`/`publishIndexed` when the input selection is `ALL` or `INDEXED`.
  - Bitmask: `beginBitmask`/`publishBitmask` when it is `BITMASK`, as `result & valid & currentSelectionWord`, word by word.
  - Return `selectedCount > 0`.
- The chunk must own the result's row domain. Otherwise `select` throws a planner invariant error.

There is no special select kernel per function, because native's specialized select functions are an optimization with the same result as exec plus `updateSelectedPos`. Stage 21 owns the fused versions.

**No short-circuit.** A child is evaluated over the full parent selection even when a sibling has already decided the row. This matches native and makes the error order a pure function of the tree and the selection.

**Errors.** A kernel that can fail (only `DateCastKernel` today) visits selected rows in ascending position order. At the first invalid string it builds `ExpressionEvaluationException` on the failure path only. The exception holds:
- the native message, unchanged (`getMessage()`);
- the `SourceRef` span and rendered text;
- the row position;
- the original `FunctionConversionException` as its cause.

Before rethrowing, the evaluator leaves the result vector's published count at 0. A selection under refinement is never published, because `SelectionWriter` publishes only on success. The caller's input selection therefore stays intact.

### D7. Kernel descriptors

`function.KernelDescriptor` is an immutable record:

```java
record KernelDescriptor(
    ScalarImplementation implementation,
    List<PhysicalTypeId> inputTypes,
    PhysicalTypeId outputType,
    NullRule nullRule,
    ErrorBehavior errorBehavior,
    SideEffect sideEffect,
    VectorCapability capability,
    int costPerRow,          // relative units; comparisons 1, string ops 4, date parse 16
    int kernelVersion,
    int templateAbiVersion,  // FunctionOverload.CODEGEN_ABI_VERSION
    String nativeSource) {}  // e.g. "src/include/function/comparison/comparison_functions.h"
```

`KernelDescriptors.lookup(implementation, inputTypes)` is a fixed table built at class initialization.
- A test checks that every implemented `FunctionOverload` has exactly one descriptor and that the shared facts agree (spec: descriptor coverage).
- A golden test pins `(implementation, types) → kernelVersion`, so a semantic change must bump the version visibly. Stage 21 cache keys include it.
- `nativeSource` is plain data. The full provenance stays in the fixture manifest.

`FunctionRegistry.VERSION` is not bumped, because no overload changes.

### D8. Aggregate inputs

**`CountInputs`:**
- `countStar(SelectionVector sel, long multiplicity)` returns `multiplyExact(sel.selectedCount(), multiplicity)`.
- `countValid(ValueVector v, SelectionVector sel, long multiplicity)` counts valid selected rows. It uses `Validity.countSetBits` for `ALL`, a masked popcount per word for `BITMASK`, and a loop for `INDEXED`. It returns `selectedCount` directly when `mayHaveNulls` is false.
- The multiplicity is supplied by the caller. A sink computes it as `ResultSet.tupleCount` over the other unflat domains times the result-set multiplicity, so a flat counted vector inside a factorized tuple needs no flattening.
- Overflow throws `ArithmeticException` wrapped as a deterministic execution error. `multiplyExact` runs once per batch, not per row.

**`VectorHashFunctions`:**
- `computeHash(PhysicalTypeId keyType, ValueVector key, SelectionVector sel, VectorView hashOut)` writes one uint64 per selected position into a caller-owned `fixedWidth(8)` vector. A null key writes `NULL_HASH`.
- `combineHash(keyType, key, sel, hashInOut)` updates in place with `combine(prev, keyHash)`.
- The string hash calls the stage-08 segment-range `StringKernels.hash`, which is fixture-tested. `murmurHash64` and `combineHashScalar` are reused.

**`VectorKeyEquality.equalsAt(PhysicalTypeId keyType, ValueVector left, MemorySegment leftPositions, ValueVector right, MemorySegment rightPositions, int pairs, boolean nullsEqual, VectorView boolOut)`:**
- Positions are int32 little-endian segments owned by the caller. A stage-22 probe gathers them into reusable scratch.
- One dispatch on the physical type per call.
- Both functions dispatch on `keyType`, not on the layout: a layout cannot tell `INT64` from `DOUBLE` or `INT32` from `UINT32`. A type outside the supported five, or a layout that is not the type's physical layout, is rejected.

### D9. Row reference evaluator

`RowReferenceEvaluator` lives in the `:processor` test fixtures.
- It is promoted from `:main`'s test `RowValues.evaluate`: it takes a `BoundExpression` and a row `Map<String, Object>`, and returns a value object or null.
- It uses `ScalarFunctions`, the per-value `StringKernels.contains` over heap segments of each value's bytes, and `DateParser.parse(byte[])`.
- It never touches `:expression` classes.
- `RowValues` keeps its value classes and delegates evaluation to it, so `LogicalPlanInterpreter` and the differential tests share one row oracle.
- Its first error is defined the same way as in D6: children left to right, and the caller iterates rows in ascending position.

A seeded generator in the same fixtures builds `DataChunk`s and the matching row lists. It covers types, null density, selection forms, flat/unflat, tails, slices with a non-zero base, empty and multibyte strings, and garbage at unselected positions.

Differential tests run 200 seeds per expression shape by default. That is a short seeded budget, as `AGENTS.md` asks. A Gradle system property raises it for maintainer runs; the default never does.

### D10. Native fixtures

`tools/generate-expression-fixtures.py` uses the released `liblbug` `v0.21.1` through `ctypes`, because exact error text matters (stage-11 rule). It:
1. creates an in-memory database with one node table of `INT64`, `DATE`, `STRING`, and `BOOL` columns. The values include nulls, negative numbers, prefix strings, bytes above `0x7F`, empty strings, and date boundaries;
2. runs a fixed query list: each comparison operator per type pair, `AND` over the nine truth combinations, `IS NOT NULL`, `CONTAINS`, `date(<column>)` over valid and invalid strings, `count(x)`/`count(*)`, and internal-ID ordering through `id(n) < id(m)`;
3. records the results and the exact error messages in `fixtures/native-v47/expression/expression-fixture-manifest.json`, with the asset URL and SHA-256.

Hash expectations reuse the stage-08 string hash fixtures. Fixed-width and internal-ID hashes have no Cypher-visible native function at this tag, so task 1.1 records them as values computed from the cited native formula. The manifest marks them `derivedFromSource`, not oracle-captured. The test checks them against an independent straightforward port in the test.

`--check-offline`, which Gradle `check` runs, verifies the manifest and coverage without the oracle. `--check` reruns the oracle.

### D11. Support metadata

`ExpressionContracts` replaces the placeholder with:
- `ExpressionEvaluator`, `IMPLEMENTED`, scope "literal, reference, function evaluators for the stage-12 implemented overloads";
- one `PLACEHOLDER` entry per unsupported family: `CASE_ELSE`, `PATH`, `NODE_REL`, `LAMBDA_PARAM`, `LIST_LAMBDA`;
- one entry for each further public type, as `ContractCoverage` requires.

The public surface is kept to the descriptions, the factory, the evaluator interface, `DataPos`, `SourceRef`, `EvaluatorFamily`, and the exception. The kernels are package-private.

`FunctionContracts` gains `KernelDescriptor`, `VectorHashFunctions`, `VectorKeyEquality`, and `CountInputs`. `ProcessorContracts` gains `ExpressionMapper`. `OwnershipMetadataTest`, the placeholder audit, `docs/architecture-map.md`, `support-matrix.json`, and `build-manifest.json` are updated in the same change.

## Implementation notes

Recorded during implementation; each keeps the decision's intent.

- **Module reach.** `:processor` may not depend on `:parser`, so it cannot read `SourceSpan`. `BoundExpression` gained four primitive span accessors (`spanStartOffset`, `spanEndOffset`, `spanLine`, `spanColumn`) for `ExpressionMapper`. Tests that construct or bind `BoundExpression`s (the mapper, differential, and benchmark-coverage tests) live in `:main`; `:processor` test fixtures hold `RowReferenceEvaluator` and the seeded `RandomBatch` generator, as D9 says.
- **Row value classes.** The value records moved from `:main`'s `RowValues` into `RowReferenceEvaluator` (`Str`, `Date`), and the test-local internal-ID record was replaced by `common.compat.InternalId`, so the oracle and the interpreter share one set of value classes. `RowValues` now only delegates.
- **First error in the row oracle.** `RowReferenceEvaluator.evaluateBatch` evaluates node by node in post-order, each over every row, which is the order D6 defines; plain row-by-row iteration would report a later child's earlier row first.
- **Placeholder families.** `ContractCoverage` requires every support entry to name a public type, so each placeholder family has a small public rejection class named after its native evaluator (`CaseExpressionEvaluator`, `PathExpressionEvaluator`, `PatternExpressionEvaluator`, `LambdaParamEvaluator`, `ListLambdaEvaluator`).
- **Planner invariant errors in `:expression`.** `:expression` cannot see `PlannerInvariantException`; evaluator creation and `select` raise `IllegalStateException` with a "planner invariant violated" message. `ExpressionMapper` in `:processor` uses `PlannerInvariantException`.
- **Descriptions** are final classes, not records, because a record cannot cache its hash code.
- **Comparison kernels.** The operator becomes a three-bit mask of accepted orders, and a flat operand is read at its fixed row; operands are not swapped with a mirrored operator. Dispatch on physical type and selection form still happens once per batch.
- **Operand state.** Kernels read each input through a worker-local `Operand` shell rebound once per batch, instead of copying every segment into final locals. The input row is `(position & rowMask) | fixedRow`, which is branch-free, so per-row code does not test flatness. The loop body writes only native memory, never the shell's fields, so the JIT can hoist the field loads. Copying into locals would multiply the parameters of every per-type helper; stage 21's generated stages bind locals instead. `VectorHashFunctions`, which has one input, uses locals.
- **Sliced windows.** A `ValueVector.slice` cannot be inserted into a chunk (its capacity differs from the chunk's), so tests exercise non-zero window bases through `setBaseAndCount` on chunk vectors, which every view-based kernel reads the same way.
- **Common additions.** `SelectionVector.lastPosition()` checks a selection against a batch's rows once; `Validity.loadWord` loads 64 unaligned bitmap bits for word-at-a-time `AND`, bitmask filters, and bitmask counts.
- **Untyped `NULL` literals** take the overload's parameter type at mapping, so the kernel lookup sees the overload's physical types.

## Risks / Trade-offs

- [Eager AND evaluation does wasted work on rows already decided false.] → It is native behaviour and fixes the error order. Filter pushdown already splits conjuncts into separate filters. Stage 21 may skip work only where the descriptor proves the skipped child has `ErrorBehavior.NEVER` and no side effect.
- [Per-selection-form × flat/unflat × type specialization multiplies loop bodies.] → Specialization is written once per operation family as small private loops, not per operator. A flat operand is read at its fixed row through a branch-free row mapping, so one loop covers unflat-flat, flat-unflat, and unflat-unflat. The 1:1 differential tests cover every combination.
- [The row oracle and the vector kernels share leaf byte helpers (`compareBytes`, `StringKernels.contains`, the `DateParser` core).] → Those leaves are already pinned by stage-08 and stage-12 native fixtures, and this stage's fixtures check the vector path against native directly. Everything above the leaves is independent.
- [Fixed-width and internal-ID hash values are source-derived, not oracle-captured.] → The manifest says so explicitly, and stage 22's distinct and group results are compared with native end to end.
- [String offset validation at selected positions costs a pass per batch.] → It is folded into the kernel's own selection loop, one comparison per row, and is required by the bounds rules.

## Migration Plan

Not applicable. Callers and tests are updated in the same change:
- the empty `ExpressionEvaluator` marker gains a body;
- `:main`'s `RowValues` delegates to the promoted row evaluator;
- `LogicalPlanInterpreter` results stay unchanged, which the stage-13 and stage-17 tests pin.
