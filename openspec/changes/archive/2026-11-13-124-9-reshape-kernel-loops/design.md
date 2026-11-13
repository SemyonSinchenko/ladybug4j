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

## Maintainer decisions (2026-11-13)

The maintainer approved the following on 2026-11-13, together with authority to edit every file
the change needs (AGENTS.md, `openspec/README.md`, main specs through deltas, draft proposals):

- **K7 is narrowed.** No variant is chosen by density, statistics, or any estimate; a kernel or
  region may dispatch once per batch on exact batch facts (operand flatness, operand
  may-have-nulls, selection form). The README "Accepted outcomes" K7 line is updated.
- **AGENTS.md** names this change, not change 129, as the one that introduces
  `docs/not-for-humans/kernel-decisions.md`.
- **Change 132** is re-scoped: its per-batch choice on exact facts, forced-variant test mode, and
  per-variant differential tests are delivered here. What remains is a choice between flavors by
  measured crossover thresholds on exact facts that are not structural (selection density, null
  count, ASCII flag, lengths); it stays subject to K7 and to the change 129 records, and the
  maintainer may drop it when change 129 reports no multi-flavor kernel.
- **Change 129** keeps its per-kernel inventory and decisions, and continues
  `kernel-decisions.md` instead of creating it. The D10 compare kernel's record is written here.
- **Gate instance:** `ec2-100-54-94-167.compute-1.amazonaws.com` for task 7.2.

## Implementation decisions (2026-11-13)

Decisions taken while implementing, with the numbers behind them:

- **Combinations specialized (D1).** Dense loops exist for one unflat operand and for two operands
  that are unflat-unflat or unflat-flat. A flat left operand against an unflat right one, all-flat
  operands, `INDEXED` selections, and fallible kernels over `BITMASK` or nullable `ALL` batches run
  a per-row loop over the selected positions. Every kernel's Javadoc records its dense combinations.
- **Kernels with dense loops.** A kernel gets dense loops only when its definition is total or costs
  one unit per row (`KernelDescriptor.costPerRow() == 1`): 1 or 2 fixed-width or Boolean operands,
  a fixed-width or Boolean result, null rule `PROPAGATE`, `THREE_VALUED_AND`/`OR`, or
  `NEVER_NULL_INPUT_SENSITIVE`. Costlier fallible definitions (decimal rescales, floating-to-integer
  casts) spend their time in the definition and run only dense over `ALL` batches without nulls
  anyway.
- **Size (task 2.3, G5).** Expression jar at HEAD 5692753: 1 878 959 bytes; generated
  `*Kernel.class` entries 1 173 932 bytes compressed. With all three flatness combinations and dense
  loops for every fixed-width kernel the jar grew 39 %; dropping the flat-left combination and
  restricting dense loops as above gives 2 419 737 bytes, **+28.8 %** (generated kernel classes
  +45.6 % compressed). Class count is unchanged (585 kernels).
- **Kernel API.** One `Kernel.run(..., mode)` entry point serves results and one-pass filters
  (`KernelLoops.RESULT`, `INDEXED`, `BITMASK`), so each class has one dispatch. Per-row loops report
  a two-bit code per row to `RowOutput`, which stores validity, Boolean values, or survivors one
  word at a time.
- **Totality (D5).** `KernelBody.total` is decided by the body extractor from the definition's
  syntax tree: not fallible, no `/` or `%`, and only calls to an allowlist of JDK methods that
  cannot throw. `KernelDescriptor.total()` additionally requires `ErrorBehavior.NEVER`.
- **Emitter.** When every validity expression is the literal `true`, `KernelEmitter` renders the
  definition without validity locals or a branch; dense loops apply validity word-wise. The emitter
  version is 2.
- **Fused stages (D6).** Each rows run hoists its input columns into final locals and chooses, from
  the exact selection form at run entry, a counted loop over each word's positions (`ALL`) or the
  set-bit loop (sparse masks). Boolean and validity outputs and scratch are stored once per word;
  the output null flag is a local. A region over its source budget with both loops renders only the
  set-bit loop. Dense evaluation of unselected lanes is not used in fused stages.
- **Test harness.** `RandomBatch` seeded `java.util.Random` with 0, 1, 2, ...; the correlated first
  draws gave every seed of 0..199 the same capacity (65 rows), so the differential suites never saw
  2048-row batches or 63-row tails. The seed is now scrambled; every differential suite passes with
  the wider coverage.
- **Count scans (D9).** The mapper marks a node scan whose only consumer is a key-less aggregate of
  non-distinct `count(*)`; its ID slot becomes `NodeTableSource.UNREAD_ID_COLUMN_ID`, which the
  native scan does not write.

## Gate report

### Phase 1, laptop proportions (provisional, 2026-11-13)

Scope: maintainer laptop container, JDK 25, JMH `smoke` preset (1 fork, 2x1 s warm-up, 3x1 s
measurement, GC profiler), one 2048-row batch per operation, HEAD 5692753 exported to a scratch tree
and the change, run one after the other. Proportions only; numbers come from the AWS gate.

| Case (`KernelLoopBenchmark`, ns/batch) | HEAD | change |
|---|---|---|
| `x < c` filter, `ALL`, no nulls, 10 % / 50 % pass | 11 649 / 7 587 | 2 511 / 3 717 |
| `x < c` filter, `ALL`, 10 % nulls | 20 620 / 21 132 | 2 396 / 2 989 |
| `x < c` filter, `BITMASK` 10 % / 50 %, 10 % nulls | 2 101 / 8 332 | 1 138 / 1 709 |
| Kleene `AND`, `ALL`, no nulls / 10 % nulls (10 %) | 10 551 / 20 928 | 2 841 / 4 621 |
| Kleene `AND`, `BITMASK` 10 %, no nulls | 1 220 | 2 834 (dense over every lane) |
| checked `x + y`, `ALL`, no nulls | 3 308 | 2 222 |
| checked `x + y`, `ALL`, 10 % nulls | 20 076 | 17 318 (per-row loop) |
| checked `x + y`, `BITMASK` 10 % / 50 %, no nulls | 748 / 2 656 | 736 / 2 607 |

