# Design

## Context

Change 124.15, design sections "Hypothesis cells" (H4, H5, H5b) and "Worker-count regression
analysis": mechanism, evidence, and the requirements a fix must meet.

## Decisions

### D1. Work, not morsels

`PhysicalOperator.morselCount` becomes `exactWork(ExecutionContext)`: node scans report the rows
their morsels cover, hash-aggregate scans the rows of their non-empty partitions, accumulated-table
scans their rows; -1 keeps `min(threads, parallelism)`. Workers = `min(threads, ceil(work / W))`.

### D2. W by measurement

W from {16 k, 64 k, 256 k} rows, chosen by the gate under the default idle states first (the
instance defaults), with shallow states as a check; the decision and numbers go here.

### D3. Gate `gate-128` (at most 60 minutes)

The cells of the proposal, interleaved, the first alternating. Accept: typed `small` core and the
fan-out ladder at 4 and 7 workers within 5 % of 124.10's times or better; LDBC SF0.1 and SF1 at
4 workers not slower than the 124.13 tree under either idle state; no one-worker regression
beyond the two-fork noise.

### D4. The rule as built

`PhysicalOperator.exactWork(ExecutionContext)` replaces `morselCount`. Each counted source reads
its work from its installed shared state:
- the node scan: the rows its morsels cover, before visibility and masks;
- the hash-aggregate scan: the rows of all its partitions;
- the one-chunk accumulated-table scan: its rows, plus the row of nulls of an empty optional
  accumulate.

`Pipeline.workerCount(options, work)` returns `min(bound, ceil(work / rowsPerWorker))`, at least
one. A negative work keeps the bound. The bound is `min(threads, source parallelism)`, so one
thread always runs one worker. `ExecutionOptions.rowsPerWorker` accepts 1 to 2^24, and the
runner sets it with `scheduler.rowsPerWorker`.

The perf-harness delta keeps the scenario name "Minimum morsels per worker". OpenSpec keys a
MODIFIED requirement's scenarios by name and refuses to drop one, so only the scenario's content
changed. Its content now describes rows per worker.

The provisional W is 16 k rows. In the split regime, M = 8 morsels of 2048 rows is 16 k rows, so
16 k keeps 124.13's small-source counts on SF0.1. A 1 M-row table of 8 node groups gets every
thread.

### D5. Gate `gate-128` as run (replaces D3's cell list)

D3's full list does not fit one hour: three W values, both idle states, typed `small` core, both
LDBC scales and the fan-out ladder at 1, 4 and 7 workers. The kit's skip-before-start rule (change
125) also needs each phase's last cell's longest time to fit after the earlier cells. The gate
keeps the cells that can differ:

- **Typed `small` core, 4 and 7 workers:** HEAD against the 124.10 tree (`277451e`), shorter
  windows (`GATE_128_TYPED`). Accept within 5 %.
- **The fan-out ladder, 4 and 7 workers:** HEAD against 124.10, typed windows. Accept within 5 %.
  The 7-worker cells may be dropped.
- **Default idle states:** LDBC SF0.1 at 4 workers with 127 (`t127`, packed on instance A), HEAD
  and HEAD at W = 64 k; LDBC SF1 at 4 workers with 127 and HEAD. Accept HEAD / 127 within 1.03.
- **Shallow idle states:** LDBC SF1 at 4 workers with 127, HEAD and HEAD at W = 64 k (q21 and q22
  of 124.15). Accept within 1.03. This phase may be dropped.

The one-worker cells are not run: with one thread the bound is one worker whatever the rule, so
nothing on that path changed except one sum over the morsels per pipeline start. W = 256 k is not
run. On typed `small` at 4 workers it equals 16 k (1 M rows / 256 k = 4). On SF0.1 it gives one
worker to every table under 256 k rows, the M = 8 starvation in the other regime.

D2's choice: 16 k unless HEAD at 64 k is faster beyond the noise rule in some LDBC cell and
slower beyond it in none.

### Gate result (accepted 2026-11-15)

Instance A, `gate-128` 16:43-17:38 UTC. Every cell ran and no phase was dropped. Results were
the same in every pair.

| Cell | Queries | HEAD / base |
|---|---:|---:|
| Typed `small` core, 4 workers, HEAD / 124.10 | 92 | 0.991 |
| Typed `small` core, 7 workers, HEAD / 124.10 | 92 | 1.044 |
| Fan-out ladder, 4 workers, HEAD / 124.10 | 24 | 0.957 |
| Fan-out ladder, 7 workers, HEAD / 124.10 | 24 | 0.942 |
| LDBC SF0.1, 4 workers, default idle, HEAD / 127 | 30 | 0.814 |
| LDBC SF1, 4 workers, default idle, HEAD / 127 | 30 | 0.731 |
| LDBC SF1, 4 workers, shallow idle, HEAD / 127 | 30 | 0.977 |
| W = 64 k / 16 k, LDBC SF0.1, default idle | 30 | 1.082 |
| W = 64 k / 16 k, LDBC SF1, shallow idle | 30 | 0.992 |

124.15 measured typed `small` core at 2.54x (4 workers) and 3.38x (7 workers) slower than 124.10.
It is now within 1 % and 4.4 %. The fan-out ladder is 4-6 % faster than 124.10. Under the default
idle states, LDBC at 4 workers is 19 % faster at SF0.1 and 27 % faster at SF1.

D2's choice is **W = 16 k rows**. 64 k is slower beyond the noise rule at SF0.1 under the default
idle states and within the noise at SF1.
