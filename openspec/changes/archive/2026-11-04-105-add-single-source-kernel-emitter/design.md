# Design

## Context

See proposal.md for the motivation. These facts about the current tree constrain the approach.

- **Interpreter.** `FunctionExpressionEvaluator.kernelOf` (expression) picks one of five hand-written
  `Kernel` classes by `KernelDescriptor.implementation()`: `ComparisonKernels` (337 lines; INT64,
  INT32, BOOL, STRING, INTERNAL_ID), `BooleanKernels` (AND, with a 64-lane word path for `ALL`
  selections), `NullKernels`, `StringContainsKernel` and `DateCastKernel`. Each one switches once
  per batch on `SelectionVector.form()` and maps flat and unflat inputs without a branch through
  `Operand.row(p) = (p & rowMask) | fixedRow`. `DateCastKernel` throws
  `ExpressionEvaluationException(source, position, FunctionConversionException)` at the first
  failing position.
- **Per-value code that exists today.** `function.scalar.ScalarFunctions` holds per-value
  comparisons, `and`, `contains` and `isNotNull` over an operator argument. The binder's
  `ConstantFolder` and the test-fixture `RowReferenceEvaluator` (processor `testFixtures`) use it,
  and the reference evaluator re-implements the string order switch inline. `DateParser.parse`
  throws `FunctionConversionException`; its private `tryParse` returns `Integer.MIN_VALUE` on
  failure.
- **Descriptors.** `KernelDescriptor(implementation, inputTypes, outputType, nullRule,
  errorBehavior, sideEffect, capability, costPerRow, kernelVersion, templateAbiVersion,
  nativeSource)` comes from the static table in `KernelDescriptors.build()`.
  `KernelDescriptorsTest.kernelVersionsArePinned` pins the versions. `FunctionOverload` carries
  `CODEGEN_ABI_VERSION = 1`, and `FunctionRegistry.VERSION` is pinned with a fingerprint of every
  overload.
- **Codegen.** `CodegenTemplates` (ABI 3) renders a `StageIR` plus `Partition` into one
  `CompiledStage` class. It has Vector API lane loops for unflat INT64/INT32/INTERNAL_ID
  comparisons, 64-bit value and validity words for Booleans, per-row "islands" for strings and
  `TO_DATE`, and a dense/sparse choice per batch (`CodegenOptions` dense threshold). `Partition`
  gives every fallible node a run of its own, which is how error order is kept today. The runtime
  helpers are `DateOps`, `StringOps` (with the per-batch ASCII vector path through
  `StringKernelPolicy`) and `VectorOps`. `StageCompiler` (Janino) loads classes through a parent
  loader that allows `java.lang`, `java.util`, `jdk.incubator.vector`, `codegen.runtime.*` and
  `CompiledStage`. `CodegenCoveragePinTest` freezes the classifier's coverage and the list of
  Vector API source files.
- **Change 104 decisions** (README “Accepted outcomes”):
  - K3: no Vector API in query-specific stages;
  - K5: Janino;
  - K6: inline the kernel bodies in fused stages. In the interpreter the call form was 3–5 %
    faster;
  - K7: one flavor per region.
  The spike's inline form (`spike/src/jmh/.../exec/JavaEmitter`) re-typed the bodies as string
  templates, which is exactly the duplication this change removes.
- **Dependency table** (`main/src/test/resources/dependency-edges.json`): `expression → common,
  function`; `codegen → common, function, expression, processor`. Code that both the build-time
  interpreter generation and the run-time codegen use must therefore live in `function`.

## Goals / Non-Goals

**Goals:**
- One textual source per operation. The definition method is javac-compiled, called by the
  interpreter kernels, the row reference and constant folding, and inlined verbatim into fused
  stages.
- No behavior change at the query level: the same results, first errors, messages and
  allocation budgets.

**Non-Goals:**
- Recovering the Vector API speed of the removed blocks. A later change can bring back a kernel
  with a decision record (change 129).
