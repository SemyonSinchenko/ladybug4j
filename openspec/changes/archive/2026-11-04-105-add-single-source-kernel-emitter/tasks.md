# Tasks

Read `design.md` D1–D9 first. Every group must leave the whole build compiling: when a group
changes a signature (for example `KernelDescriptor`), update every caller in other modules in
that same group. Run commands from the repository root under the stated timeouts.

## 1. Baseline

- [x] 1.1 Before changing any code, run the existing JMH case
  `codegen/src/jmh/.../GeneratedFilterBenchmark` with the smoke preset and the GC profiler
  (`timeout 900s ./gradlew jmh -Ppreset=smoke -Pinclude='GeneratedFilterBenchmark' --no-daemon`,
  or the matching `make` target). Keep the raw output in `.agents-memory/105/`. Verify: a design.md
  section `## Measurements (smoke)` exists, with time/op and alloc/op per case, labelled "before",
  the machine, and the exact command. Task 7.2 fills in "after".

## 2. Definitions, error sink and body extraction (`function`)

- [x] 2.1 Add `DateParser.INVALID` (`Integer.MIN_VALUE`), a public `tryParse(MemorySegment, long,
  int)` with `parse`'s range check that returns `INVALID` on unparsable input, and make
  `conversionFailure(MemorySegment, long, int)` public (D2). `parse` keeps its behavior. Add
  `ScalarFunctions.compareInternalIds(long, long, long, long)` (table ID, then offset, both
  unsigned). Verify: new cases in `DateParserSegmentTest`: `tryParse` gives `INVALID` for every
  `to-date-error` fixture case and the `parse` result for valid ones; `successPathAllocatesNothing`
  also covers `tryParse`; `:function:test` passes.
- [x] 2.2 Create package `function.kernel` with `ErrorSink` (`fail()`, `takeFailure()`, one
  boolean field) and the definition classes of D1: `ComparisonDefinitions` (30 methods),
  `BooleanDefinitions.and`, `NullDefinitions.isNotNull`, `StringDefinitions.contains` (calls
  `StringKernels.contains(..., null)`), and `DateDefinitions.toDate` plus `toDateFailure`. STRING
  comparisons use `ScalarFunctions.compareBytes(...) <op> 0`, as `ComparisonKernels` does today.
  Each body follows the D1 shape. Add class Javadoc stating the shape rule once. Verify: a new
  `DefinitionsTest` runs each definition over the native fixture values of
  `function/src/testFixtures/.../ExpressionCases` (row, compare, compare-id, and, is-not-null,
  contains, to-date, to-date-error) and matches the expected values; `toDate` on `"1990-13-01"`
  returns without throwing and `takeFailure()` is true once, then false; `toDateFailure` gives the
  native message.
- [x] 2.3 Make `ScalarFunctions`' operator-taking methods (`compareInt64`, `compareDate`,
  `compareBool`, `compareInternalId`, `compareStrings`, `and`, `contains`, `isNotNull`) delegate to
  the definitions through exhaustive switches with no `default`. Remove `holds`. Leave
  `compareDouble`, `compareFloat` and `compareBytes` as they are. Verify: `:function:test` and
  `:binder:test` pass unchanged (constant folding).
- [x] 2.4 Add the hand-written record `function.kernel.KernelBody` (owner, method, parameter types,
  parameter names, return type, statements, result expression, fallible) and the `kernelTool`
  source set holding `KernelBodyExtractor` (JDK `com.sun.source` only, parse without attribution).
  It checks every D1 shape rule and fails with `<Owner>.<method>: <rule>`. It writes
  `KernelBodies.java` (bodies sorted by owner and method, sorted `IMPORTS`, SHA-256 `FINGERPRINT`
  over a canonical rendering, `\n` endings, no timestamps) and a lookup
  `KernelBody body(String owner, String method)`. In `function/build.gradle.kts`:
  - register the JavaExec task `generateKernelBodies` (inputs: the `*Definitions.java` files;
    output: `build/generated/sources/kernelBodies/java/main`);
  - add that output to `main`'s source directories, with `compileJava` depending on the task;
  - put `kernelTool`'s output on the `test` classpath;
  - register `checkKernelBodies` (run the extractor twice into two temporary directories and
    require byte-identical output, following `checkParserGeneration`), wired into `check`.

  Verify, with a new `KernelBodyExtractorTest` over inline sources:
  - each forbidden construct of D1 (`switch`, `new`, lambda, `try`, `throw`, early `return`,
    unqualified call, `$` identifier, `var`, a fallible definition without its failure method, a
    failure method without a fallible definition, conflicting imports) fails with its rule name;
  - for every real definition, the extracted statements and result text equal the source slice;
  - `timeout 600s ./gradlew :function:checkKernelBodies --no-daemon` passes.
