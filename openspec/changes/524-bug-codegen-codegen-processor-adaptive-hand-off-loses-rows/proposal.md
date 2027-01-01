# Proposal: Adaptive path hand-off loses or repeats rows over walk results

Status: draft stub, found while investigating ic10 for change 523 (2027-01-01); not implemented;
unplaced.

## Why

Wrong results, nondeterministic, in the default codegen mode. On LDBC SF0.1 (laptop dev container,
current tree with changes 516 and 517, one process, the queries repeated in one session):

| query | `INTERPRETED` | `TIERED` | `EAGER` (1 worker) | `ADAPTIVE` (default) |
|---|---|---|---|---|
| `MATCH (person:Person)-[:knows*2..2]-(friend:Person) WHERE friend.ID > person.ID RETURN count(*)` | 787314 ×3 | - | - | 787314, 786706, 789523 |
| same walk, `WHERE friend.ID % 7 = person.ID % 3` | 239929 ×3 | - | - | 239929, 240227, 240200 |
| same walk, `WHERE EXISTS { MATCH (friend)-[:knows]-(person) }` | 139716 ×6 | 139716 ×3 | 139716 ×6 | 139753, 139921, 139696, 139724, 139694, ... |
| same walk, `WHERE NOT EXISTS { ... }` | - | - | - | 1,462,679 to 1,503,146; the fixed two-hop form gives 1,463,058 every time |

`VERIFY` mode returned the right count six times. With one worker (`ExecutionOptions.withThreads(1)`)
or without parallel walk sources the counts still vary, so the cause is not worker concurrency. The
same filters over plans without a recursive extend (`(p)-[:knows]-()-[:knows]-(f)`, comment scans,
`commentHasCreator` joins) were stable under `ADAPTIVE`. Only the first executions of a statement are
wrong, before the preferred path settles. A positive `EXISTS` over likeComment returned 1,603,111,
more rows than the walk has (1,602,774), so rows are repeated as well as lost.

Plan shape of the first query: `TABLE_FUNCTION_CALL` over the recursive extend's accumulated table
(unflat chunk 0), two `HASH_JOIN_PROBE`s writing payloads into that chunk, then the generated
expression stage `[FILTER, PROJECTION]` feeding `SimpleAggregate`. Candidates: the two-way per-morsel
hand-off of change 411-7 (`HandOffTap` hands the boundary batch to the other path), warm-up on shadow
batches (411-6, 411-14) evaluating a batch that the accumulated-table source then reuses, or the
path switch within one source morsel of the table-function scan (several batches per morsel). In
`ADAPTIVE` mode since change 411-10 (commit `5d1d3b9`, 2026-12-29), so the maintainer's benchmark
commit `92c580d` has it and `86912b8` did not.

## What Changes (candidate)

- Reproduce in a `codegen` test over an in-memory walk with forced path switches at every morsel
  boundary (a `Fault` that alternates paths), and compare with the interpreted count.
- Fix the hand-off so each input row is evaluated exactly once by exactly one path, whatever the
  source; add the accumulated-table source to the hand-off differential tests.

## Capabilities

### Modified Capabilities
- `codegen/fused-stages`: the adaptive hand-off scenarios gain a source that yields several batches
  per morsel (the accumulated table of a recursive extend).

## Impact

`codegen` (`AdaptiveRegionState`, `HandOffTap`), possibly `processor` (table-function scan
morsels); every benchmark row with a walk under the default mode.
