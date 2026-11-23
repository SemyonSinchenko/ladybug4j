# Proposal

Depends on: 135-16-investigate-extend-kernel-binding-cost (attribution of the generated extend predicate and
raising predicates in extends); 135-18-read-kernel-operands-outside-definitions (definitions on primitive
operands); 135-2-1-cut-relationship-column-decode-cost. Added by the maintainer on 2026-11-20. A spike: its
outcome is a measured decision; its prototype is kept only with a measured win.

## Why

Generated code sees only fully decoded vectors. `codegen` may not depend on `storage`
(architecture/ladybug-contracts "Module dependency invariants"; scenario "generated-code packages depending
on storage internals fail the build"), generated classes hold no storage state (query-specific-simd:84,
openspec/README.md invariants), and the one seam, `ScanRowFilter`, evaluates over a decoded `DataChunk`.
Decode is where the extend's time goes: predicate-column decode is 55 % of temporal `a01` against 4-20 % for
evaluation (change 135.2 D2); column decode is 41 %, of which unpacking is 4.7 % and per-run setup the rest,
over runs of 2.2 values on average (change 135.2.1). Fusion that starts after decode cannot reach that cost.
The maintainer's thesis case (AML scores: `DECIMAL` arithmetic, `CASE` scores and window predicates on every
edge) is exactly a decode-plus-predicate loop.

## What Changes

- **A storage-owned kernel contract** (in `common`, implemented by `storage`, consumed by generated code):
  decoded runs are handed to a kernel as call arguments (values segment, validity, run bounds, codec facts
  needed for the loop), and the kernel writes kept positions directly. Generated classes still hold no
  storage state in fields, and generated source never names storage internals: the edge is
  `storage` -> `common` kernel contract, not `codegen` -> `storage`.
- **Two prototype levels, measured separately:**
  - L1: the fused predicate reads the decoded runs in place (no copy into the scan chunk for predicate-only
    columns), one pass over the conjunction, kept positions out;
  - L2: unpack and predicate fused for the codecs that dominate the measured columns (bit-packed integers,
    constant, ALP for floating, the timestamp codecs), so values are compared as they are unpacked.
- **Cells (AWS, one session, native in the same session, at least two forks):** temporal `medium` and
  `large` (`a01`-`a06`, `b01`), fan-out `filter-10`, typed `extend`, and AML-shaped cells with depth-4+
  `DECIMAL`/`CASE` predicates on every edge (owned after change 135.16); interpreted, L1 and L2.
- **Recommendation for change 135.25:** keep L1 and/or L2 (for which codecs and predicate classes), with
  the numbers. The prototypes are reverted when this spike is archived; the maintainer decides in change 135.25. The rules a kept level needs (the architecture scenario above, query-specific-simd:84 wording) become spec
  deltas of a follow-up implementation change if kept.

## Non-goals

Node-scan fusion (follows only if the extend wins); Vector API inside the fused loop (decision records);
recursive extend (change 150).

## Capabilities

### Modified Capabilities
None in the spike (deltas only if a prototype is kept).

## Impact

`common` (kernel contract), `storage` (decode runs exposed through it), `codegen` (prototype emitter path),
`benchmark` (AML-shaped cells).