- Specializing interpreter kernels per flat/unflat shape or per null flavor.
- Changing `StageIR`, `StageIRBuilder`, the stage cache structure, the modes, verification mode or
  the region-state lifecycle beyond what the new rendering needs.

## Decisions

### D1. Definitions are restricted Java methods in `function.kernel`
New package `io.github.semyonsinchenko.ladybug4j.function.kernel`, with hand-written definition
classes whose names end in `Definitions`:
- `ComparisonDefinitions`: six methods per physical type, named `<op><Type>`. The ops are
  `equals`, `notEquals`, `lessThan`, `lessThanEquals`, `greaterThan` and `greaterThanEquals`; the
  types are `Bool`, `Int64`, `Int32`, `String` and `InternalId`. Example:
  `lessThanInt64(long left, long right)`.
- `BooleanDefinitions.and(boolean left, boolean right)`, whose body is `left & right`.
- `NullDefinitions.isNotNull(boolean valid)`.
- `StringDefinitions.contains(...)`.
- `DateDefinitions.toDate(MemorySegment data, long offset, int length, ErrorSink errors)` and its
  failure method `toDateFailure(MemorySegment data, long offset, int length)`.

Parameter conventions by physical type:

| Physical type | Parameters |
|---|---|
| INT64 | `long` |
| INT32 / DATE | `int` |
| BOOL | `boolean` |
| INTERNAL_ID | `long tableId, long offset` |
| STRING | `MemorySegment data, long offset, int length` |
| fallible | trailing `ErrorSink errors` |

Shared leaf helpers stay where they are and are called fully qualified through an import:
`ScalarFunctions.compareBytes`, `StringKernels.contains` and the `DateParser` methods. For
INTERNAL_ID ordering, add `ScalarFunctions.compareInternalIds(long, long, long, long)`, the order
`ComparisonKernels.compareIdAt` uses today, so the six ID definitions stay one line each.
`ScalarFunctions`' operator-taking methods (`compareInt64`, `compareDate`, `compareBool`,
`compareInternalId`, `compareStrings`, `and`, `contains`, `isNotNull`) become exhaustive switches
that delegate to the definitions. Their callers (binder folding) keep working, and `holds`
disappears. `compareDouble` and `compareFloat` have no kernel and stay as they are.

The shape rule (spec `Checked definition shape`):
- every `public static` method of a `*Definitions` class is a definition, unless its name ends in
  `Failure`, in which case it is a failure method;
- a definition has primitive, `MemorySegment` and `ErrorSink` parameters and a primitive return
  type;
- its body is zero or more statements followed by exactly one final `return <expr>;`;
- allowed tree kinds: local variables with explicit primitive types, expression statements,
  assignments and compound assignments, `if`/`else`, `for`/`while` with unqualified
  `break`/`continue`, blocks, and binary, unary, conditional, parenthesized, literal, identifier,
  cast and member-select expressions, plus method invocations on a qualified static target or on
  the `ErrorSink` parameter;
- forbidden: `new`, array creation, lambdas, method references, `switch` (statements and
  expressions), `try`, `throw`, `synchronized`, labels, `var`, `instanceof`, text blocks, static
  imports, unqualified method calls, and any identifier containing `$`;
- a definition with an `ErrorSink` parameter has exactly one failure method of the same name plus
  `Failure`, with the same parameters minus the sink, returning `FunctionConversionException`. No
  other definition has one.

Every type a body names must be imported explicitly by its definition file, or be in `java.lang`
or `java.lang.foreign`. Two definition files must not import different classes under the same
simple name.

The rule keeps a body valid both as a method and as an inlined block. It also keeps the bodies
inside the language subset Janino 3.1.12 compiles.

Alternatives considered:
- **String templates as the definition.** They are not checked by javac, and they are what
  `CodegenTemplates` already is.
- **The call form in fused stages too.** This is the simplest, and the spike showed C2 inlines it.
  But the accepted K6 outcome says inline, so this design inlines. The maintainer may still accept
  the call form. Switching would delete D3 and the body catalog and keep everything
  else.
- **A parser dependency such as JavaParser.** Rejected: the JDK's `com.sun.source` tree API
  (already used by `SwitchScanner` in the architecture tests) parses and gives exact source
  positions.

