# Proposal

Depends on: 104-spike-execution-model.

## Why

Today every operation is written twice: once as a scalar kernel in `expression/` and
`function/`, once as Java-source string building in `codegen/CodegenTemplates`
(1,324 lines). Each new function, type or semantic fix must be made in both places, and
only the differential tests keep them in agreement. The next tranches add about twenty
types and the native function library. With two hand-written backends, code generation
either falls behind permanently or doubles the cost of breadth.

The fix is to define each operation once and derive both backends from that definition:
- the interpreter becomes the degenerate case of the compiler, with one operation per
  generated loop, emitted at build time;
- a query-specific stage is the same emitter fusing a whole region into one loop.

Change 104 decided the concrete form (accepted 2026-11-02, `openspec/README.md`
“Accepted outcomes”), and this proposal follows it:
- Janino stays the run-time backend (K5);
- fused stages emit kernel bodies inline (K6, accepted as written);
- no Vector API code in query-specific generated stages (K3);
- one flavor per region, with no per-batch variant choice (K7).

## What Changes

- **Kernel definition contract:** every scalar function overload is one per-value
  static method on primitive arguments, for example
  `static boolean lessThanInt64(long left, long right)`. Overloads exist per physical
  type. They live in definition classes of the `function` module. The kernel descriptor
  (existing requirement `Kernel descriptors`) names the definition method, and keeps its
  null rule, error behavior, side effect, relative cost and versions. Determinism stays
  on the function overload, and constant folding stays in the binder.
  - Variable-width inputs are passed as (segment, offset, length) triples, never as
    `String` or `byte[]`.
  - Fallible methods report errors through a small error sink, not exceptions, so a
    fused loop can record the first error per node. A companion failure method builds
    the native error, only on the failure path.
  - A definition body has a restricted, checked shape (statements and one final
    `return`), so the emitter can inline it verbatim.
- **One emitter, two outputs:**
  - **Build-time kernels:** a reproducible Gradle generation step emits the
    interpreter's batch kernels, one class per (operation, physical input types). Each
    kernel is a monomorphic loop over the selection forms that calls the per-value
    method. Flat and unflat inputs keep today's branch-free row mapping.
    - Generated sources are build outputs, never hand-edited.
    - A build check requires regeneration to be byte-identical.
    - They replace the hand-written loops in `ComparisonKernels`, `BooleanKernels`,
      `NullKernels`, `StringContainsKernel` and `DateCastKernel`.
  - **Query stages:** the same emitter renders a validated `StageIR` region into one
    fused class compiled by Janino. It inlines the definition bodies, which a build step
    extracts from the definition sources. `CodegenTemplates` is deleted; only the loop
    skeletons, selection handling and validity logic remain as emitter code.
  - Generated stages are plain Java and rely on C2. The Vector API blocks, the species
    policy, the density threshold and the generated-stage ASCII string path are
    removed. No decision record (change 129) allows them yet.
- **Error-order protocol:** native order (`Eager native evaluation order and first
  error`) is preserved under fusion. A fused loop evaluates every row without throwing
  and records the lowest failing row per fallible node. After the loop it raises the
  first error by (node evaluation order, row position), which is the error column-at-a-
  time evaluation would raise. Refined selections from earlier filters still limit
  later nodes, as today.
- **Oracle and fallback roles:**
  - The semantic oracle is the row reference evaluator (`Row reference evaluator`). It
    calls the per-value methods directly and none of the emitter's loop, selection or
    null handling, so it stays independent of both backends.
  - The complete fallback is the build-time kernel set. A region that cannot be
    compiled runs on it, exactly as a region runs on the scalar evaluators today.
  - Differential tests compare build-time kernels, fused stages and the row reference
    on the existing seeded matrix.
- **Migration** of the ten existing operations (six comparisons, `AND`,
  `IS_NOT_NULL`, `CONTAINS`, `TO_DATE`) onto the contract, with equal results, equal
  first errors and the existing allocation budgets. `ScalarFunctions` delegates to the
  definitions, so constant folding uses the same code. The coverage freeze of change 100
  ends. From here on, a function implemented once is available to both backends.
- **Coverage rule:** a new function is available to fused stages by default. An
  overload that the emitter cannot fuse states the reason in its descriptor and falls
  back visibly.

## Non-goals

- New functions or types.
- Tiered or asynchronous compilation (change 107).
- Per-type row operations for operators (change 106).
- Hash and aggregate stages (change 142).
- Vector API kernels or kernel flavors (changes 129 and 132).
- Re-measuring the ClassFile API backend (K5). That needs its own change, after this
  emitter exists.

## Capabilities

### New Capabilities
- `codegen/kernel-emitter`: the kernel definition contract, the build-time kernel
  generation step, the fused-stage emitter, the error-order protocol and the coverage
  rule.

### Modified Capabilities
- `expression/scalar-engine`:
  - `Kernel descriptors` (the descriptor names the per-value definition);
  - `Steady-state allocation budget` (it covers build-time kernels);
  - `Row reference evaluator` (it calls the per-value definitions; it is the oracle).
- `codegen/query-specific-simd`:
  - the purpose statement (plain Java stages; the build-time kernels are the fallback;
    the row reference is the oracle), edited at archive;
  - `Capability classification`, `Generated classes own no state`,
    `Semantic equivalence with scalar`, `Evaluation order and first error` (the
    deferred-error protocol), `Selection forms, tails, and slices`,
    `String predicates use the byte-string kernels`, `Canonical cache key`,
    `Code generation explain report`, `Generated stage profile counters`,
    `Differential coverage`, `Trusted generated source` (the emitter is the only
    template source);
  - removed: `Explicit species policy`, `SIMD blocks and scalar islands share buffers`
    (replaced by `Runs share buffers`), and `Generated-stage coverage freeze` (replaced
    by the coverage rule).

## Impact

`function`, `expression`, `codegen`, `processor` (profile counters), `main` (tests,
support registry), tests. Build: a body-extraction step in `function` and a kernel
generation step in `expression`, both checked for reproducibility. The interpreter's
hand-written kernels and the codegen runtime helpers `DateOps` and `StringOps` are
removed. No support-matrix entry changes status. The `CodegenBackend`, `CompiledStage`,
`VectorOps`, `CodegenOptions` and `KernelDescriptor` scope texts change, and the
`DateOps` and `StringOps` entries go away with their classes.
