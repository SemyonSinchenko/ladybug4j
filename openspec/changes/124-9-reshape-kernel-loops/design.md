# Design

## Context

- **Definitions.** Change 105 made every scalar operation a per-value definition. The build
  generates one interpreter kernel class per (operation, physical input types), and fused stages
  inline the same definition bodies.
- **The single-flavor trick.** To keep one flavor (K7), the interpreter reads operands through
  `Operand` with `(position & rowMask) | fixedRow`. Flat operands use `rowMask = 0`. Results are
  written per row through `VectorView`/`Validity` bit setters, and a filter is compare, then
  `Selections.select`, then `SelectionWriter.publish*`, which validates.
- **What the microbenchmarks show** (laptop, `.agents-memory/loop-shape-research/`):
  - the current shape costs 9.8 ns/row; a branch-free variant of it 2.35; the clean contract 0.58;
    word-at-a-time bitmask output 0.42–0.51; a Vector API compare into a bitmask 0.21;
  - arena kind and read-only input segments cost nothing;
  - session liveness is hoisted.

## Goals

1. Per-row filter, compare and arithmetic loops within about 1.5× of native on the typed
   experiment's fixed-width shapes (interpreted), and within about 1.2× when fused.
2. The same definitions and the same semantics: values, nulls, three-valued logic, error order.
3. No growth in generated class count, and bounded growth in method count and bytecode within the
   existing budgets.

## Decisions

### D1. Batch facts and dispatch

- **Facts.** `flatness[i]`, `mayHaveNulls[i]` for each operand, and `selectionForm` (`ALL`,
  `INDEXED`, `BITMASK`). These are known exactly when the batch view is obtained.
- **Dispatch.** A kernel's `execute` does one `switch` over a packed fact code, then calls a
  static loop method for that combination.
- **Combinations.** Generated eagerly for up to two operands:
  - flatness: 3 combinations (unflat, unflat; unflat, flat; flat, unflat — all-flat is a single
    evaluation);
  - nulls: 2 per operand (4 per binary kernel);
  - selection form: 3.

  That is at most 36 loops for a binary kernel.
- **Shared bodies.** Loop bodies are emitted from shared templates. Rare combinations (for
  example both operands nullable with `INDEXED`) may share a general loop, and the generator
  records which combinations it specialized.
- **Size check.** The bytecode and source budgets of the emitter apply per class, and task 2.3
  measures the jar-size growth.

Alternative: generate per combination lazily with Janino at runtime. Rejected, because the
interpreter must not depend on runtime compilation (change 107 tiering).

### D2. Loop shape

```java
static int lessThanConstIndexedOut(MemorySegment a, long aBase, long c, int count,
                                   MemorySegment selOut) {
  int k = 0;
  for (int i = 0; i < count; i++) {
    long v = a.get(LE_LONG, aBase + ((long) i << 3));
    selOut.set(LE_INT, (long) k << 2, i);
    k += (v < c) ? 1 : 0;
  }
  return k;
}
```

- Segments, bases and counts are parameters or final locals. The loop contains no field loads, no
  calls other than inlined definitions, and no data-dependent branches for fixed-width compares.
- `INDEXED` input reads positions from the selection segment (a gather) and writes survivors
  branch-free.
- `BITMASK` input, for an operation that cannot fail: evaluate all 64 lanes of a word densely, then
  `out = cmpBits & selWord & validWord`.
- `BITMASK` input, for a fallible operation (one with a failure companion): iterate the set bits of
  each word, writing results to a word in a register.

### D3. Word-at-a-time outputs

- **Boolean and validity outputs.** Accumulate 64 bits in a `long` and store once per word, as
  `word |= (long) r << (i & 63)` with a store when `i & 63 == 63`, plus a tail store.
- **Null propagation.** For non-null-producing operations, the output validity is the AND of the
  input validity words (strict nulls).
- **Kleene logic.** `AND`, `OR` and `NOT` work over value and validity words with the
  three-valued truth tables, word-wise.

### D4. Trusted publish

- `SelectionWriter` gains `publishTrusted(count)` for writers filled by a generated loop that
  writes strictly increasing in-domain positions by construction.
- Validation still runs:
  - in the checked lifetime mode;
  - in the differential tests;
  - on every path not generated from the contract.
- "Invalid written positions" stays true for untrusted writers.
- Bitmask tail clearing stays, because it is word-cheap.

### D5. Dense evaluation over bitmasks, and unselected reads

- **Which operations qualify.** Dense evaluation reads unselected fixed-width lanes within the
  batch's bounds. It is allowed only for operations whose definition is total: no failure
  companion, no division, no conversion.
- **Discarded results.** The results of unselected lanes are masked away, and nothing is written
  outside the batch.
- **Never dense.** Variable-width inputs (offsets, string bytes) and nested children are never
  read densely. "Unselected garbage is ignored" stays true for them.
