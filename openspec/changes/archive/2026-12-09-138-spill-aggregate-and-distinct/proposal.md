# Proposal

Depends on: 137-add-spill-manager-arrow-ipc.

Status: applied 2026-12-08 (design.md, tasks.md, spec deltas); refreshed the same day against the tree after change 137 (see "Review 2026-12-08").

## Why

Aggregate and `DISTINCT` state can exceed the budget on real data: a grouped aggregate or a
`DISTINCT` over many keys fails today with `LBJ-processor-memory-limit`. The state was built to be
spilled without redesign (change 43 design D3 and D10, change 44): each worker appends into its own
hash partitions, a directory reset seals the partitions' runs, sealed runs are immutable and
Arrow-shaped, and the result scan merges, emits and releases one partition per morsel
(hash-aggregate "Merge one partition at a time").

## What Changes

- **Spill unit:** a worker's sealed runs of one partition: its chunks' key `RowBuffer`s, entry
  hashes, state columns, and the partition's `PartitionStrings` bytes for `MIN`/`MAX` string state.
  Each worker's partitions are one consumer under change 137's grants: past its grant, at a batch
  boundary, the worker resets its directory, seals, and spills its largest sealed partition runs as
  Arrow IPC until it is back within its grant; a denied reservation may also steal its sealed runs.
  After `combine`, published partitions waiting for the scan stay spillable, and the partition the
  scan merges is pinned.
- **`DISTINCT` aggregates** (`count(DISTINCT x)` and the like) keep one hash table per distinct
  aggregate (`AggregateWorker.distinctTables`); their partitions spill the same way.
- **Merge:** a partition's runs may be in memory or in spill files. The scan reads a spilled run
  back into spillable `EXECUTION` owners and merges it with the existing merge steps. A partition
  whose merged state still exceeds what can be reserved is repartitioned on further hash bits, in
  memory and spill files, and merged one sub-partition at a time. Hash bits 22-51 are free for this
  (directory slots use bits 0-21 at the maximum directory of `2^22`, partitions bits 52-59, tags
  60-63), so recursion is bounded by that budget and a configured depth; past either, the query
  fails with the managed memory error.
- **Unchanged contracts:** results equal the non-spilling results (hash-aggregate "Results
  independent of workers, partitions, and resets"); the distinct limit cap and early stop keep
  working, and a capped distinct never spills more than its input up to the cap; the ungrouped
  (simple) aggregate holds constant state and never spills.
- **Generated stages (change 136):** the generated key-hash and aggregate-update stages hold no
  state (136 design D1), so they need no spill code; the spill differential tests run in the
  interpreted, eager and adaptive modes.
- **Profile:** per operator, spilled bytes, spilled runs, stolen runs (from the consumers'
  counters of change 137), read-back bytes and repartition depth; a JFR event per spilled run with
  the operator, bytes, thread role (owner or steal) and duration (moved here from change 137, whose
  operators own no consumer).
- **Tests:** identical results with and without spilling, forced with tiny limits, for fixed-width,
  string, `INTERNAL_ID`, nested and graph-value keys and payloads; `DISTINCT` aggregates; skewed
  partitions; repartitioning; the depth limit; cancellation and failure during a spill write and
  during a read-back; no spill file and no leak left on any path; allocation budgets of the spill
  path per batch.

## Non-goals

Spilling sort and join (changes 139–140). Spilling the worker directory itself (it is bounded by
its maximum capacity). Spilling the simple aggregate.

## Review 2026-12-08

- The draft's "Generated variants" bullet assumed the generated stages might carry their own
  state; change 136 kept the operator's state as the only state, so the stages need tests only.
- `DISTINCT` aggregates (separate tables), `MIN`/`MAX` string stores, compact distinct entries
  (change 124.7), nested keys (108-112) and graph-value payloads (113-114) postdate or were not
  named by the draft; each is spill state now.
- The recursion's hash-bit budget was unstated; the current bit layout gives 30 free bits.
- The distinct limit cap with its early stop (change 44 and its follow-ups) must keep its contract
  under spilling.

## Capabilities

### New Capabilities
None.

### Modified Capabilities
- `processor/hash-aggregate`: spilling behavior; "Aggregate memory accounting and limit" changes
  from failing to spilling when a spill directory is configured.
- `processor/hash-table`: worker partitions spill and read back; the purpose's "later" wording.
- `common/memory-manager`: open runs stay within half the fair share, a consumer seals only for its
  open run, and a query-limit denial waits for its query's spills in flight (design D9, found by the
  first real consumer).

## Impact

`processor` (aggregate worker, scan, merge, hash table), support metadata of `AGGREGATE` and
`DISTINCT`.
