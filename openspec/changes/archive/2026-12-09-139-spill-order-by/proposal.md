# Proposal

Depends on: 138-spill-aggregate-and-distinct.

Status: applied 2026-12-08 (design.md, tasks.md, spec delta); refreshed the same day (see "Review 2026-12-08").

## Why

A full `ORDER BY` over large inputs must complete under the budget. Today the sort's state grows
with its input and fails with `LBJ-processor-memory-limit`. The state was built to be spilled (change
45 design D2, D4 and D7): each worker appends into a `SortRun` whose payload, weight, list-store and
key-record columns are Arrow-shaped (order-by "Arrow-shaped sort state"), and the result scan already
merges sorted runs with a loser tree and releases each run when it is exhausted.

## What Changes

- **Spill unit:** a sealed, sorted run. Past its grant (change 137), at a batch boundary, a worker
  sorts and seals its current run and spills its largest sealed runs as Arrow IPC (key records,
  payload columns, factorized payload list stores in their Arrow list layout, weights), then starts
  a new run; a denied reservation may also steal sealed runs. During the merge, the read-back
  windows are pinned and the rest of each run stays spillable.
- **Merge:** the existing loser-tree merge reads runs from memory and from spill files through
  bounded read-back windows. When the run count exceeds a bounded fan-in, runs are merged in passes
  into new spilled runs.
- **Top-k never spills:** its state is bounded by `max(10 240, 2 × (skip + limit))` rows plus one
  batch (order-by "Bounded top-k state"). An order-by whose window overflows runs as a full sort and
  can spill.
- **Unchanged contracts:** the tie contract (any arrangement of tied rows; one worker gives the same
  sequence across runs), null placement, the skip and limit window, and factorized payloads stay
  factorized.
- **Profile:** spilled runs, spilled bytes, merge passes.
- **Tests:** identical results with tiny limits for every order-key form (fixed width, strings,
  nested keys, `DECIMAL`, `INTERVAL`, temporal); ties under the tie contract; factorized payloads;
  multi-pass merges; cancellation during a run write and during the merge; no spill file or leak
  left on any path.

## Non-goals

Sort code generation: the full sort and the merge stay interpreted (change 136 design D2); the
opt-in generated top-k stage (rule `GeneratedTopK`) is unaffected because top-k never spills.

## Review 2026-12-08

- The draft's "Generated variants" bullet does not apply: change 136 generates no full-sort stage,
  and its only order-by stage, the top-k stage, is opt-in and never spills.
- The draft cited "ties under the change 45 contract"; the binding text is the main-spec "Tie
  contract" (any arrangement of tied rows is correct; one worker repeats its sequence), which a
  spilled run must keep.
- Nested sort payloads and keys (108-112), `INTERVAL` keys (144) and the one-order-key-encoding rule
  postdate the draft.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/order-by`: external sort; "Order-by memory accounting and limit" changes from failing
  to spilling when a spill directory is configured; the purpose's change-139 wording.

## Impact

`processor` (order-by sink, run sort, scan), support metadata of `ORDER_BY`.