- [x] 2.5 Extend `KernelDescriptor` with `KernelMethod definition` (record `(owner, method)`, with
  constant `NONE`) and `String unfusableReason` (empty when fusable). Rename `templateAbiVersion`
  to `kernelAbiVersion` and set `FunctionOverload.CODEGEN_ABI_VERSION` to 2. In
  `KernelDescriptors.build()`, set the definition for every scalar entry and `NONE` for the
  aggregates; all ten operations are fusable. Update every caller, including codegen
  (`StageIR.canonical`, `CodegenCoveragePinTest`, `CapabilitiesTest`) and any test that builds a
  descriptor. Re-pin `FunctionRegistry.VERSION` and its fingerprint (bump the suffix to
  `-change105`). Extend `KernelDescriptorsTest.kernelVersionsArePinned` to also pin
  `KernelBodies.FINGERPRINT`. Update the `FunctionContracts` scope text of `KernelDescriptor` (it
  now names the definition and the fusion facts). Verify:
  - a new test checks by reflection that every non-`NONE` definition is a public static method
    with the D1 parameter list for the descriptor's input types (plus `ErrorSink` when the error
    behavior is not `NEVER`) and a return type matching the output type;
  - `timeout 600s ./gradlew :function:test :binder:test :codegen:compileTestJava --no-daemon`
    passes.
- [x] 2.6 Add `function.kernel.KernelEmitter` (`VERSION = 1`, forms `CALL` and `INLINE`) as in D4
  and D5. It renders one node from a descriptor, argument value and validity expressions, result,
  validity and sink local names, and an `onFailure` callback that receives the rendered
  failure-method call. Inline blocks declare `final` parameter locals with the definition's names.
  Unknown null-rule or definition combinations fail with an invariant `IllegalStateException`.
  Verify with a new `KernelEmitterTest`:
  - a node rendered in both forms, wrapped in a tiny class, compiles with Janino (a test
    dependency of `function`) and with `javax.tools`, and computes the definition's result for
    sample values, including null-rule cases (PROPAGATE skips the body, AND's three-valued
    validity, IS_NOT_NULL always valid);
  - the `TO_DATE` rendering calls `onFailure` only on a failure.

## 3. Build-time interpreter kernels (`expression`)

- [x] 3.1 Change `Kernel.execute` to take a trailing `ErrorSink errors`. `FunctionExpressionEvaluator`
  owns one `ErrorSink`, created with the evaluator, and passes it to its kernel. Add the
  `kernelGen` source set with `InterpreterKernelGenerator` (classpath: `function` main). It uses
  `KernelEmitter` in `CALL` form to write one package-private class per scalar descriptor (named
  from implementation and input types, for example `LessThanInt64Kernel`). Each class has one loop
  per selection form, shaped like today's `DateCastKernel`, and reads operands as today's kernels
  do (design D4). It also writes `GeneratedKernels.lookup(KernelDescriptor)`. On a failure the
  kernel throws `new ExpressionEvaluationException(source, position, <failure call>)` at the first
  failing position. In `expression/build.gradle.kts`:
  - register `generateInterpreterKernels` (output `build/generated/sources/kernels/java/main`,
    added to `main`);
  - register `checkInterpreterKernels` (byte-identical double generation), wired into `check`.

  Verify: `timeout 600s ./gradlew :expression:checkInterpreterKernels --no-daemon` passes.