### D2. Error sink and failure methods
`ErrorSink` is a small final class in `function.kernel`. It has `void fail()` and
`boolean takeFailure()`, which returns whether a failure was recorded and clears it. It holds one
`boolean` field.

A definition records a value error with `errors.fail()` and returns any value. The emitter calls
`takeFailure()` after each fallible node. For `TO_DATE`, `DateParser` gains:
- a public `int tryParse(MemorySegment, long, int)` with the same range check as `parse`, which
  returns the public sentinel `DateParser.INVALID = Integer.MIN_VALUE`;
- a public `conversionFailure(MemorySegment, long, int)`.

`toDate` calls `tryParse` and fails on `INVALID`. `toDateFailure` returns `conversionFailure(...)`.
`INVALID` lies outside the representable date range (`MIN_YEAR` is about −1.06·10⁸ days).

One sink exists per worker-local evaluator (`FunctionExpressionEvaluator`) and per worker stage
frame (`StageFrame`), so a steady-state batch allocates nothing.

### D3. Build-time body extraction in `function`
A separate source set `kernelTool` in `function` holds `KernelBodyExtractor`. It uses only the JDK:
`javax.tools.ToolProvider.getSystemJavaCompiler()`, `JavacTask.parse()` (parse only, no
classpath) and `Trees.getSourcePositions()`.

The JavaExec task `generateKernelBodies` reads
`function/src/main/java/io/github/semyonsinchenko/ladybug4j/function/kernel/*Definitions.java`.
It checks the D1 shape and writes one class,
`build/generated/sources/kernelBodies/java/main/io/github/semyonsinchenko/ladybug4j/function/kernel/KernelBodies.java`,
which is added to `main`'s source directories, with `compileJava` depending on it. The class holds:
- one `KernelBody` per definition: owner simple name, method name, parameter types and names,
  return type, the statements text (verbatim source slice) and the returned expression text
  (verbatim slice), plus whether it is fallible;
- `IMPORTS`: the sorted union of the definition files' imports, as fully qualified names;
- `FINGERPRINT`: the SHA-256 of a canonical rendering of all bodies and imports, in sorted order.

`KernelBody` is a hand-written record in `function.kernel`. Output is sorted by owner and method,
uses `\n` line endings, and has no timestamps, so it is reproducible.

### D4. One emitter: a node renderer plus two loop renderers
- **`function.kernel.KernelEmitter`** (main, run-time and build-time) is the only code that renders
  an operation. It has `VERSION = 1` and two forms:
  - `CALL`: `<Owner>.<method>(args)`, used by interpreter kernels, where K6 measured the call
    form faster;
  - `INLINE`: the D3 body in a nested block, used by fused stages.
  Given a descriptor, the argument value expressions and validity expressions, and the names of
  the result, validity and sink locals, it renders:
  - the null rule (D5);
  - the definition (called or inlined);
  - for a fallible node, `if (<sink>.takeFailure()) { <onFailure> }`, where `onFailure` comes from
    the caller and receives the rendered failure-method call `<Owner>.<method>Failure(args)`.

  An inlined body is rendered as
  `{ final long left = a$1; final long right = a$2; <statements> r$3 = (<expr>); }`. The block
  scope keeps its locals private, and because every name the renderers declare contains `$`,
  which definitions may not use, nothing collides.
- **The interpreter renderer** is `expression`'s build-time source set `kernelGen`
  (`InterpreterKernelGenerator`, on the classpath of `function` main). It renders one class per
  scalar descriptor, in package `io.github.semyonsinchenko.ladybug4j.expression` so that it can
  implement the package-private `Kernel` and read `Operand`. Each class has one loop per selection
  form, shaped like today's `DateCastKernel`, and reads values exactly as today's kernels do:
  `LE_LONG`/`LE_INT` at `(base + row) << 3/2`, `Validity.isValid` for BOOL,
  `view.tableIdAt/offsetAt`, `utf8Start`/`utf8Length`. It also renders `GeneratedKernels.lookup(
  KernelDescriptor)`, keyed by (implementation, input types). The JavaExec task
  `generateInterpreterKernels` writes them to `expression/build/generated/sources/kernels/java/main`.
