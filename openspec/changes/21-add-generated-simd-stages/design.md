# Design

## Context

See `proposal.md` for motivation and `specs/codegen/query-specific-simd/spec.md` for the behavior contract. This document records how stage IR is built and lowered, the stage ABI, the processor seam, caching, compilation policy, and the evidence plan.

**Current Ladybug4j state (stages 01–20):**
- `:codegen` holds two placeholder contracts: an empty `StageIR` interface and `CompiledStage.execute(ValueVector, DataChunk, ResultSet)`. Both are `PLACEHOLDER` entries in `CodegenContracts`. The module depends on `:common` and `:processor` only (`main/src/test/resources/dependency-edges.json`). `DependencyScanner` already forbids `codegen/generated/` classes from referencing storage or memory-adapter internals.
- `PhysicalMapper.expressionStages` already cuts every pipeline into `ExpressionStageRegion(operatorIds, inputs, outputs)`: maximal runs of adjacent `Filter`/`Projection`. `NodeLabelFilter`, extends, flattens, limits, sources, joins, and sinks end a region. `PhysicalPlan.explain()` prints the regions.
- `Filter` and `Projection` each create one scalar `ExpressionEvaluator` tree per worker (`ExpressionEvaluators.create`) and call `select`/`evaluate` once per batch. `Filter.predicate()` and `Projection.computed()` are package-private.
- Implemented scalar kernels (`function.KernelDescriptors`): the six comparisons over `BOOL`, `INT64`, `INT32` (incl. `DATE`), `STRING`, and `INTERNAL_ID`; three-valued `AND`; `IS_NOT_NULL`; `CONTAINS`; and `TO_DATE` (`STRING → INT32`, the only fallible kernel, `ErrorBehavior.CONVERSION`). Each `KernelDescriptor` carries null rule, error behavior, side effect, `VectorCapability` (`PRIMITIVE_LANES`, `BYTE_STRING_KERNEL`, `SCALAR_ONLY`), cost, `kernelVersion`, and `templateAbiVersion`. There is no arithmetic, `OR`, or `NOT`.
- Scalar semantics to reproduce: children evaluated eagerly left to right over the parent's selection; first error at the lowest selected position; a filter keeps valid-and-true rows, refining in place through `SelectionWriter` (a bitmask stays a bitmask, any other input becomes `INDEXED`); a flat predicate passes or drops the whole batch; on failure the result is reset and the selection is unchanged.
- Stage-08 string kernels (`AsciiVectorKernels`, `StringKernels`, `StringKernelPolicy`, `StringMorselKernels`, `Utf8ConstantPool`) exist and are tested, but no runtime path calls the vector kernels yet. `CONTAINS` on the scalar path calls `StringKernels.contains`.
- `common.vector.VectorView` is the stage-15 validated batch view: checks once per batch, then exposes raw `data()`, `validity()`, `offsets()`, `tableIds()`, and `idOffsets()` segments. Its Javadoc forbids keeping it in generated or global state.
- There is no Cypher `EXPLAIN`; the parser rejects it with `UnsupportedSyntax.EXPLAIN`. Explain is an API: `PreparedStatement.explain()` → `PhysicalPlan.explain()`.
- Janino 3.1.12 is pinned in `gradle/libs.versions.toml` and used only by `:spike`. `JaninoCompiledStageTest` proved that a Janino-compiled class using raw `VectorSpecies`/`FloatVector` operates on bounded segments under the production flags.
- The benchmark predicates are string `=`/`<>` against literals, `CONTAINS` against literals, `INT64 >`, `DATE >` against `DATE("…")`, `IS NOT NULL`, and `AND`. Computed projections are rare; most `RETURN` items are references or aggregates (stage 22).

## Goals / Non-Goals

**Goals:**
- Replace the per-operator evaluator trees of an eligible region with one generated class per region shape, executed per batch with no per-row dispatch.
- Keep the scalar evaluators as the oracle and the only fallback, selected per region and fixed per execution.
- Make every generated decision inspectable: classification, partition, species, path, cache, and fallback reason.

