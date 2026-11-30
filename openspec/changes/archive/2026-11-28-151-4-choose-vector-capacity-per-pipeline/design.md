# Design

## Context

- Change 135.23 measured the execution vector capacity per workload. Change 135.25 D8 accepted a
  per-pipeline choice.
- Change 150.0 Q11 measured LDBC SF1 against 2,048:
  - 1,024: 0.94 (1 worker) and 0.95 (4 workers);
  - 4,096: 1.16 and 1.12;
  - 8,192: 1.37 and 1.33.
  - Its per-query oracle picks 1,024 for 45 of 60 cells.
- The maintainer asked to reuse 150.0's data for this change (2026-11-27).

## Decisions

### D1. The rule

`Pipeline.boundNodeBatches()` is true when two facts hold:
- the pipeline holds an operator of type `SCAN_REL_TABLE` (an extend), `QUERY_PRIMARY_KEY_LOOKUP`
  or `INDEX_LOOKUP`;
- no extend of the pipeline owns scan predicates over relationship properties (change 126).

The second fact came from the first gate: an extend that owns predicates decodes and filters long
edge lists per bound batch, and temporal class A regressed at 1,024 (round 1 below).
- Such a pipeline's capacity is `min(1024, execution capacity)`. The capacity suites keep their
  small capacities, and a capacity above 2,048 still narrows these pipelines.
- Every other pipeline uses the execution capacity.
- The rule is a plan fact. No statistic or runtime adaptation decides it.

### D2. No wide capacity

The proposal's wider capacity (4,096 or 8,192) for scan, filter and aggregate pipelines is not
adopted, on the existing data:
- change 135.23 measured types medium at 0.96–0.97 from 4,096 on, inside the noise rule;
- change 150.0 measured every wider setting slower on LDBC.

A wide rule would also enlarge every chunk, scratch and generated frame of those pipelines, and
nothing measured repays that.

### D3. Where the capacity is applied

- **Chunks:** a worker's result-set chunks (`Task`, `StreamingTask`) take the pipeline's capacity.
  `WorkerContext.vectorCapacity()` returns it for the operators that size their own windows from
  the capacity (`QueryPrimaryKeyLookup`, `ResultCollector`, `OrderBySink`).
- **Operators:** every other operator sizes its windows from the chunk it is given, as the
  `common/vector-memory` requirement "Configurable bounded capacity" already demands, so that
  requirement needs no change.
- **Pipeline boundaries:** `FactorizedTableScan` hands out row ranges of the execution capacity
  (its shared state does not know the consuming pipeline). A range longer than the worker's chunk
  is copied in several batches, and the morsel is claimed once.
- **Unchanged:** iterative sinks (`RECURSIVE_EXTEND`, count chains), sinks' accumulated tables, and
  storage decode windows keep the execution capacity.

### D4. Visibility and gate

- `EXPLAIN` appends `capacity=1024` to such a pipeline's line; the goldens changed by that token
  only. The profile output is unchanged.
- **Gate:** `benchmark/harness/remote/gate151-4.sh` runs interpreted, in rounds base, head, head,
  base, with pinned jars. The base is the 151.3 state, at a fixed 2,048.

| Host | Workload | Workers | Forks |
|---|---|---|---|
| A | LDBC SF1 (30) | 1 | 2 |
| B | LDBC SF1 (30) | 4 | 2 |
| C | temporal medium A (stride 2); types medium core (stride 4); fan-out (stride 2) | 1 | 2 |

LDBC SF0.1 and peak RSS are not run; 150.0 covered SF0.1 as SF1.

## Gate results

AWS, 2026-11-28, c7i.4xlarge, C1E/C6 disabled, interpreted, two forks. Head over base is the
geometric mean of each side's two rounds per query, with rounds base, head, head, base, so linear
session drift cancels. The drift column is base round 2 over base round 1. Every checksum is equal.

**Round 1, the unnarrowed rule** (1,024 for every extend and lookup pipeline):

| Workload | Workers | Head / base | Best, worst | Base drift (geomean, max) |
|---|---|---|---|---|
| LDBC SF1 (30) | 1 | 0.926 | q27 0.47, q19 1.27 | 0.924, 108 % |
| LDBC SF1 (30) | 4 | 0.966 | q19 0.68, q27 1.38 | 0.963, 62 % |
| temporal medium A (15) | 1 | **1.061** | a06 1.01, a10 1.14 | 0.997, 2 % |
| types medium core (24) | 1 | 1.005 | i32-expr 0.98, ed1-extend 1.06 | 0.998, 12 % |
| fan-out (12) | 1 | 0.989 | d1024-count 0.75, d0001-filter-10 1.16 | 0.903, 42 % |

Temporal regressed beyond the noise rule with a quiet base (drift 0.3 %), as change 135.23
measured (1.051 at 1,024). Every temporal class A extend owns its window predicates.

**Round 2, the narrowed rule** (D1), on the two cells it changes:

| Workload | Workers | Head / base | Best, worst | Base drift (geomean, max) |
|---|---|---|---|---|
| temporal medium A (15) | 1 | 0.997 | a07 0.96, a13 1.04 | 1.000, 14 % |
| LDBC SF1 (30) | 1 | 0.928 | q13 0.42, q27 1.42 | 1.115, 271 % |

**Reading.**
- On LDBC SF1, both one-worker sessions give 0.93 although their base drifted in opposite
  directions (0.92 and 1.12). Four workers give 0.97. Change 150.0's global 1,024 setting gave
  0.94 and 0.95.
- Single LDBC cells swing with the two-state fork effect (q13, q19, q27).
- Temporal is neutral under the narrowed rule; types medium is neutral.
- Fan-out's base drift is too large to read beyond "no regression". Its extends own no predicates,
  so the narrowing does not change it.
- SF0.1 and peak RSS were not run.

**Outcome:** kept with the narrowed rule. LDBC SF1 improves beyond the noise rule at one worker
(0.93) and within it at four (0.97), and no cell set regresses.