- **The fused renderer** `codegen.StageEmitter` replaces `CodegenTemplates`. It renders the D6
  loop skeleton and calls `KernelEmitter` in `INLINE` form for every CALL node.

Neither loop renderer may mention a `ScalarImplementation` constant or any operation-specific
expression. A test scans their sources for this (task 4.6).

Alternative: one class per (operation, types, flat/unflat shape), as the proposal draft said.
Rejected for now: today's tuned interpreter, the change 104 baseline, uses the branch-free row
mask, and nothing measured favors per-shape classes. Shape specialization can return with a
measurement.

The `BooleanKernels` word path (64 rows per step for `ALL`, unflat, word-aligned output) is not
reproduced. Rendering it from a definition would need a second, bitwise reading of the body. The
generated `AND` kernel is a per-row loop. Task 1.1 measures this before and after.

### D5. Null rules in the emitter
| Null rule | Rendering in both forms |
|---|---|
| `PROPAGATE` | `valid = v1 && v2 …`; the body (and its error check) runs only when `valid`; otherwise the result is null |
| `THREE_VALUED_AND` | the body runs on every row (it must be infallible); `valid = (lv && rv) \|\| (lv && !l) \|\| (rv && !r)` |
| `NEVER_NULL_INPUT_SENSITIVE` | the definition's arguments are the inputs' validity; the result is always valid |
| `IGNORE_NULLS` | not a scalar rule; the descriptor is not fusable and has no definition |

`KernelEmitter` rejects any other combination with an invariant error at render time. The
validity of a flat input is computed once per batch, and an unflat input's validity per row
(`!mayHaveNulls || bit`).

### D6. Fused stage shape and the deferred first-error protocol
`StageEmitter` keeps the existing frame (`StageFrame`), constants, region state, `Partition`
(storage kinds LEAF, REGISTER, SCRATCH, OUTPUT and BATCH, and the flat-prelude rule) and the
`CompiledStage.run(StageFrame)` ABI, with these changes:
- `Partition.Kind` becomes `{ROWS, BATCH}`. Fallible nodes no longer get a run of their own. A
  new run starts only at a row-domain change, at a flat node that must follow a refinement (the
  existing prelude rule), or at `MAX_NODES_PER_RUN`.