**Non-Goals:**
- Generating sources, CSR expansion, index probes, hash-table build/probe/chain walks, aggregation, sort, or sinks. Those stay operators (stage-20 D8).
- Fusing across a region boundary, for example probe-key hashing into the preceding filter region. The vector hash path in D13 is a precompiled kernel behind the existing hash contract, not a generated block.
- New scalar functions. Stage 21 generates only kernels the scalar engine implements; arithmetic, `OR`, and `NOT` remain unmapped until a scalar kernel exists.
- Cypher `EXPLAIN` syntax (D11) and asynchronous background compilation (D10).
- A javac or bytecode-generation backend. The compiler sits behind one class (D7) so it could be replaced later without changing stage IR.

## Decisions

### D1. Module wiring and the processor seam

`:codegen` gains edges to `:expression` and `:function` (it reads `ExpressionDescription`, `KernelDescriptor`, and the string/date helpers). `:processor` must not depend on `:codegen`, so the processor owns one small interface, the only new boundary:

```java
// processor
public interface RegionStage {
  OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input);
}
public record StageBindings(Map<Integer, RegionStage> byFirstOperatorId) { ... }
```

- `ExpressionStageRegion` becomes the public, self-contained description of a region: it gains its ordered steps (`Filter(predicate, rowDomain)` or `Project(computed)`) plus the output scope each filter uses for row counting. Codegen reads regions only through this record and `ResultSetDescriptor`; `Filter`/`Projection` internals stay package-private.
- `ExecutionContext` carries one `StageBindings` for the execution. `Task.runWorker` builds the operator chain as today; when it reaches the first operator of a bound region, it calls the binding's `createLocalState` with the region's input state and skips the region's remaining operators. An unbound region uses the existing operator local states.
- `:main` owns the `CodegenBackend` instance (one per `Database`) and attaches bindings in `Connection.execute` (D10).

*Alternative:* let `:codegen` replace `Filter`/`Projection` prototypes inside `PhysicalPlan`. Rejected: the plan is immutable and shared across executions and explain text must not change (spec: lowering after mapping).

### D2. Stage IR shape

`StageIR` becomes a final immutable class (the interface is replaced; it has one implementation):

- **Inputs:** one `Column` per `(DataPos)` read, with physical type, nullability, encoding (`PLAIN`; `FLAT` for a vector in a flat or single-state chunk), and row domain (chunk index). Plan schemas record no nullability, so every column is nullable; a batch whose vector reports no nulls takes the null-free path at run time without a different class.
- **Nodes:** an SSA list in scalar post-order. A node is `(id, op, inputIds, kernelDescriptor, type, nullable, domain, fallible, sideEffect, sourceRef, lastUse)`. Ops: `LITERAL(slot)`, `COLUMN(input)`, `CALL(descriptor)` with the descriptor's `ScalarImplementation` as the operation. Each node's validity source follows from its op and null rule: `INPUT_VALIDITY` (column), `CONSTANT` (literal), `PROPAGATED` (`PROPAGATE` calls), or `KERNEL` (three-valued `AND`, `IS_NOT_NULL`); it is part of the canonical form.
- **Actions:** in region order, `RefineSelection(node, domain, filterOperatorId)` and `WriteColumn(node, target DataPos, projectionOperatorId)`.
- **Constants:** a typed slot table (`long`, `int`, `boolean`, `Utf8Constant`, `SourceRef`). Literal values are never part of the canonical form.

Construction (`StageIRBuilder`) walks each step's `ExpressionDescription` once. Common subexpressions are merged only within one step, because scalar re-evaluates per operator and merging across a filter would evaluate a fallible node over a wider selection. `StageIR.validate()` checks types against descriptors, SSA order, domains (a non-flat call's unflat inputs share one domain, matching `FunctionExpressionEvaluator`), and slot types; a failure is an `IllegalStateException` invariant.

The canonical form is a deterministic text rendering of inputs, nodes, actions, and slot *types* with dense renumbering. It feeds the cache key (D8) and tests.

### D3. Capability classification

`Capabilities.classify(node, SpeciesPolicy)` is one switch over `(implementation, physical input types, flatness)`:

