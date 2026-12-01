# Design

## Context

See proposal.md for why the change exists. The state at HEAD `9330097f`:

- **Query paths.** Interpreted string comparisons and `CONTAINS` run the build-time generated kernels
  (`expression` `EqualsStringKernel`, `NotEqualsStringKernel`, `ContainsStringKernel`, …). Their row
  loops call the per-value definitions `ComparisonDefinitions.equalsString` (over
  `ScalarFunctions.compareBytes`, a byte loop) and `StringDefinitions.contains` (over
  `StringKernels.contains`, a byte loop). Generated stages call the same definitions
  (`codegen/query-specific-simd`, "String predicates use the byte-string kernels").
- **The unused stack.** All of it is in `function.string` and nothing outside `function` calls it:
  - `StringKernelPolicy`: machine facts, a 72-row matrix and precomputed decisions;
  - `StringMorselKernels`: projection and filter loops per path, per-morsel dispatch;
  - `AsciiVectorKernels`: Vector API `ByteVector` equality, containment and ASCII confirmation;
  - the path half of `StringKernelMetrics`;
  - the test fixture `TestStringPolicies`;
  - the JMH `StringKernelBenchmark`, run by the change 135.10 kit phase `string-kernels` in
    `benchmark/harness/remote/rebaseline.py` and `checkpoint4.py`.
- **Encoding facts.** `StringEncodingFact` (`ASCII`, `VALID_UTF8_NON_ASCII`, `UNKNOWN`) is held by
  `Utf8Constant`, `ByteStringView` and the `DictionaryStringFilter.EncodingFacts` cache. Its only
  reader is `permitsAsciiFastPath()`, which `StringKernelPolicy.decide` and
  `AsciiVectorKernels.requireAscii` call. No `ValueVector`, `DataChunk` or storage decoder carries or
  computes a fact.
- **Outside users.**
  - `VectorHashFunctions` borrows `StringKernelPolicy.MachineFacts` and `currentMachineFacts()` for
    its own measured-machine gate (stage 21, 256-bit).
  - `HotMethodSizeArchitectureTest` lists `AsciiVectorKernels`, `DictionaryStringFilter` and
    `StringMorselKernels`.
  - `KernelCoverageTest.PINNED_VECTOR_API_SOURCES` lists `AsciiVectorKernels.java`.
  - `RowReferenceEvaluatorIndependenceTest` asserts that the reference evaluator does not name
    `StringMorselKernels`.
  - `BinderScenarioTest` asserts the encoding fact of a bound multibyte constant.
- **Measurements on record.** Change 135.12's grid on AWS `c7i.4xlarge` (512-bit species) found the
  vector path faster by a median of 11-77 % per bucket except `CONTAINS` under 16 bytes. Its design
  adds that below 64 bytes no vector load runs, so the gain there is word-wise comparison, not SIMD.
  `StringKernelPolicy.BASELINE` is that 512-bit machine, so every other width dispatches scalar.
  Change 132 put string predicates at 0-1.9 % of the LDBC queries' time.

## Goals / Non-Goals

**Goals:**

- Remove the policy, the morsel kernels, the vector kernels, the path metrics, the encoding facts
  and every test, benchmark, harness phase, record and support entry that exists only for them.
- Keep every retained `function/byte-strings` requirement backed by tests over code that runs.
- Leave query results, generated stage bytecode and the vector internal-ID hash unchanged.

**Non-Goals:**

- Faster string definitions (word-at-a-time compare, `MemorySegment.mismatch`). See Open Questions.
- Changes to `DictionaryStringFilter` beyond dropping its encoding-fact cache.
- A producer-declared encoding fact on vectors.

## Decisions

### D1. Remove, not wire

Wiring per the proposal would make the build-time `EQUALS`, `<>` and `CONTAINS` kernels call
`StringKernelPolicy.decide` once per morsel. That call returns `UNCONFIRMED_SCALAR` unless the
column's encoding fact is `ASCII`. No producer declares one, and "Single-pass allocation-free kernel
dispatch" forbids confirming it by rescanning the batch. So a wired policy would run scalar on every
query, on every machine, and add a dispatch, a constant and a metrics object to each string
predicate.

