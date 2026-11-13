# Proposal

Depends on: 124-4-harden-benchmark-harness-limits-and-typed-data (the typed dataset and harness
the gate uses). It also builds on the archived kernel emitter and tiering (changes 105–107) and the
selection model (stage 15, change 118.1). It is independent of 124.8 and may run before or after
it.

Evidence: `docs/not-for-humans/benchmark-2026-11-checkpoint.md` sections 5.2 and 7.

## Why

Per-row work in Ladybug4j is 3–10× slower than native on fixed-width paths. On the change 124.1
typed experiment (1 M–10 M rows, fixed cost under 10 %):

| Shape | Ladybug4j ÷ native |
|---|---|
| scan | 3–7× (i64 4.9 vs 1.4 ns/row) |
| filter | 4.5–12× |
| aggregate | 2.4–15× |
| expression, interpreted | 4–10× |
| expression, eager fused | 1.4–2.8× |

In the filter and expression loops, 44–70 % of the JFR samples sit in FFM `checkBounds` and
`checkReadOnly`.

A laptop microbenchmark of `x < c` producing a selection over 1 M INT64 rows shows that FFM is not
the cause (smoke, relative only):

| Loop | ns/row |
|---|---|
| current interpreted shape | 9.8 (50 % pass), 4.1 (0.5 % pass) |
| clean FFM loop: final local segment, counted int loop, one pass, branch-free | 0.58 |
| `long[]` | 0.36–0.69 |
| raw Unsafe | 0.45–0.56 |
| Vector API compare into a bitmask | 0.21 |

Arena kind made no difference. The checks remain because of how our code indexes:

1. **Non-linear indexes.**
   - `Operand` reads `(position & rowMask) | fixedRow` (`Operand.java:79-81`). This trick lets one
     kernel flavor serve flat and unflat inputs, but C2 eliminates range checks only for `a*i + b`
     indexes.
   - Validity and Boolean bits are addressed as `bit >>> 3` (`Validity.java:27-43`,
     `VectorView.java:341-347`).
2. **Two data-dependent branches per row:** `setValid`/`setNull`, and `if (passes)` in
   `Selections.select`.
3. **A byte read-modify-write per Boolean result**, a loop-carried dependency.
4. **Three passes per filter.** Compare, select, then `SelectionWriter.publishIndexed`, which
   re-validates every position: 5–15 % of samples.
5. **Fused stages loop** `while (bits != 0)` with `numberOfTrailingZeros` (`StageEmitter.java:189-200`),
   which C2 does not treat as a counted loop, and write per-row bits (`:571-620`). This is why
   eager stops at 1.4–2.8× of native.
6. **Polymorphic segment call sites.** Zero-length heap segments (`VectorView.EMPTY`,
   `ArrowSegments:33`, `BufferLease:117`) mix heap and native segments at one call site.
7. **Bit-unpacking one value at a time** (`Codecs.java:742-775`). Native uses FastPFor's unrolled
   32-value routines.
8. **The count scan's ID fill.** It writes table ID and `start + positions[i]` with two stores per
   row, even for identity positions (`ChunkedNodeGroup.java:476-482`).

Native v0.22.1 filters with an AVX2 compare, `movemask`, and compaction straight into the
selection (`simd_filter_avx2.cpp:128-153`), or with the branch-free `buf[n]=pos; n+=r`
(`binary_function_executor.h:188-197`).