| Node | Class |
|---|---|
| comparison on unflat `INT64`/`INT32`/`BOOL` | `VECTOR_MASKED` |
| comparison on unflat `INTERNAL_ID` (SoA table IDs and offsets, unsigned order) | `VECTOR_MASKED` |
| `AND`, `IS_NOT_NULL` on unflat inputs | `VECTOR_DENSE` (64-lane word operations on validity and value bits) |
| `STRING` `=`/`<>`/`CONTAINS` with a flat constant operand | `SCALAR_LANE` using the stage-08 template (D6) |
| other `STRING` comparisons | `SCALAR_LANE` |
| `TO_DATE` unflat / flat | `SCALAR_LANE` / `SCALAR_BATCH` |
| any node whose inputs are all flat | `SCALAR_BATCH` (once per batch, broadcast) |
| any node with `SideEffect` other than none | `SIDE_EFFECT` |
| encoding not `PLAIN`/`FLAT`, unknown implementation | `UNSUPPORTED` |

A vector class degrades to `SCALAR_LANE` when the species policy has no species for the lane type (spec scenario). `VECTOR_GATHER` and `BARRIER` exist in the enum for completeness and are never produced by this stage: the Vector API cannot gather from a `MemorySegment`, and barriers are region boundaries already. A `SIDE_EFFECT` node makes the whole region fall back; no implemented kernel has one, so a classifier unit test uses a synthetic descriptor.

### D4. Partitioning into blocks and islands

Per row domain, nodes are grouped in post-order into maximal runs: consecutive vector-class nodes form a vector block, consecutive scalar-class nodes form a scalar island. All runs share one per-domain *working mask* and the stage's scratch columns:

- Values live across a run boundary only if `lastUse` is beyond it; such values are materialized into stage-owned scratch columns (fixed width plus validity, Boolean as value and validity bit words). Values used only inside a block stay in registers.
- `SCALAR_BATCH` nodes run once per batch before the first block that uses them and are passed as broadcast locals.
- Each `RefineSelection` action ANDs `valid ∧ value` into the domain's working mask. Every later node of that domain runs under the refined mask, reproducing the scalar rule that a later filter sees the earlier filter's selection.
- Fallible nodes keep scalar post-order and run over the working mask current at their position, so the first error is the scalar first error. A conversion failure throws the scalar `ExpressionEvaluationException` (same native message and `SourceRef` from a constant slot) before anything is published.
- Publication happens only at the end of the batch (D5).

The partition favors fewer, larger blocks but is bounded by the source budget (D7). Splitting is by run, never inside a node.

### D5. Stage ABI and worker state

`CompiledStage` is replaced by the ABI generated classes implement:

```java
public interface CompiledStage {
  /** Evaluates one batch; returns false when no row survives. Throws ExpressionEvaluationException. */
  boolean run(StageFrame frame);
}
```

- `StageFrame` is a final per-worker class in `codegen.runtime`. Per batch, the worker state refreshes it: it obtains one `VectorView` per input (validated once), copies their `data`/`validity`/`offsets`/`tableIds`/`idOffsets` segments, base, count, and selection into preallocated fields and arrays, and exposes scratch segments, the working mask words, and the constant slots. The frame is reused across batches; refreshing it allocates nothing.
- The generated class has one constructor argument, the immutable `StageConstants`, and `static final` species fields only. It copies frame fields into final locals at the start of `run` so inner loops see local segments and `int` indices.
- `GeneratedRegionState` (an `OperatorLocalState`) pulls from its input, refreshes the frame, calls `run`, and publishes. Publishing writes each refined domain's selection through `SelectionWriter` in the scalar form (bitmask in → bitmask out; otherwise `INDEXED` built by a trailing-zero walk over the mask words), and installs projected scratch vectors into their target slots exactly as `Projection` does, including the flat owned-result chunk. It records the scalar per-operator `SCALAR_ROWS`/`SELECTED_ROWS`/`OUTPUT_ROWS` for every covered operator ID plus the D12 counters.
- All scratch and output vectors are allocated once at state creation through `worker.governor()`/`worker.scope()` and closed in `close()`, which is idempotent. The stage borrows chunk views per call and never retains a lease.

### D6. Loop templates

Templates are Java text fragments in `codegen.render`, parameterized only by node kinds, types, slot indices, and local-variable numbers.

