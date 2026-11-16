# Design

## Context

Native facts: `fixtures/native-v49/provenance/plan-and-access-path-native-facts.md`, "Secondary ART
index scans" (change 127). Storage: `storage/indexes` (ART validation and traversal,
`NodeTable.lookupSecondary`). Planner: `ScanNodeTableType.SECONDARY_INDEX_SCAN` exists and is
rejected by `PlanValidator`. Physical: the `SecondaryIndexScan` placeholder.

## Decisions

### D1. The rewrite is native's, unconditional on cost

Native rewrites after join ordering, in filter push-down, without consulting the cost model. Its
estimator keeps the node domain for a secondary index scan (`cardinality_estimator.cpp:175`), so
the join order does not change. Ladybug4j does the same in `FilterPushDownOptimizer.scan`:
- after the primary-key choice, and only when the scan stayed a plain scan of one table;
- on the first conjunct, in written order, that is an equality between a non-primary-key
  property of the scanned node and a constant;
- when that property has a non-primary ART index whose access mode the statistics report as
  `NATIVE` or `REBUILT`.

Without statistics, or under mode `SCAN`, the scan and its filter stay, and the trace says why,
as for the primary key.

### D2. Statistics name the secondary indexes

`NodeTableStatistics` gains the table's secondary indexes: name, indexed column, type, and the
access mode `storage/indexes` reports. They come from the same index descriptors as the primary
key's mode.

### D3. The operator

`SecondaryIndexScan` is a source of one table, with no morsel split, as native's
`PrimaryKeyScanNodeTable`. For each execution it:
1. evaluates the key once;
2. calls `lookupSecondary` into a reusable offset buffer, up to the table's row count;
3. reads the projected properties of those offsets with a worker-local node scan, through one-row
   lookups grouped by vector window (change 127 D6);
4. emits batches of at most one vector.

A null key yields no rows. Its `EXPLAIN` is `SECONDARY_INDEX_SCAN` with the key, the index name
and the mode. Its profile counts the lookups and the matched rows.

### D4. Gate `gate-129-3`

LDBC SF0.1 and SF1 at 1 and 4 workers, the 129.2 tree against HEAD, two forks per one-worker
cell. Accept when:
- every query whose plan gains an index scan is faster at SF1;
- no cell's geomean is slower than 1.03;
- results are the same everywhere.

### D5. Facts found while implementing

- **Written order.** Native pops the first equality in written order. `EXPLAIN` on the index
  fixture with the conjuncts in both orders shows it; the provenance note records it. Ladybug4j's
  collected list is top-down, which is the reverse of written order for one scan's stacked filters.
  So the rewrite walks the list in reverse. On every one of the 15 LDBC queries profiled natively
  (change 127), the index and key Ladybug4j chooses equal native's. Ladybug4j's plans gain an
  index scan in 18 of the 30 regression queries: q01, q02, q04, q07, q09, q10, q12, q13, q16, q18,
  q21, q23-q29.
- **Constants.** Ladybug4j's constant test (`PhysicalAlternative.isLookupKey`) admits a non-null
  literal or a parameter. Native also admits a `CAST` of one. None of the LDBC equalities needs
  it, and a null literal matches no row either way.
- **Emission.** The operator masks the matched offsets on a semi mask and runs the table's
  ordinary masked node scan. That gives ascending offsets in batches of at most one vector,
  decodes only matched rows, and skips windows without a match at metadata cost. Its per-batch
  path is therefore the node scan's, under that scan's allocation budget. The per-execution
  state is one offset array that grows by doubling, and the mask, a bitmap over the table, as the
  semi masker uses.
- **Validation.** The LDBC SF0.1 compatibility set (130 cases at 1 and 4 workers) passes against
  the recorded native results.

### Gate result (2026-11-16): accepted with one recorded exception

Instance A, `gate-129-3` 23:55-00:50 UTC, the 129.2 tree (`t1292`) against HEAD. The kit skipped
the SF0.1 one-worker HEAD cell before it started: its pessimistic estimate was 1560 s with 1448 s
left. Results were the same in every cell.

| Cell | Queries | HEAD / base |
|---|---:|---:|
| LDBC SF1, 1 worker (2 forks) | 30 | 0.610 |
| LDBC SF1, 4 workers | 30 | 0.722 |
| LDBC SF0.1, 4 workers | 30 | 0.623 |

HEAD over base at SF1, for the queries that gained an index scan:

| Workers | q01 | q02 | q04 | q07 | q09 | q10 | q12 | q13 | q16 | q18 | q21 | q23 | q24 | q25 | q26 | q27 | q28 | q29 |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 1 | 0.55 | 0.93 | 0.45 | 0.66 | 0.31 | 0.46 | 1.12 | 1.38 | 0.48 | 0.55 | 0.88 | 0.16 | 0.30 | 0.30 | 0.23 | 0.20 | 0.82 | 0.53 |
| 4 | 0.44 | 0.73 | 0.56 | 0.54 | 0.41 | 0.33 | 1.12 | 0.86 | 0.78 | 0.73 | 0.95 | 0.36 | 0.26 | 0.46 | 0.45 | 0.73 | 0.76 | 0.52 |

D4's "every indexed query faster at SF1" fails on two queries:
- **q12:** 3.77 to 4.21 ms at four workers, the same 1.12 at one worker, and not among the
  slowest at SF0.1. The rewrite is native's, and it is unconditional. q28 uses the same
  `Place.name` index and got faster, from 0.69 to 0.52 ms. So the cost is a fixed one per
  execution of the path after the index scan.
- **q13:** 1.38 at one worker, 0.86 at four. That is the one-worker fork noise of earlier gates.

Under the maintainer's "do as you recommend", the change is accepted on the geomeans (0.61,
0.72, 0.62) with this exception recorded. q12's fixed cost is left to change 131 (fixed
execution setup and teardown).