Bit-unpacking one page into 8-byte slots (`BitUnpackBenchmark`, ns/page, no frame of reference):
widths 13 / 17 / 32 / 45 / 64 went from 9 936 / 6 312 / 3 416 / 2 391 / 1 696 to 4 616 / 2 936 /
2 154 / 1 207 / 217; widths 3 and 8 are within the run noise. The ID fill (`IdFillBenchmark`, 2048
rows) went from 1 206 to 412 ns. The D10 Vector API compare (`CompareToBitmaskBenchmark`) took
353-357 ns against 721-2 021 ns for the D2 scalar word loop (2.0-5.7x).

Findings: the dense loops win over `ALL` selections and nullable inputs; a total kernel evaluated
densely over a sparse `BITMASK` loses to the former per-row loop (Kleene `AND` at 10 % density),
which K7 does not let a batch avoid by density. The first per-row output recorded every valid row
and made checked arithmetic over a bitmask 2-3x slower; fixed-width per-row loops now record only
null rows, which restored HEAD's cost.

### Phase 3, AWS gate (partial, 2026-11-13)

**Scope.**
- One `c7i.4xlarge`-class instance (`ec2-100-54-94-167`, 16 vCPUs), kit profile `gate-124-9`.
- Base tree `5692753` (HEAD before the change) against the change, interleaved per cell with the
  first tree alternating. C1E and C6 were disabled for the session and restored afterwards.
- Calibration 1 passed the noise rule (session stable).
- Cells:
  - `types-small`, all 202 queries at 1 worker (on 4 CPUs) and the 92 core queries at 4 workers;
  - interpreted and eager on both trees, beside native;
  - one fork per cell, typed-experiment settings (2-5 s warm-up, 10 runs).
- Raw data: `.agents-memory/124-9/aws/` (not committed).

**Maintainer decision (2026-11-13).** The session was stopped after the typed `small` phase. G3
(LDBC SF0.1 and SF1), the AWS micro-benchmarks, and the D10 decision move to the full
measurement suite that follows changes 124.8 and 124.9 (change 124.10).

**Results, change / base (geometric mean of warm medians):**

| Cell | Interpreted | Eager | Slower beyond spread (int / eager) | Checksums |
|---|---|---|---|---|
| 1 worker, 202 queries | 0.642 (139 faster) | 0.905 (106 faster) | 8 / 16 | all equal |
| 4 workers, 92 core queries | 0.715 (28 faster) | 0.906 (3 faster) | 0 / 9 | all equal |

**Gap to native by shape at 1 worker (base -> change):**

| Shape | Interpreted | Eager |
|---|---|---|
| filter (67) | 4.05 -> 1.50 | 2.23 -> 1.94 |
| expr (19) | 2.21 -> 1.08 | 0.72 -> 0.70 |
| scan (27) | 2.22 -> 1.88 | 2.17 -> 1.73 |
| topk (22) | 3.56 -> 3.19 | 3.56 -> 3.24 |
| agg (19) | 3.95 -> 3.84 | 3.92 -> 3.88 |
| group (20) | 2.47 -> 2.44 | 2.46 -> 2.40 |
| extend (4) | 9.75 -> 9.51 | 8.95 -> 9.14 |
| distinct (19) | 0.62 -> 0.61 | 0.62 -> 0.61 |
| all (202) | 2.77 -> 1.78 | 2.03 -> 1.84 |

At 4 workers (core queries): filter 3.61 -> 2.14 interpreted and 2.36 -> 2.05 eager; expr 2.38 ->
1.24 and 0.81 -> 0.77; scan 2.51 -> 1.91 and 2.40 -> 1.90.

**Hypotheses.**

| ID | Result | Label |
|---|---|---|
| G1 | Filter at 1 worker: 1.50x interpreted (at most 2x: holds), 1.94x eager (at most 1.5x: fails). Expr: 1.08x / 0.70x (holds). At 4 workers the interpreted filter is 2.14x. | fact |
| G2 | Scan 1.88x / 1.73x at 1 worker, 1.91x / 1.90x at 4 workers (at most 2x: holds). | fact |
| G3 | Not measured here; moved to change 124.10. | - |
| G4 | Identical checksums in every cell. | fact |
| G5 | Expression jar +28.8 % (at most 30 %: holds). | fact |

**Slower queries.**
- The cells slower beyond their spread are mostly within 1.20x: scans of long strings (`sl`) and
  aggregates.
- A few single-fork outliers were 2-4.7x slower: eager `ts-filter-1`, `dec18-filter-1`,
  `dt-filter-10`, `dec18-expr`, and interpreted `dec18-scan`.
- A laptop rerun with two forks per tree does not reproduce them. For example, `dec18-filter-1`
  eager ran in 10.3 and 10.3 ms on the change against 9.5 and 15.4 ms on HEAD. They are labelled
  fork-to-fork JIT variance. Change 124.10 should measure typed cells with more than one fork.

**What remains (input to change 124.10).**
- Aggregates (3.8x), top-k (3.2x), and extend (9.5x) did not move. Their cost lies outside the
  expression loops: aggregate state, sort, and the per-call extend cost of the first checkpoint.