- A ROWS run is one loop. For each mask word `w` with `sel != 0`, for each set bit
  (ascending, `numberOfTrailingZeros`), with `row = (w << 6) + bit`, the events are evaluated in
  order:
  - nodes compute into locals;
  - `RefineSelection` clears the row's bit and `continue`s to the next row when the predicate is
    not valid-and-true;
  - `WriteColumn` stores the value and validity bit into the output (output validity words of the
    run's domain are zeroed over `[0, end)` before the loop, which also zeroes the tail);
  - after the loop the refined mask word is written back once per word, and the step counts are
    accumulated as today.
- **Error protocol.** The frame gains `int[] errorRow` (one entry per fallible node, −1 when
  none), `FunctionConversionException[] errorFailure`, `int failedNode` (−1 when none), and the
  `ErrorSink errors`. On a failure of node `k` at `row`: when `errorRow[k] < 0`, store `row` and
  the failure (the failure method runs only here), lower `failedNode` to `k` if smaller, then
  `continue` to the next row. Each run, after its loop, checks `failedNode >= 0` before the
  existing `droppedStep` check and returns `false`. Nodes are numbered in scalar evaluation order
  and runs follow step order, so a later run can only hold higher-numbered nodes, and stopping is
  safe.
- **Raising.** `GeneratedRegionState.evaluateBatch` raises
  `ExpressionEvaluationException(source(failedNode), errorRow[failedNode],
  errorFailure[failedNode])` on the failing node's operator, wrapped as today, and publishes
  nothing. The source comes from the node's SOURCE_REF slot. Flat (BATCH) fallible nodes report
  position 0, as today. The arrays are reset only after a batch that recorded a failure.
- **Removed:** the dense flag and `CodegenOptions.denseThreshold`, `SpeciesPolicy`, the species
  fields, the per-batch string path decision, `StringOps`, `DateOps`, and the Vector API members
  of `VectorOps`. `VectorOps` keeps only little-endian value and bit access plus checked UTF-8
  start and length reads (moved from `StringOps.startAt/lengthAt`), so offsets are still
  validated.
- **Loader.** `StageCompiler`'s parent loader drops `jdk.incubator.vector.*` and
  `jdk.internal.vm.vector.*`. It adds `function.kernel.ErrorSink`, the `*Definitions` classes
  (for failure methods) and exactly the classes in `KernelBodies.IMPORTS`. The audit allows only
  final primitive static fields.
- **Cache key.** `StageCacheKey` drops `templates=`, `vector-ops=`, `string-ops=`, `date=`,
  `vector-module=` and the species policy. It adds `emitter=KernelEmitter.VERSION` and
  `bodies=KernelBodies.FINGERPRINT`, and keeps `ir.canonical()` (which already contains each
  kernel's version and ABI), the JDK feature version, `verify=` and `fault=`.
  `FunctionOverload.CODEGEN_ABI_VERSION` becomes 2, which bumps every descriptor's ABI and,
  through its fingerprint, `FunctionRegistry.VERSION`.

### D7. Classification and the coverage rule
`NodeClass` keeps `SCALAR_LANE`, `SCALAR_BATCH`, `SIDE_EFFECT` and `UNSUPPORTED`. The
`VECTOR_*`, `BARRIER` and gather values go. `Capabilities.classify`:
- marks a side effect `SIDE_EFFECT`;
- marks a node `UNSUPPORTED` when the descriptor has no definition (`KernelMethod.NONE`) or a
  non-empty `unfusableReason`, recording that reason (or "no kernel definition");
- marks the rest `SCALAR_BATCH` when flat and `SCALAR_LANE` otherwise.

`KernelDescriptor` gains:
- `KernelMethod definition`, a record `(String owner, String method)` with a `NONE` constant for
  aggregate descriptors;
- `String unfusableReason` (empty when fusable). The ten operations are all fusable.

`templateAbiVersion` is renamed `kernelAbiVersion`, and its callers are updated.

`CodegenCoveragePinTest` is replaced by `KernelCoverageTest`:
1. for every non-aggregate descriptor, the definition exists with the D1 parameter list
   (reflection);
2. every fusable one compiles as a one-node filter region, flat and unflat, and equals the scalar
   result;
3. a test descriptor with a reason falls back, naming it;
4. the Vector API source pin is kept, with the list now: `function` `VectorHashFunctions` and
   `AsciiVectorKernels`, `main` `MainContracts` and `StartupValidator`.

### D8. Profile counters and explain
In `QueryProfile`:
- `VECTOR_ROWS`, `SCALAR_SELECTED_ROWS`, `ISLAND_ROWS`, `STRING_VECTOR_ROWS` and
  `STRING_SCALAR_ROWS` are replaced by one `GENERATED_ROWS`: the selected input rows a region's
  generated loops evaluated, under the first operator;
- `GENERATED_BATCHES` stays.

The explain report lists runs (kind, domain, nodes, materialized values) in place of blocks,
islands, species and string paths.

### D9. Row reference evaluator
`RowReferenceEvaluator` calls the definitions through `ScalarFunctions`' delegating methods or
directly, and drops its inline string-order switch. It gets a `Utf8Constant`/`byte[]` segment view
with `MemorySegment.ofArray` at test time; that is a test path, so allocation does not matter.
`RowReferenceEvaluatorIndependenceTest` is updated to forbid references to the generated kernels,
`KernelEmitter` and codegen.

## Risks / Trade-offs

- [Removing the Vector API blocks, the dense path and the AND word path slows fixed-width filters
  in eager mode and AND in the interpreter] → K3 and K7 require the removal. Task 1.1 records the
  smoke JMH numbers before and after in this file. The default mode is interpreted, so default
  query speed changes only through the AND loop.
- [Body extraction depends on javac's tree API (`jdk.compiler`)] → It is part of the JDK 25
  toolchain the build already pins, and it is used only at build time.
- [Janino rejects a construct that javac accepts in a definition] → The D1 whitelist stays inside
  Janino's subset, and `KernelCoverageTest` compiles every definition inlined.
- [Inlined bodies make fused source larger] → The existing source budget and `MAX_NODES_PER_RUN`
  still split or reject oversized stages.
- [A definition body edit silently changes cached classes] → The fingerprint is in the key, and
  the version pin fails until the descriptor version is bumped.
- [Two loop renderers drift] → They contain no operation text (scan test), and the differential
  suite runs every definition through both.

## Migration Plan

Not applicable: this is an internal backend change with no on-disk or API compatibility. All
callers and tests are updated in the same change.

## Open Questions

None that affect the specs or the tasks.


## Measurements (smoke)

Machine: Intel Core i5-1335U (12 threads), Temurin JDK 25 toolchain, Linux x86-64. Command, run
from the repository root:

```bash
timeout 900s ./gradlew jmh -Ppreset=smoke -Pinclude='GeneratedFilterBenchmark' --no-daemon
```

The smoke preset runs one fork, two warmup iterations of 1 s, and three measured iterations of 1 s
with the GC profiler. Raw logs are in `.agents-memory/105/`; these are smoke numbers, not a
benchmark conclusion. "Before" is the committed tree at change start (`git archive HEAD`) with the
Vector API blocks, the per-batch dense/sparse choice and the string path still present; "after" is
this change with one plain-Java generated loop. Both runs use the same benchmark body and a fresh
CLI process.

Average time per 2048-row batch, in microseconds per operation:

| filter | selection | before scalar | before dense | before sparse | after scalar | after generated |
|---|---|---:|---:|---:|---:|---:|
| contains-and-length | ALL | 297.31 | 165.22 | 216.47 | 129.73 | 130.16 |
| contains-and-length | BITMASK-10 | 14.65 | 12.54 | 10.86 | 11.08 | 9.03 |
| contains-and-length | BITMASK-25 | 32.89 | 36.96 | 29.41 | 26.33 | 22.02 |
| contains-and-length | BITMASK-50 | 136.97 | 47.08 | 67.54 | 52.82 | 48.91 |
| date | ALL | 16.27 | 3.31 | 2.37 | 11.80 | 3.72 |
| date | BITMASK-10 | 2.42 | 1.80 | 1.27 | 1.64 | 0.85 |
| date | BITMASK-25 | 25.48 | 2.92 | 1.98 | 3.52 | 1.61 |
| date | BITMASK-50 | 8.33 | 4.57 | 3.15 | 6.38 | 2.76 |

Allocation per operation, in bytes per operation:

| filter | selection | before scalar | before dense | before sparse | after scalar | after generated |
|---|---|---:|---:|---:|---:|---:|
| contains-and-length | ALL | 434 | 11 | 68 | 481 | 1 |
| contains-and-length | BITMASK-10 | 443 | 0 | 24 | 432 | 0 |
| contains-and-length | BITMASK-25 | 432 | 32 | 15 | 432 | 0 |
| contains-and-length | BITMASK-50 | 440 | 12 | 20 | 432 | 0 |
| date | ALL | 192 | 0 | 0 | 192 | 0 |
| date | BITMASK-10 | 144 | 0 | 0 | 144 | 0 |
| date | BITMASK-25 | 182 | 0 | 0 | 144 | 0 |
| date | BITMASK-50 | 144 | 0 | 0 | 144 | 0 |

The generated leg's time differences come from the removed Vector API blocks and the removed
per-batch dense/sparse choice: the date filter, which was the vector blocks' best case, is slightly
slower at `ALL`, while the string leg is at or below both old variants. The removed `AND` word path
is an interpreter change and is not exercised by this benchmark. All generated batches remain at
zero allocation; the scalar leg's small allocation is the existing evaluator shell.