- **Selection dispatch, once per batch:** `ALL` → dense loop over `[0, count)`; `BITMASK` at or above `CodegenOptions.denseThreshold` (selected/domain, initial 1/4, set by D14 measurement) → masked loop combining the selection words into the lane mask; `INDEXED` or a sparse bitmask → scalar selected loop over positions. Each generated class contains both the vector and the scalar selected bodies; density never enters the cache key.
- **Vector loops:** explicit species from the frame-independent `SpeciesPolicy`; `for (i = 0; i <= count - lanes; i += lanes)` full-vector bodies plus one tail iteration with `species.indexInRange(i, count)`. Loads use `fromMemorySegment(..., ByteOrder.LITTLE_ENDIAN)` at `(base + i) * width` on the bounded segment; the batch view has already proven the range. Validity bits enter as `VectorMask.fromLong` of the shifted validity word.
- **Boolean and validity nodes** run on 64-row `long` words (`AND`'s three-valued truth table as word formulas, `IS_NOT_NULL` as the validity word), matching `BooleanKernels`' word path.
- **String template:** for `=`/`<>` against a constant, a length prefilter over the offset buffer (`end − start == constant length`) followed by a byte compare of candidates; for `CONTAINS`, a per-row call. Byte comparison goes through `codegen.runtime.StringOps`, which calls the stage-08 `AsciiVectorKernels` or `StringKernels` method chosen once per batch by `StringKernelPolicy` for the batch shape, and updates `StringKernelMetrics`. The scalar ordering comparisons call the stage-08 byte comparison.
- **Fallible template:** `TO_DATE` calls `codegen.runtime.DateOps`, which uses `function.scalar.DateParser` and raises the scalar engine's exception on the failure path only.

Janino 3.1.12 has no lambdas and limited generics, so templates use raw `VectorSpecies`/`VectorMask` types and plain loops. Anything a template cannot express directly (for example `VectorOperators` comparison constants beyond plain field access, or mask/word conversion helpers) lives in versioned precompiled helpers in `codegen.runtime` (`VectorOps`), whose version is part of the template ABI. Stage IR does not change when a helper replaces inline code.

### D7. Compiler, class loading, and budgets

`StageCompiler` renders, checks the budget, and compiles:

- **Budget:** at most `CodegenOptions.maxSourceChars` per class and a node cap per method; a block over the per-method cap becomes its own private method. A stage still over budget falls back with `SOURCE_BUDGET`.
- **Class name:** `io.github.semyonsinchenko.ladybug4j.codegen.generated.Stage_<keyhash>`, so `DependencyScanner`'s generated-package rule applies.
- **Loader:** each compiled class gets its own Janino `SimpleCompiler` class loader whose parent is a filtering loader exposing only `java.lang`, `java.lang.foreign`, `java.nio.ByteOrder`, `jdk.incubator.vector`, `codegen.runtime`, `codegen.CompiledStage`, and the frame/constant types. Any other reference fails compilation, which falls back with `COMPILE_FAILED`.
- **Verification on load:** after instantiation the class is reflected once: static fields must be `final` species or primitives, instance fields only the constants reference (spec: generated classes own no state).
- Compile and render times and source size are recorded per stage for explain and profile.

### D8. Cache key and cache

`StageCacheKey` is the canonical stage IR text plus: input/output physical schemas and nullability, `CodegenTemplates.ABI_VERSION`, every used descriptor's `kernelVersion` and `templateAbiVersion`, `Runtime.version().feature()`, the `jdk.incubator.vector` module version string, the species policy, the string-kernel policy version, the date/collation semantics version, and the debug/verification mode. The map is keyed by the full key; the SHA-256 is used only for class names and explain.

`StageCache` is owned by `CodegenBackend` (one per `Database`): a bounded LRU (`CodegenOptions.cacheCapacity`, default 256 entries) of compilation outcomes, each a `CompiledStageFactory` (class + constructor handle) or a failure reason, with the source size and times but never the source text, constants, frames, or buffers. Rendering happens only on a miss. A runtime exception while rendering or compiling becomes a cached `COMPILE_FAILED` outcome, and a waiter whose owner ended in an `Error` gets a failed outcome, so a lookup never fails a statement. Constants are bound per prepared statement. Concurrent misses on one key compile once: the first caller compiles while later callers wait on that entry with `CodegenOptions.compileTimeout`; a timeout falls back to scalar for that statement with `COMPILE_TIMEOUT`. An evicted entry is dropped from the map; executions holding its factory keep it alive until they finish, then its loader is collectable.

### D9. Species policy

`SpeciesPolicy` is computed once per backend from `IntVector.SPECIES_PREFERRED.vectorBitSize()` and the stage-08 `MachineFacts`. It names one species per lane width (`LongVector`, `IntVector`, `ByteVector` at the preferred bit size), or none when the preferred size is below 128 bits. It is immutable, rendered into explain, and part of the cache key. Tests construct explicit policies (128, 256, 512, none) so classification and rendering are checked independently of the CI machine; execution tests run with the machine policy.

### D10. Compilation modes and bindings

`CodegenOptions(mode, tieredThreshold, cacheCapacity, maxSourceChars, compileTimeout, denseThreshold, verify)` is added to `DatabaseOptions`. Defaults: `EAGER`, threshold 2, 256 entries, verification off.

- **Prepare:** `Connection.prepare` lowers every region to stage IR and classification (cheap, no compile) and keeps them in the `PreparedStatement`. In `EAGER` mode it also compiles or fetches each eligible stage and builds the statement's `StageBindings`.
- **Tiered:** the statement counts executions; at the start of the execution numbered `tieredThreshold + 1` it compiles synchronously, before the snapshot is acquired, and stores the bindings. There is no background compiler thread.
- **Interpreted:** no stage IR is compiled; bindings are always empty.
- **Per execution:** `Connection.execute` claims the connection's single execution slot, then reads the statement's current bindings once into the `ExecutionContext`, so a rejected concurrent call does not count toward the tiered threshold. Workers never consult the statement or cache, so one execution has one stable binding per region (spec). A compile failure binds the region to scalar permanently for that statement and records the reason.
- **Bounded waits:** compilation runs under the statement's `ReentrantLock`; bindings are published through a volatile field, so an execution reads them without the lock. Every lock wait uses `tryLock(compileTimeout)`: an execution that cannot get the lock runs on the bindings published so far (scalar until the compilation finishes), and `explain`/`regionStatus` fail with an `IllegalStateException`.
- **Profile:** `StageBindings` carries a `RegionReport(status, compileNanos)` for every region; `ExecutionContext` records them in `QueryProfile` (`codegenStatus`, `codegenCompileNanos`, and `codegen=` in the rendered profile), so a compile failure is visible there as well as in explain.
- **Verification mode** binds a `VerifyingRegionStage` that runs the generated stage and the region's scalar evaluators into separate outputs per batch and compares values, validity, selection positions and form, and errors; a mismatch fails the query with `LBJ-codegen-verification-mismatch` naming the region and row. It is test and debug infrastructure and is part of the cache key.

### D11. Code generation explain

`PreparedStatement.explainCodegen()` returns a text report: per pipeline, each region with its operator IDs and kinds; the barriers (operators) before and after it; its row domains; each block or island with its node list (rendered from descriptors and source spans, not values), class, and species; materialized scratch columns; selection handling per row domain (dense/masked vector loops, or scalar selected only for a domain without a vector block); the string path of each string node with its input's encoding fact; fallback reason, `EMPTY`, or `GENERATED`; cache status (`HIT`, `MISS`, `TIMEOUT`, `FAILED`, `NOT_COMPILED`); source characters; and this statement's render and compile milliseconds, zero and marked on a cache hit. Timing fields are on separate lines so tests can compare the rest exactly.

Cypher `EXPLAIN`/`EXPLAIN CODEGEN` syntax is not added: native `v0.21.1` has no `EXPLAIN CODEGEN`, and adding it to the copied grammar would diverge from the pinned parser. Stage 23's shell exposes the report as a shell command.

### D12. Profile counters

`QueryProfile.Metric` gains `VECTOR_ROWS`, `SCALAR_SELECTED_ROWS`, `ISLAND_ROWS`, `GENERATED_BATCHES`, `STRING_VECTOR_ROWS`, and `STRING_SCALAR_ROWS`, recorded per region under its first operator ID, worker-local and merged as today. A row domain counts as vector only when it has a vector block and the batch takes the dense path; a domain with only scalar islands counts its selected rows as scalar selected. Covered operators keep their existing `SCALAR_ROWS`, `SELECTED_ROWS`, and `OUTPUT_ROWS` so profiles are comparable across backends; `SCALAR_ROWS` keeps its meaning of rows entering the filter.

### D13. Vector key hashing

`VectorHashFunctions.computeHash` gains a vector path for an unflat, null-free `INTERNAL_ID` key over an `ALL` or dense bitmask selection: `LongVector` xor/shift/multiply of `murmurHash64` over the table-ID and offset buffers, a masked tail, and the existing scalar loop otherwise. A single table ID per batch folds `mm(tableId)` to a broadcast constant. The path is enabled by default only where the running machine's facts (architecture, JDK feature release, `LongVector.SPECIES_PREFERRED` size) equal a measured row, `VectorHashFunctions.VECTOR_ID_HASH_MEASURED`; every other machine defaults to scalar. The D14 measurement recorded the only row. This changes no contract and no join code.

### D14. Evidence

- **Differential:** a seeded generator over the template matrix (types × null density × selection form × flat/unflat × tail × slice × errors) compares generated, scalar, and `RowReferenceEvaluator` outputs; verification mode runs `NativeOracleTest` and `BenchmarkFragmentEquivalenceTest` with 1 and 4 workers.
- **Allocation:** `AllocationBudget` tests for a generated filter, a generated projection, and the string template.
- **Measurement:** one focused, bounded JMH smoke case on `benchmark-small-db` comparing scalar and generated regions for the `c.content CONTAINS … AND c.length > 1000` and `p.birthday > DATE(…)` filters, and the vector and scalar ID hash, with the GC profiler. Results set `denseThreshold` and the D13 policy row and are recorded below as smoke data only.

## Risks / Trade-offs

- [Janino may reject a Vector API construct or compile slowly.] → Templates are compiled in unit tests on every build; helpers in `codegen.runtime` absorb unsupported syntax without changing stage IR; compile time is recorded and tiered mode is available.
- [C2 may not intrinsify Vector API calls in a hidden-loader class, making generated code slower than scalar.] → Species are `static final`; the JMH smoke compares both; the scalar path remains available per region, and correctness never depends on the vector path.
- [Selection form must equal scalar, so an `ALL` input pays a mask-to-`INDEXED` conversion.] → It is one trailing-zero walk per batch and keeps downstream operators identical; a later change may relax it with measurement.
- [Matching the scalar error order constrains fusion.] → Only `TO_DATE` is fallible today; benchmark predicates use it on a flat literal, which runs once per batch as `SCALAR_BATCH`.
- [A per-stage class loader costs metaspace.] → The cache is bounded and loaders are reclaimable; a class-unloading test checks it with a bounded GC loop.
- [Two execution paths to maintain.] → Scalar remains the oracle; verification mode and the differential suite run the generated path against it on every build.

## Migration Plan

Not applicable. `StageIR` and `CompiledStage` placeholders become implemented contracts and their `CodegenContracts` entries change in the same commit; `ExpressionStageRegion` gains steps; `dependency-edges.json` gains `codegen → expression, function`.

## Open Questions

- The initial `denseThreshold` and whether the vector ID hash is enabled are set by the D14 smoke measurement; both are named constants and do not affect the specs.

## Implementation Notes

### Janino Vector API feasibility (task 1.1)

`spike/.../JaninoVectorMaskStageTest` compiles with Janino 3.1.12 under the production flags (JDK 25, `--add-modules jdk.incubator.vector`) and checks the result against a scalar loop on full words, tails (61, 70, 1, 0 rows), and an unaligned base on segments sized exactly to the rows.

- Accepted directly, with raw `VectorSpecies`/`VectorMask` types: `static final VectorSpecies` fields from `LongVector`/`IntVector.SPECIES_PREFERRED`; `species.length()`; `fromMemorySegment(species, segment, offset, ByteOrder.LITTLE_ENDIAN)` and its masked overload; `compare(VectorOperators.GT, scalar)` (and the other signed comparisons); `species.indexInRange(int, int)`; `VectorMask.fromLong(species, word)`; `mask.and(mask)`; `mask.toLong()`.
- Needs a `codegen.runtime.VectorOps` helper: the unsigned comparison constants. JDK 21 names them `UNSIGNED_LT`/`UNSIGNED_LE`/`UNSIGNED_GT`/`UNSIGNED_GE`; JDK 25 renamed them `ULT`/`ULE`/`UGT`/`UGE`. Generated source reads them from `VectorOps` fields, so a template never names a JDK-specific constant. The helper must be a public class. A class that the generated class cannot access fails at compile time with `CompileException`, so a package-private type in a template is caught by template compilation tests.
- Templates pack a comparison's lane mask into 64-row words with `toLong() << lane`. Booleans and validity therefore flow as `long` words between nodes of different lane widths, as `BooleanKernels` already does. `VectorMask.fromLong` is supported but the templates do not need it.

### Implementation decisions recorded during apply

- **Boolean words, not lane masks.** Every Boolean value and validity flows between nodes as 64-row `long` words: `AND`, `IS_NOT_NULL`, and `BOOL` comparisons are word formulas, and `INT64`/`INT32`/`INTERNAL_ID` comparisons pack `compare(...).toLong()` into words. Blocks of different lane widths therefore fuse without mask conversion. A run is one word loop over its row domain that skips words with an empty working mask. On the dense path, lane comparisons load full vectors plus one `indexInRange` tail per domain. On the scalar selected path, and in islands, nodes run per selected row in ascending order.
- **Runs and fallible nodes.** Each run is one private method of the generated class, which is also the method split (`CodegenOptions.MAX_NODES_PER_RUN` = 64 nodes). A fallible node is a run of its own, so the first error is the scalar first error even with two fallible nodes in a step. Flat (`SCALAR_BATCH`) nodes join the prelude of the current block or island only before that run refines its selection. A run's filters are checked for an empty selection when the run ends.
- **Projection outputs are the materialized storage of their node.** A projected node writes its output vector directly, and later runs read it from there. On failure every output window is reset to empty, as the scalar function evaluator leaves its result, and no selection is published. A projection of a constant or input column (for example a folded `1 + 1`) has no generated form and falls back with `INELIGIBLE`.
- **Template rendering stays in `codegen`.** `CodegenTemplates` is package-private in `codegen` rather than in a `codegen.render` package, so the renderer needs no public contract. Generated classes see only `codegen.runtime` (`StageFrame`, `StageConstants`, `VectorOps`, `StringOps`, `DateOps`) and `CompiledStage`.
- **Generated class loader.** The filtering parent exposes no application package other than `codegen.runtime` and `CompiledStage`. On the JDK side it exposes `java.lang`, `java.lang.foreign`, `java.nio.ByteOrder`, and `jdk.incubator.vector`, plus `java.lang.annotation`, `java.lang.constant`, `java.io.Serializable`, `java.util`, `java.util.function`, and `jdk.internal.vm.vector`. Janino resolves the supertypes, annotations, and signature types of every class it loads through that parent. `java.lang.reflect`, `java.io` (other than `Serializable`), and every other package stay invisible.
- **String path decisions per batch in the region state.** `GeneratedRegionState` asks `StringKernelPolicy` once per batch and string-template node through `StringOps.vectorPath` and passes the decision to the stage in `StageFrame.stringVector`. No producer declares string encoding facts yet, so every column input is `UNKNOWN` and takes the scalar byte path. A `GeneratedRegionStage` constructor taking the input encoding facts is the test seam that proves the vector path under a vector-enabling policy.
- **Native UTF-8 constants.** Each worker state copies the statement's UTF-8 constants once into its governed scratch allocation, and templates read them from `StageFrame.utf8`. A heap `Utf8Constant` compared with a native column makes the JDK's shared segment load sites see two implementations, and the kernel then allocates per row (template ABI version 2).
- **ASCII kernels without masked loads.** The verification allocation test found that `AsciiVectorKernels` allocated about 20 bytes per row inside a generated stage on AVX2: C2 reports `loadMasked ... etype=byte` as not supported, and its Java fallback and the byte `indexInRange` mask allocate wherever escape analysis cannot remove them. The kernels now use only unmasked full-vector loads inside the operand, filter candidates on the `long` lane bits, and compare tails in scalar words. The stage-08 differential tests cover the change.
- **Regions without expressions.** A region whose IR has no call and no action (a projection that only passes references) reports `EMPTY` and keeps its operators; 52 of the 96 benchmark fragment regions are such pass-through projections.
- **Benchmark acceptance scope.** The 30 full benchmark plans need aggregation and ordering (stage 22), so acceptance runs their executable fragments against scalar and the row reference interpreter in eager and verification modes, and the native-oracle pipeline queries against native.
- **Species in tests.** Tests classify and render under explicit 128-, 256-, and 512-bit policies but execute only the machine policy and the no-vector policy. Executing several species in one JVM makes the shared Vector API call sites polymorphic, and the vector path then allocates per row.
- **Fault injection.** `CodegenOptions.Fault` (`COMPILE_FAILURE`, `WRONG_RESULT`) is test and debug infrastructure for the injected compile failure and the verification mismatch through the public API. It is part of the cache key.
- **Vector ID hash switch.** `ExecutionOptions.vectorIdHash` carries the D13 policy into both hash-join call sites. It defaults to `VectorHashFunctions.VECTOR_ID_HASH_DEFAULT`, which is true only on the measured machine.
- **Runtime flatness.** A region's flat chunks come from the plan schema, which matches the scalar path's values and selected rows. A primary-key scan chunk is flat in the schema but may still be unflat when evaluators are created, so a generated flat filter there passes or drops the batch instead of refining a one-row selection. The rows and the region's output row counts are equal.

### Smoke measurement (task 6.2)

Scope: local smoke only, not a benchmark conclusion. Machine: 13th Gen Intel Core i5-1335U (AVX2, no AVX-512), JDK 25.0.4, 256-bit species. `jmhSmoke` defaults: one fork, 2 × 1 s warmup, 3 × 1 s measurement, GC profiler, single thread. Both cases use one 2048-row batch per operation.

`codegen` `GeneratedFilterBenchmark`: one batch through the region's scalar `Filter` or its generated stage. The bench reinstalls the input selection each operation. `dense`/`sparse` force the bitmask path with `denseThreshold` 0 or 1. Times are µs/op; allocation is B/op from `gc.alloc.rate.norm`.

| filter | selection | scalar | generated dense | generated sparse |
|---|---|---|---|---|
| `c.content CONTAINS "World War II" AND c.length > 1000` | ALL | 119.4 (433 B) | 94.4 (0.7 B) | 96.1 (0.7 B) |
| same | BITMASK 10% | 11.0 (432 B) | 8.5 (0.1 B) | 8.3 (0.1 B) |
| same | BITMASK 25% | 26.6 (432 B) | 21.2 (0.2 B) | 21.2 (0.2 B) |
| same | BITMASK 50% | 54.6 (432 B) | 37.8 (0.3 B) | 40.7 (0.3 B) |
| `p.birthday > DATE` literal | ALL | 11.4 (192 B) | 2.0 (0 B) | 2.1 (0 B) |
| same | BITMASK 10% | 1.36 (144 B) | 0.59 (0 B) | 0.60 (0 B) |
| same | BITMASK 25% | 3.13 (144 B) | 1.08 (0 B) | 1.22 (0 B) |
| same | BITMASK 50% | 5.77 (144 B) | 1.64 (0 B) | 2.20 (0 B) |

`function` `VectorIdHashBenchmark`: 2048 null-free internal IDs over `ALL`, in ns/op:

| table IDs | scalar | vector |
|---|---|---|
| 1 | 3825 (48 B) | 1716 (0 B) |
| 3 | 3769 (48 B) | 2313 (0 B) |

Settings derived from this smoke data:

- **`denseThreshold` stays 0.25.** The dense and sparse paths tie at 10% density. The dense path is ahead from 25% (date filter: 1.08 vs 1.22 µs) and clearly at 50%.
- **D13 policy row: `VectorHashFunctions.VECTOR_ID_HASH_MEASURED` = x86-64 Linux, JDK 25, 256-bit species.** The 64-bit lane multiply is intrinsified on this AVX2 machine. The vector path is 39–55% faster, above the stage-08 10% margin, and allocates nothing. The default is on only where the running machine matches this row. `ExecutionOptions.withVectorIdHash(false)` restores scalar. The acceptance tests run with the switch both ways.
- **Bench correction.** A first run reported allocation that came from the bench's selection reinstall (it built a `ValueLayout` per position), and a bounded bench input made the fastest case return early. Both were fixed in the bench, not in the stage, before the numbers above.
- **Not run.** The full AWS matrix, any multi-worker JMH case, and any per-query benchmark.