- **Fallible operations** keep the deferred first-error protocol. They evaluate only selected
  rows, so no error is raised for an unselected row.

### D6. Fused stages

- `StageEmitter` emits the same dispatch at region entry and counted loops per combination.
- Inlined definition bodies are unchanged. Validity and Boolean results are written per word.
- `f$.outNulls` becomes a local word.
- The fused per-region limits (method size, bytecode budget) still apply. A region that would
  exceed them with all combinations uses the general loop for the rare ones.

### D7. Monomorphic segments

- `VectorView.EMPTY`, the zero-length branches in `ArrowSegments` and `BufferLease.slice`, and
  `StageFrame.EMPTY` use one native zero-length segment.
- An architecture test forbids `MemorySegment.ofArray` in main sources outside test fixtures and
  the documented API-boundary helpers.

### D8. Block bit-unpacking

- A build-time generator emits `unpack32_w{1..64}`, one per width: fully unrolled over a 32-value
  chunk, reading little-endian words from a final local segment.
- The frame-of-reference offset and sign handling are applied in a second tight loop.
- The per-value path stays for page edges.
- Equivalence is tested against the per-value decoder for every width, offset and edge, and
  against the native fixtures.

### D9. Internal-ID fill

- When the positions of a scan batch are an identity run, offsets are written as
  `start + i` in one counted loop.
- The table-ID buffer of a single-table batch is filled once per batch with a bulk fill.
- `count(*)` over a scan does not materialize IDs when no consumer reads them. The mapper already
  knows this from the projection.

### D10. Vector API compare kernels (phase-gated)

- A `CompareToBitmaskKernels` class covers fixed-width comparisons with a flat constant:
  `LongVector.compare` → `VectorMask.toLong()` → AND with the selection and validity words.
- The interpreter uses it only through the D1 dispatch, for the `(unflat, flat)` combination with
  `ALL` or `BITMASK` input.
- It ships only with a record in `docs/not-for-humans/kernel-decisions.md`. The record states the
  JMH configuration, machine, densities and selections, and the measured win over the D2 scalar
  loop. If the win is under 1.5× on AWS, the kernel is removed.
- K3 stays: no Vector API in fused stages.

## Experiment and gate

**Phase 1: JMH.** Focused cases on AWS for numbers, laptop for proportions. `x < c`, `x + y`,
`a AND b` (Kleene), bit-unpack per width, and an ID fill. Each runs:
- in the current shape and the new shape;
- for each selection form;
- at selectivities 0.5 %, 10 %, 50 % and 95 %;
- with nulls 0 % and 10 %.

**Phase 2: differential.** The row reference evaluator against interpreted, against fused, and
against Vector API kernels for every combination of facts, with:
- tails of 0, 1 and 63 rows;
- slices with a non-zero, unaligned base;
- nulls in every operand;
- errors at selected and unselected rows.

**Phase 3: AWS gate.** One session, HEAD against the change interleaved per cell:
- the typed experiment (`types-small` all queries at 1 worker, core queries at 4 workers;
  `types-medium` core queries);
- LDBC SF0.1 and SF1 at 1/4 workers;
- `LdbcExecutionBenchmark` in interpreted and eager modes;
- warm-up long enough for C2 to settle on one CPU.

| ID | Hypothesis |
|---|---|
| G1 | typed filter and expr gap to native at most 2× interpreted and at most 1.5× eager (now 4.4/2.3 interpreted, about 2 eager) |
| G2 | typed scan gap at most 2× |
| G3 | no LDBC query slower beyond its spread |
| G4 | identical results everywhere |
| G5 | generated jar size growth at most 30 % |

**Kill criterion.** A specialization that does not win in Phase 1 is collapsed into the general
loop.

## Risks / Trade-offs

- **[Code growth]** → shared templates, a general loop for rare combinations, and measured size
  (G5).
- **[Semantic drift between combinations]** → every combination is generated from the same
  definition, and the differential tests cover all of them.
- **[Dense evaluation hides an error]** → only total definitions are dense (D5). The descriptor
  states totality, and a test fails if a fallible definition is marked total.
- **[Trusted publish masks a generator bug]** → validation in the checked mode and the
  differential tests. The trusted path is limited to generator-proven loops.
- **[Unaligned or sliced bases defeat vectorization]** → correctness is unaffected. The
  `INDEXED`-output loop does not vectorize anyway; word outputs do not depend on alignment.

## Open questions for the maintainer

- Approve narrowing K7 to "no density- or statistics-based choice; dispatch per batch on exact
  facts is allowed", and the README edit.
- Approve the AGENTS.md edit that moves `kernel-decisions.md` to this change.
- Decide the fate of change 132 (re-scope or drop) and the scope of 129 after this change.
