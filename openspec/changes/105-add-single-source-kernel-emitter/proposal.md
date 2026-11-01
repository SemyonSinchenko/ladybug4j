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

Change 104 decides the concrete form; this proposal states the default plan and is
amended by that decision.

## What Changes

- **Kernel definition contract:** every scalar function overload is one per-value
  static method on primitive arguments, for example `static long add(long a, long b,
  ErrorSink e)`. Overloads exist per physical type. The descriptor (existing
  requirement `Kernel descriptors`) states the null rule, error behavior, determinism,
  side effects, constant-foldability and relative cost.
  - Variable-width inputs are passed as (segment, offset, length) triples, never as
    `String` or `byte[]`.
  - Fallible methods report errors through a small error sink, not exceptions, so a
    fused loop can record the first error per subexpression.
- **One emitter, two outputs:**
  - **Build-time kernels:** a reproducible Gradle generation step emits the
    interpreter's batch kernels, one class per (operation, physical types, flat/unflat
    shape). Each kernel is a monomorphic loop over the selection forms calling the
    per-value method.
    - Generated sources are build outputs, never hand-edited.
    - A test checks that regenerating them is deterministic.
    - They replace the hand-written loops in `ComparisonKernels`, `BooleanKernels`,
      `NullKernels`, `StringContainsKernel` and `DateCastKernel`.
  - **Query stages:** the same emitter renders a validated `StageIR` region into one
    fused class. The backend is Janino or ClassFile, as change 104 decides.
    `CodegenTemplates` is deleted; only the loop skeletons, selection handling and the
    validity-word logic remain as emitter code.
  - Vector API blocks remain only where change 104's policy and a decision record allow
    them. Otherwise generated loops are plain Java and rely on C2.
- **Error-order protocol:** native order (`Eager native evaluation order and first
  error`) is preserved under fusion. A fused loop evaluates every row without throwing
  and records the lowest failing row per fallible node. After the batch it raises the
  first error by (node evaluation order, row position), which is the error column-at-a-
  time evaluation would raise. Refined selections from earlier filters still limit
  later nodes, as today.
- **Oracle and fallback roles:**
  - The semantic oracle is the row reference evaluator (`Row reference evaluator`). It
    uses the per-value methods directly and none of the emitter's loop, selection or
    null handling, so it stays independent of both backends.
  - The complete fallback is the build-time kernel set. A region that cannot be
    compiled runs on it, exactly as a region runs on the scalar evaluators today.
  - Differential tests compare build-time kernels, fused stages and the row reference
    on the existing seeded matrix.
- **Migration** of the ten existing operations (six comparisons, `AND`,
  `IS_NOT_NULL`, `CONTAINS`, `TO_DATE`) onto the contract, with equal results, equal
  first errors and the existing allocation budgets. The coverage freeze of change 100
  ends. From here on, a function implemented once is available to both backends.
- **Coverage rule:** a new function is available to fused stages by default. An
  overload that the emitter cannot fuse states the reason in its descriptor and falls
  back visibly.

## Non-goals

New functions or types; tiered or asynchronous compilation (change 107); per-type row
operations for operators (change 106); hash and aggregate stages (change 135).

## Capabilities

### New Capabilities
- `codegen/kernel-emitter`: the kernel definition contract, the build-time kernel
  generation step, the fused-stage emitter and the error-order protocol.

### Modified Capabilities
- `expression/scalar-engine`:
  - `Kernel descriptors` (the per-value method is the implementation);
  - `Steady-state allocation budget` (it covers build-time kernels);
  - `Row reference evaluator` (it may call the per-value methods; it is the oracle).
- `codegen/query-specific-simd`:
  - the purpose statement (the build-time kernels are the fallback; the row reference
    is the oracle);
  - `Semantic equivalence with scalar`;
  - `Evaluation order and first error` (the deferred-error protocol);
  - `Differential coverage`;
  - `Trusted generated source` (the emitter is the only template source).

## Impact

`function`, `expression`, `codegen`, `build-logic` (generation task), tests. The
interpreter's hand-written kernels are removed. No support-matrix entry changes status;
the `CodegenBackend` scope text names the emitter.