Taking the vector path would also need:

1. an `ASCII` fact computed by storage decode or the column chunk (a new producer contract with its
   own cost, out of this change's scope; AGENTS.md: a missing dependency becomes a new change);
2. a 512-bit machine, or a new grid for 256 bits;
3. acceptance that the interpreter and the generated stages run different implementations of one
   operation, which the one-definition rule allows only as a measured flavor of that definition.

The 135.12 data already caps the end-to-end gain: 0-1.9 % of LDBC time and a win that below 64
bytes comes from word-wise comparison, which a single definition could get on every backend.

The proposal's typed string-filter smoke measurement is therefore not run. Under every wiring this
change can deliver, its result is "scalar on every morsel", whatever the timing.

Alternative: wire together with a producer `ASCII` fact. Rejected. It is a larger change than this
one, it would duplicate the gain a word-wise definition gives both backends, and it needs the
maintainer to place it in the order table.

### D2. What is removed

- **Main code:** `StringKernelPolicy`, `StringMorselKernels`, `AsciiVectorKernels`,
  `StringEncodingFact`, and their `FunctionContracts` entries. `support-matrix.json` and
  `build-manifest.json` are regenerated from those entries, which also drops
  `LBJ-function-ascii-vector-kernels`, `LBJ-function-string-kernel-policy` and
  `LBJ-function-string-morsel-kernels`.
- **Tests:** `StringKernelPolicyTest`, `StringMorselKernelsTest` (after D6 ports what it uniquely
  covers), the policy and fact tests in `DictionaryAndPolicyTest`, the vector cases in
  `StringDifferentialHarnessTest`, `StringKernelAllocationBudgetTest`'s vector and dispatch cases,
  `ByteStringViewAndConstantTest`'s fact assertions, the `BinderScenarioTest` fact assertion,
  `TestStringPolicies`, and the `StringMorselKernels` line of
  `RowReferenceEvaluatorIndependenceTest`.
- **Benchmarks:** `StringKernelBenchmark`, and the `string-kernels` phase and its JMH pattern in
  `rebaseline.py` and `checkpoint4.py`. No perf-harness requirement names them.
- **Records and lists:**
  - the "ASCII string `EQUALS` and `CONTAINS`" record in `docs/not-for-humans/kernel-decisions.md`;
  - the `AsciiVectorKernels` and `StringMorselKernels` entries of `HotMethodSizeArchitectureTest`;
  - the `AsciiVectorKernels.java` entry of `KernelCoverageTest.PINNED_VECTOR_API_SOURCES`.
- **Stale prose:** with no implementation behind it,
  - "string-path rows" in `ProcessorContracts`' `QueryProfile` scope (also in the support matrix);
  - "string paths" in the `PreparedStatement.explainCodegen` Javadoc.

### D3. Encoding facts go with their only consumer

Without the ASCII path, nothing reads `ASCII` versus `VALID_UTF8_NON_ASCII`. Keeping the facts would
keep a per-literal confirmation pass, a volatile field on every `ByteStringView`, a synchronized
per-entry cache in `DictionaryStringFilter`, and their tests, all for nothing. Removed:

- `Utf8Constant.encodingFact()` and its construction-time confirmation;
- `ByteStringView`'s fact field, `retain` overload with a fact, `confirmEncoding()` and
  `acceptConfirmedEncoding()`;
- `DictionaryStringFilter.EncodingFacts` and the `evaluate` overload that takes it.

The spec deltas drop the fact from "Byte-view string operands", "Immutable UTF-8 query constants"
and binder's "Immutable typed constants". They remove "Encoding facts and ASCII confirmation".

Alternative: keep the facts for a possible later fast path. Rejected by the project rule against
code kept just in case. A later producer fact (D1) would be designed with its consumer.

### D4. `StringKernelMetrics` keeps the dictionary counters

`DictionaryStringFilter` and `StringKernels` still record rows, bytes examined, comparisons avoided
and fallbacks with their reason ("Dictionary-aware evaluation", modified "Kernel accounting").

- `vectorRows`, `recordVectorRows`, the `Decision` overload of `recordDecision` and the path text in
  the snapshot are removed.
- `scalarRows`/`recordScalarRow(s)` become `rows`/`recordRow(s)`, because there is no other path to
  tell apart.
- Query paths keep passing `null` metrics to the definitions, as today.

### D5. The vector ID hash owns its machine facts

`VectorHashFunctions` gets its own `MachineFacts` record `(cpu, jdkFeature, vectorBits)` and the
architecture-name normalization moved from `StringKernelPolicy.currentMachineFacts()`.
`VECTOR_ID_HASH_MEASURED`, `VECTOR_ID_HASH_DEFAULT` and `vectorIdHashMeasured` keep their values and
behavior, and `VectorIdHashTest` follows the type. A shared `common` type is not introduced: there is
one consumer.

### D6. Retained requirements keep tests on code that runs

`StringMorselKernelsTest` is the only test of several scenarios that stay:

- "Position-preserving string projections";
- "Selection-refining string predicates";
- "Explicit counted compaction";
- "Columnar string kernel inputs" (sliced input);
- the added "String kernel selection and cancellation".

Before deleting that test, each of its scenarios is mapped to the query-path string kernels: the
build-time `EqualsStringKernel`, `NotEqualsStringKernel` and `ContainsStringKernel` driven the way
`expression` tests drive kernels, plus the existing filter and compaction tests.

- Where a scenario has no such test, one is added in `expression` with the same inputs. Examples:
  a sparse `BITMASK` projection at rows 3, 700 and 2,047, an `INDEXED` filter, an all-null
  selection, a sliced input.
- If a retained scenario does not hold for the query-path kernels, implementation stops and the
  mismatch is escalated. The requirement is not rewritten silently.

`StringDifferentialHarnessTest` keeps its plain-versus-dictionary-versus-row-oracle agreement.
`StringKernelAllocationBudgetTest` keeps any case that measures `StringKernels` or the dictionary
path; the build-time kernels' own allocation tests already cover the query-path loops.

### D7. The byte-strings Purpose is edited at archive

The main spec's Purpose names "ASCII-specialized manual SIMD equality and containment fast paths"
and "the checked-in policy". A delta cannot change a Purpose, so the archive step edits
`openspec/specs/function/byte-strings/spec.md` directly to drop both clauses.

## Risks / Trade-offs

- [A future 512-bit gate on string-heavy queries loses the vector path's measured 11-77 %] → Never
  realised end to end, since no query ran it. The kernel source stays in git history (HEAD
  `9330097f`), and the word-wise-definition follow-up recovers the sub-64-byte part on every machine.
- [A retained morsel-kernel scenario does not hold for the build-time kernels] → D6 ports each one
  before deletion and stops on a mismatch.
- [Removing `StringEncodingFact` breaks code outside `function` that the grep missed] → The compiler
  finds every use. `./gradlew check` is the gate.
- [The 135.10 kit loses a phase that later checkpoints scheduled] → Only the archived 135.10 and
  135.12 used it. The kit's other phases and the time budget per host are unchanged apart from the
  removed slot.

## Open Questions

- **Word-wise string definitions** (unnumbered follow-up for the maintainer). 135.12 attributes the
  sub-64-byte gain to word compares. A change could make `compareBytes`, `StringKernels.equals` and
  `contains` compare 8-byte words or use `MemorySegment.mismatch`, with a JMH record. Both backends
  would benefit through the one definition. Not needed by any current gate.
- **`DictionaryStringFilter`** is also not called by any query path. Whether it is wired into
  dictionary-encoded scans or removed is a separate decision, like this one.