- [x] 3.2 Replace `FunctionExpressionEvaluator.kernelOf`'s switch with `GeneratedKernels.lookup`.
  It throws `IllegalArgumentException` for descriptors without a definition, as today. Delete
  `ComparisonKernels`, `BooleanKernels`, `NullKernels`, `StringContainsKernel` and `DateCastKernel`.
  Retarget their tests (`ComparisonKernelsTest`, `BooleanKernelsTest`, `ScalarKernelsTest`) at the
  generated kernels through `GeneratedKernels.lookup`, keeping every case except the AND word-path
  case, which becomes a plain `ALL` case over 2,048 rows. Add `InterpreterKernelSourceTest`:
  - no hand-written file under `expression/src/main/java` implements `Kernel`, apart from the
    interface itself;
  - no `*Kernel.java` file or `KernelBodies.java` exists under any `src/` directory.

  Verify: `timeout 600s ./gradlew :expression:test --no-daemon` passes, including
  `ExpressionAllocationBudgetTest` with unchanged budgets, `SelectTest`, `CancellationTest` and
  `EvaluatorLifecycleTest`.

## 4. Oracle (`processor` test fixtures)

- [x] 4.1 Make `RowReferenceEvaluator` compute every function through the definitions (directly,
  or through `ScalarFunctions`' delegating methods), and remove its inline string-order switch.
  Wrap byte arrays with `MemorySegment.ofArray`. `TO_DATE` uses `DateDefinitions.toDate` with a
  local `ErrorSink` and `toDateFailure` for the reported exception. Extend
  `RowReferenceEvaluatorIndependenceTest`: the evaluator's compiled references include no
  `expression` evaluator or kernel class, no `GeneratedKernels`, no `KernelEmitter` and no codegen
  class. Verify: `timeout 600s ./gradlew :processor:test --no-daemon` passes.

## 5. Fused stage emitter (`codegen`)

- [x] 5.1 Change `Partition` as in D6: `Kind {ROWS, BATCH}`, fallible nodes stay in their run,
  storage kinds and the flat-prelude rule unchanged. Change `NodeClass` and `Capabilities` as in
  D7: no species parameter; `UNSUPPORTED` with the recorded reason "no kernel definition" or the
  descriptor's `unfusableReason`. Update `PartitionTest` and `CapabilitiesTest`. The "Species
  unavailable" scenario is pinned by a test that classification has no machine input and gives
  the same classes as before for the fixed-width cases. Verify: those tests pass.
- [x] 5.2 Add `StageEmitter` (replaces `CodegenTemplates`, same `render` entry point minus the
  species policy). It renders the D6 ROWS loop and BATCH preludes and calls `KernelEmitter`
  `INLINE` for every CALL node. All declared identifiers contain `$`, the run method parameter
  included. It imports `KernelBodies.IMPORTS`, uses `VectorOps` for little-endian, bit and checked
  UTF-8 reads, and writes output values and validity per row after zeroing the run's output
  validity words over `[0, end)`. Delete `CodegenTemplates`, `SpeciesPolicy`, `runtime/DateOps` and
  `runtime/StringOps`. Reduce `runtime/VectorOps` to LE and bit access plus `utf8Start` and
  `utf8Length` (moved from `StringOps`, same checks). Remove the dense flag, string path state and
  string row counters from `StageFrame`, `GeneratedRegionStage` and `GeneratedRegionState`, and
  `denseThreshold` from `CodegenOptions` and its callers. Remove `CodegenBackends.withSpecies` and
  the package-private species constructor of `CodegenBackend`. Verify: `:codegen:compileJava` and
  `:codegen:compileTestJava` succeed.
- [x] 5.3 Implement the deferred first-error protocol (D6): the frame fields `errorRow`,
  `errorFailure`, `failedNode` and `errors`, sized at frame creation; the per-run checks before
  `droppedStep`; and raising in `GeneratedRegionState.evaluateBatch` on the failing node's
  operator, with nothing published. Add to `GeneratedRegionSemanticsTest`, each for every
  selection form, generated against scalar:
  - `TO_DATE(a) < d AND TO_DATE(b) < d` with `a` failing only at row 9 and `b` only at row 2
    reports `TO_DATE(a)` at row 9;
  - a predicate failing at one row and false elsewhere raises the error;
  - a projection's `TO_DATE` failing at rows 4 and 7 reports row 4;
  - a failure after earlier rows refined the mask and wrote outputs publishes nothing.

  Keep the existing first-error, shielding-filter, cancellation and garbage-under-null cases.
  Verify: the test passes.
- [x] 5.4 Update `StageCompiler`: the loader drops `jdk.incubator.vector.*` and
  `jdk.internal.vm.vector.*` and adds `function.kernel.ErrorSink`, the `*Definitions` classes and
  exactly the `KernelBodies.IMPORTS` classes; the audit allows only final primitive static fields.
  Update `StageCacheKey` as in D6 (adds `emitter=` and `bodies=`, drops the template, vector-ops,
  string-ops, date, vector-module and species parts). Update `StageCompilerTest` (forbidden
  reference, field audit, budget, splitting) and `StageCacheTest`, adding a case where two keys
  that differ only in the body fingerprint differ. Remove the `ladybug4j.incubator-vector` plugin
  from `codegen/build.gradle.kts` if no codegen source still needs it. Verify: those tests pass.
- [x] 5.5 Replace `CodegenTemplatesTest` with `StageEmitterTest`, covering the same matrix minus
  species: 6 comparisons × 5 types × 4 operand shapes plus the mixed region compile; the hostile
  literal stays in its slot; literal values share a class; no `jdk.incubator.vector` in any
  rendered source; every rendered source contains the inlined definition body. Add a scan test:
  `StageEmitter.java`, `InterpreterKernelGenerator.java` and `KernelEmitter.java` contain no
  `ScalarImplementation.` constant reference and no comparison operator applied to a value local
  (assert on `ScalarImplementation` references and the absence of per-operation method names).
  Delete `StringTemplatePathTest`, and move its non-ASCII equivalence case into `StageEmitterTest`.
  Update `GeneratedStageAllocationTest` (drop the ASCII vector path case, keep the rest at
  `BATCH_SHELL_BUDGET_BYTES`), `GeneratedRegionStateTest` (runs in place of islands and blocks;
  counters per D8) and `StatementStagesTest`. Update `GeneratedFilterBenchmark` so it compiles.
  Verify: `timeout 900s ./gradlew :codegen:test --no-daemon` passes.

## 6. Coverage rule, profile and explain

- [x] 6.1 Replace `CodegenCoveragePinTest` with `KernelCoverageTest` (D7):
  - every fusable scalar descriptor compiles as a one-node filter region, flat and unflat, and
    equals the scalar evaluators;
  - a test-only descriptor with an `unfusableReason` falls back in eager mode, with the reason in
    the explain report and the profile;
  - an operation without a definition (the existing INT128-literal case of `StatementStagesTest`)
    falls back with "no kernel definition";
  - the Vector API source pin lists exactly `function` `VectorHashFunctions` and
    `AsciiVectorKernels` and `main` `MainContracts` and `StartupValidator`.

  Keep the `scanSourceRoots` wiring in `codegen/build.gradle.kts`. Verify: the test passes.
- [x] 6.2 In `processor` `QueryProfile`, replace `VECTOR_ROWS`, `SCALAR_SELECTED_ROWS`,
  `ISLAND_ROWS`, `STRING_VECTOR_ROWS` and `STRING_SCALAR_ROWS` with `GENERATED_ROWS` (Javadoc: the
  selected input rows a region's generated loops evaluated, under the first operator). Update
  `GeneratedRegionState.account`, the JFR events if they carry these counters, and every test that
  reads them. Make `StatementStages.explain` list runs (kind, domain, nodes, materialized values)
  in place of blocks, islands, species and string paths, and remove `stringTemplateNodes`. Verify:
  - `GeneratedRegionStateTest` asserts `GENERATED_ROWS` equals the selected input rows for 1 and
    4 workers;
  - `main` `CodegenExplainTest` (updated expectations: one run listing all nodes for the
    benchmark string-and-date query, deterministic across two prepares) passes;
  - `JfrEventsTest` passes.

## 7. Integration (`main`), registry and gates

- [x] 7.1 In `main/src/test/.../expression/Differential.java`, compile generated stages once per
  shape, with no species loop, for all seeds. Add shapes so that every definition is covered
  through fused stages: the existing 5 types × (6 comparisons × 4 forms + IS_NOT_NULL) plus the
  12 mixed shapes, and a new "first error across two conversions in one AND" shape. Update
  `ScalarDifferentialTest.theShapeListCoversEveryTypeOperatorAndInputForm` to the new count.
  Update `CodegenModesTest` for the removed options. Verify:
  `timeout 900s ./gradlew :main:test --tests '*Differential*' --tests '*Codegen*' --no-daemon`
  passes, including `aDeliberatelyFlippedOperatorFailsTheDifferential`.
- [x] 7.2 Run the task 1.1 JMH command again. Add the "after" numbers next to the "before" ones
  in design.md `## Measurements (smoke)`, with one sentence attributing the differences to the
  removed Vector API blocks, the dense path and the AND word path. Label it smoke, not a
  benchmark conclusion. Verify: the section has both columns for every case.
- [x] 7.3 Update the support texts:
  - in `CodegenContracts`: `CODEGEN_BACKEND` names the kernel emitter and plain Java stages;
    `COMPILED_STAGE` reads "one generated class per region shape evaluating a batch over a
    borrowed frame; plain Java row loops with inlined kernel definitions, owning no state or
    buffer"; `VECTOR_OPS` covers little-endian value, bit and checked UTF-8 access;
    `CODEGEN_OPTIONS` drops the dense threshold; `STAGE_FRAME` adds the deferred error rows;
  - remove `DATE_OPS` and `STRING_OPS`;
  - add `FunctionContracts` entries (IMPLEMENTED) for `ErrorSink`, `KernelEmitter` and `KernelBody`
    if the registry requires an entry per public contract class (check `OwnershipMetadataTest`
    and `ArchitectureMapTest`);
  - update `docs/not-for-humans/architecture-map.md`: remove the date-ops and string-ops rows,
    change the vector-ops row, and add rows for the new entries.

  Regenerate with `timeout 600s ./gradlew :main:writeSupportMatrix --no-daemon` (`make
  support-matrix`) and `make build-manifest`. Verify: `SupportMatrixTest`, `ArchitectureMapTest`,
  `OwnershipMetadataTest`, `checkBuildManifest` and `DependencyScannerTest` pass. No status in
  `support-matrix.json` changes; only the listed scope texts and the two removed entries differ.
- [x] 7.4 Run the gates: `git diff --check`; `timeout 600s ./gradlew checkFormat --no-daemon`;
  `timeout 600s ./gradlew check --no-daemon`. Verify: all pass, and `git status --porcelain`
  shows no generated kernel source or `KernelBodies.java` outside `build/` directories. Report the
  files changed and the tests not run.

## Workflow follow-up

- At archive, edit the `## Purpose` of `openspec/specs/codegen/query-specific-simd/spec.md` to:
  "Executes eligible straight-line filter and projection regions of already mapped physical
  pipelines as query-specific fused plain-Java stages rendered by the kernel emitter, with the
  build-time generated kernels as complete fallback and the row reference evaluator as semantic
  oracle." Edit the `## Purpose` of `openspec/specs/expression/scalar-engine/spec.md` to replace
  "It is the semantic oracle and complete fallback for physical operators and generated stages"
  with "It runs the build-time generated kernels, which are the complete fallback for generated
  stages; the row reference evaluator is the semantic oracle". Both are part of this change's
  archive sync.
- Update the README sentence "Generated-stage coverage is frozen from change 100 until change 105
  lands" only if the maintainer asks; the invariant already says "from then on".
