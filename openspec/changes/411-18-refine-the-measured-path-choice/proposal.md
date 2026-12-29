# Proposal: Refine the measured path choice

Status: draft stub. Codegen block, from change 411-7 (2026-12-29), whose proposal items were built
in a narrower form. Each item lands only with a measured win.

## Why

411-7 chooses per morsel by decaying ns per row (regions) or per batch (operator stages), a 10 %
margin and every 32nd morsel of a key or binding on the other path; the averages decay 0.9 per flush.
Left from its proposal and its gate:

- LSQB q2's `INTERSECT_BUILD` stage (one row per batch, about 124 flushes per morsel) still mixes
  paths, about 58 % generated on a laptop profile, although interpreted measured faster (245 against
  313 ns per batch); each path's average reflects mostly its latest morsel. Gate run 3: q2 1.05 of
  interpreted (eager 1.07).
- Dense and sparse batches are averaged together.
- Exploration is a fixed morsel rate, not bounded by a share of measured time (proposal: 2 %).
- Averages are per key (regions) or per binding (operators), not per planned form, so one key serves
  tables, selectivities and selection forms with different winners.
- Kernel flavours (scalar or vector) are not variants of the choice.
- The profile counts switches back but not the reason of each switch.

## What Changes

Candidates, measured one at a time: decay per morsel instead of per flush, or a longer hysteresis;
averages split by an exact batch fact (selection form and count); exploration bounded by a time
share; per-planned-form memory that starts on the last winner; reasons in the profile.

## Gate

AWS: LSQB q2 within noise of interpreted; no other cell worse than 411-7 beyond noise.

## Capabilities

codegen/fused-stages (modified: "Morsel-boundary switch", "Measured time without per-row cost").