The accepted change-104 outcome K7 ("change 105 emits one flavor; execution does not choose a
variant per batch") is the reason for item 1. K7 measured a chooser that picked variants by
density and lost 23–50 % on mixed densities. It did not measure dispatch on exact batch facts.
This change narrows K7, which AGENTS.md already allows: "Kernels with several flavors choose per
batch from exact batch facts, never per row".

## What Changes

- **The kernel loop contract**, for build-time interpreter kernels and fused stages alike:
  - A kernel is entered once per batch. It dispatches on exact batch facts:
    - flat or unflat for each operand;
    - may-have-nulls or all-valid for each operand;
    - the selection form (`ALL`, `INDEXED`, `BITMASK`).
  - It then runs a loop specialized for that combination. There are no density heuristics and no
    choice per row.
  - Every loop reads final local segments, base offsets and counts, uses a counted int index, and
    addresses each value as `base + (i << k)`. A flat operand is read once before the loop.
  - Filters write the selection in **one branch-free pass**:
    - `INDEXED` output via `out[k] = i; k += r`;
    - `BITMASK` output as 64 result bits built in a register, ANDed with the input word and the
      validity word, and stored once.
  - Boolean and validity outputs are written **one 64-bit word at a time**. No per-row bit
    read-modify-write remains in interpreted kernels or fused stages.
  - Over a `BITMASK` input, a fixed-width operation that cannot fail is evaluated densely over all
    64 lanes, then masked. Fallible operations keep a selected-rows-only loop, so the deferred
    first-error protocol is unchanged.
- **Trusted selection publish.** A generated kernel whose loop proves ascending, unique,
  in-domain positions publishes only the count. Positions are re-validated in the checked
  lifetime mode, in the generated-versus-scalar differential tests, and on every untrusted path.
- **Fused stages** use the same contract: counted loops, word-at-a-time outputs, and the
  dispatch on batch facts once per batch at the region boundary.
- **Monomorphic segments.** Zero-length segments become native (`MemorySegment.NULL`-based), so
  hot call sites see one segment class.
- **Storage decode:**
  - block bit-unpacking with per-width, fully unrolled routines generated at build time from one
    definition, per 32-value chunk, as native does. The per-value path remains for page edges.
  - an identity-run fast path for internal-ID fill, with the constant table-ID buffer filled once
    per batch.
- **Vector API compare kernels**, phase-gated. A compare-into-bitmask kernel for fixed-width
  comparisons ships only with a decision record in `docs/not-for-humans/kernel-decisions.md`.
  This change creates that file, which change 129 continues. The record must show the measured win
  over the scalar one-pass loop under C2 for the stated densities and selections.
- **Verification:**
  - differential tests for every combination of facts, tails, slices and unaligned bases;
  - allocation-budget tests;
  - focused JMH;
  - an AWS A/B gate on the typed experiment and on LDBC SF0.1/SF1.

## Stale requirements in older specs must be updated in this change

Several main-spec requirements encode the old single-flavor, select-only-selected-rows,
validate-every-publish model. This change MUST update every one of them through a spec delta in
the same change. It must not leave contradicting text in the main specs. Known stale text (task 6
searches for more):

| Spec | Requirement | Why it is stale | Delta |
|---|---|---|---|
| `codegen/kernel-emitter` | Build-time generated interpreter kernels | "one loop per selection form that calls the definition per selected row" | MODIFIED: loops per exact batch facts, one-pass filters |
| `codegen/kernel-emitter` | Plain Java generated stages | "one form per region, with no per-batch choice between variants"; scenario "One form per region" | MODIFIED: one region class whose loops are chosen per batch from exact facts; Vector API still only with a decision record |
| `codegen/query-specific-simd` | Selection forms, tails, and slices | "through one loop shape for every selection form, and SHALL NOT read an unselected position" | MODIFIED |
| `expression/scalar-engine` | Selection forms, tails, and slices | "Unselected positions SHALL NOT be read" | MODIFIED: fixed-width inputs of operations that cannot fail may be read densely within batch bounds; variable-width and offset inputs never |
| `common/vector-memory` | In-place selection writer | "publish only after validating ordering, uniqueness, and domain bounds" | MODIFIED: trusted publish for proven generated loops; validation in checked mode and on untrusted paths |
| `common/vector-memory` | (new) Native segments on hot paths | — | ADDED |
| `storage/native-node-scan` | (new) Block bit-unpacking | — | ADDED |

Outside the specs, this change also updates:
- `openspec/README.md`: the K7 line in "Accepted outcomes", and the kernel-decisions invariant
  ("change 129 and later" becomes "change 124.9 and later");
- AGENTS.md: "kernel-decisions.md (introduced by change 129)" becomes 124.9; this is proposed for
  the maintainer's approval;
- `docs/not-for-humans/INDEX.md`: already updated;
- the proposals of changes 129 and 132. 132's per-batch choice by exact facts is delivered here,
  and its density-based choice remains rejected by K7. The maintainer re-scopes or drops 132.

## Non-goals

- Choosing flavors per batch by density or statistics. That remains K7-rejected.
- Fusing operators beyond expression regions (changes 134, 142).
- Extend-call fixed costs and primary-key lookup batching. These are separate candidates in the
  report.
- The memory lifetime model (change 124.8).

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `codegen/kernel-emitter`, `codegen/query-specific-simd`, `expression/scalar-engine`,
  `common/vector-memory`, `storage/native-node-scan`: the requirements in the table above.

## Impact

- **`expression`:** `InterpreterKernelGenerator`, `Operand`, `Selections`, and the generated kernels.
- **`codegen`:** `StageEmitter`, `KernelEmitter`.
- **`common/vector`:** `Validity`, `VectorView`, `SelectionWriter`, the empty segments.
- **`storage`:** `Codecs`, `IntegerBitpacking`, `ChunkedNodeGroup`, plus a build-time unpack
  generator.
- **Docs:** `docs/not-for-humans/kernel-decisions.md` (new), `openspec/README.md`, AGENTS.md (with
  approval).
- **Tests and JMH:** differential, allocation, and focused JMH in `expression`, `codegen` and
  `storage`.
- No `support-matrix.json` entry changes status.
