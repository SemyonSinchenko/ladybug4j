# Native facts for the temporal hypotheses H1–H3 (verified at git tag v0.22.1 of ladybug/)

Change 103 records here the facts at tag `v0.22.1` (commit
`9e29cf5ef6b793a6d5684c57aa0d5330fd9dc928`) that confirm or reject the hypotheses of its
proposal, plus the facts its native runner and workload queries rest on. Paths are relative to
`ladybug/`, line numbers are at `v0.22.1`. Captures ran the released
`liblbug-linux-x86_64.tar.gz` (reported version `0.22.1`) through its C API on the
`small` temporal database (`datasets.py temporal --scale small`), from the exact text of the
named workload query in `benchmark/harness/workload/temporal/`, one native thread; trailing
spaces of the captured plan lines are removed.
`datasets.py --check-offline` parses only the `Verdict H<n>:` lines and requires a source
location or an `EXPLAIN` capture in each `## H<n>` section.

## H1: window predicates scan every edge

Verdict H1: rejected

The verdict follows the rule of the `benchmark/temporal-workload` spec (requirement
"Adjacency order and relationship statistics facts", scenario "Statistics prune edges"):
native rel scans do skip a relationship chunk by its merged minimum and maximum. The skip unit
is a whole node group, so in practice it skips nothing for a window inside the data's range;
see the PROFILE capture below. The class A queries stay in the workload.

Adjacency order:
- A COPY of a relationship table plans scan, `Partitioner`, `RelBatchInsert`, with no sort
  operator (`src/planner/plan/plan_copy.cpp:28-35`). The partition key is the bound-node
  offset shifted by `NODE_GROUP_SIZE_LOG2` (`src/processor/operator/partitioner.cpp:29`).
  Each worker appends rows in input order to local partition buffers and merges them into
  the shared buffer under a mutex when it finishes (`src/processor/operator/partitioner.cpp:130-151`,
  `src/processor/operator/partitioner.cpp:168-186`,
  `src/storage/table/in_mem_chunked_node_group_collection.cpp:35-48`), so with several
  threads rows of different input morsels land in finish order.
- `RelBatchInsert` places rows by a stable counting sort on the bound-node offset: lengths
  (`src/processor/operator/persistent/copy_rel_batch_insert.cpp:33-48`), start offsets
  (`src/processor/operator/persistent/rel_batch_insert.cpp:226-243`), the running CSR offset
  per node while the partition buffer is walked in order
  (`src/processor/operator/persistent/copy_rel_batch_insert.cpp:58-90`). After COPY a
  node's adjacency is therefore in partition-buffer (input) order, never ordered by an edge
  property.
- In-memory inserts append row indices per node and sort them only by in-memory row index,
  which is insertion order (`src/storage/table/csr_node_group.cpp:840-875`).
- CHECKPOINT copies each node's persistent list in order (minus deletions), then appends its
  in-memory inserts in CSR-index order, then gaps
  (`src/storage/table/csr_node_group.cpp:1438-1508`; in-memory-only groups
  `src/storage/table/csr_node_group.cpp:1635-1747`). Region selection only recomputes offsets
  and gaps (`src/storage/table/csr_node_group.cpp:1120-1183`). Adjacency after CHECKPOINT is
  in the same order as before it.

Relationship statistics:
- Every column chunk keeps min/max statistics, rel property columns included; the scan reads
  them merged over all segments of the chunk (`src/storage/table/column_chunk.cpp:197-206`,
  `src/storage/table/column_chunk_data.cpp:265-276`).
- `ChunkedNodeGroup::scan` checks them first and returns an empty selection when a column
  predicate rules out the merged range (`src/storage/table/chunked_node_group.cpp:284-307`,
  `src/storage/table/chunked_node_group.cpp:358-365`); a chunk with updates is always
  scanned. `ColumnConstantPredicate::checkZoneMap` decides `= <> > >= < <=` against the range
  (`src/storage/predicate/constant_predicate.cpp:24-78`).
- The optimizer sets these column predicates on non-recursive extends when `enable_zone_map`
  is on, its default (`src/optimizer/filter_push_down_optimizer.cpp:363-375`,
  `src/include/main/client_config.h:53`), and keeps the same predicates as FILTER operators
  above the extend (`src/optimizer/filter_push_down_optimizer.cpp:377-385`). Only
  `column <cmp> literal` converts; constant calls such as `timestamp('…')` fold to literals
  at bind time (`src/storage/predicate/column_predicate.cpp:59-139`,
  `src/binder/expression_binder.cpp:383-391`).
- The persistent CSR scan passes the whole persistent chunked group of the node group to
  `ChunkedNodeGroup::scan` (`src/storage/table/csr_node_group.cpp:657`,
  `src/storage/table/csr_node_group.cpp:683-684`), so the statistic covers the edges of all
  2^17 bound nodes of a node group (`CMakeLists.txt:181-183`). There is no per-node, per-list
  or per-page statistic: a window that overlaps the node group's range decodes and tests
  every edge of every bound node.
- Recursive extends get no column predicates (`src/optimizer/filter_push_down_optimizer.cpp:365-367`).

PROFILE of a window outside and an empty window inside the data's range on `small`, whose
1,003,650 transfers sit in one node group (box rows other than these counts omitted):

```
PROFILE MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2030-01-01 00:00:00') AND t.ts < timestamp('2030-01-02 00:00:00') RETURN count(*);
FILTER[3]          NumOutputTuples: 0
FILTER[2]          NumOutputTuples: 0
SCAN_REL_TABLE[1]  NumOutputTuples: 0
PROFILE MATCH (a:Account)-[t:Transfer]->(:Account) WHERE t.ts >= timestamp('2024-06-01 00:00:00') AND t.ts < timestamp('2024-06-01 00:00:00.000001') RETURN count(*);
FILTER[3]          NumOutputTuples: 0
FILTER[2]          NumOutputTuples: 944292
SCAN_REL_TABLE[1]  NumOutputTuples: 1003650
```

## H2: a predicate over two edges runs after both extends, on flattened input

Verdict H2: confirmed

- WHERE conjuncts attach once the subgraph covers their variables
  (`src/planner/plan/plan_join_order.cpp:1221-1240`), so `t2.ts > t1.ts` attaches after the
  extend that binds `t2`.
- `Planner::appendFilter` first flattens every unflat group the predicate depends on except
  one, then appends the FILTER (`src/planner/plan/append_filter.cpp:15-25`,
  `src/planner/operator/factorization/flatten_resolver.cpp:48-64`). Both rel groups are unflat
  after their extends, so one is flattened.
- A comparison between two columns does not become a column predicate, and push-down stops at
  FLATTEN (`src/optimizer/filter_push_down_optimizer.cpp:44-77`).

`EXPLAIN` of `b01_relay_pair` (bottom-up: `SCAN_REL_TABLE[1]` t1, `SCAN_REL_TABLE[2]` t2,
`FLATTEN[3]`, then `FILTER[4]` `t2.ts > t1.ts` and `FILTER[5]` the time gap; the operator
evaluating the predicate over both edges is `FILTER[4]`):

```
┌───────────────────────────────────────────┐
│┌─────────────────────────────────────────┐│
││              Physical Plan              ││
│└─────────────────────────────────────────┘│
└───────────────────────────────────────────┘
┌───────────────────────────────────────────┐
│           RESULT_COLLECTOR[13]            │
│   -------------------------------------   │
│            Expressions: pairs             │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│              PROJECTION[12]               │
│   -------------------------------------   │
│            Expressions: pairs             │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│            AGGREGATE_SCAN[11]             │
│   -------------------------------------   │
│             Aggregate: pairs              │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│          AGGREGATE_FINALIZE[10]           │
│   -------------------------------------   │
│             Aggregate: pairs              │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│               AGGREGATE[9]                │
│   -------------------------------------   │
│             Aggregate: pairs              │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│               PROJECTION[8]               │
│   -------------------------------------   │
│               Expressions:                │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│                 FILTER[7]                 │
│   -------------------------------------   │
│   GREATER_THAN_EQUALS(*(CAST(t2.amount)   │
│                 1.100000)                 │
│              CAST(t1.amount)              │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│                 FILTER[6]                 │
│   -------------------------------------   │
│           LESS_THAN(t2.amount)            │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│                 FILTER[5]                 │
│   -------------------------------------   │
│            LESS_THAN(-(t2.ts)             │
│           TO_INTERVAL(6 hours))           │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│                 FILTER[4]                 │
│   -------------------------------------   │
│            GREATER_THAN(t2.ts)            │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│                FLATTEN[3]                 │
│   -------------------------------------   │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│             SCAN_REL_TABLE[2]             │
│   -------------------------------------   │
│             Tables: Transfer              │
│                 Alias: t2                 │
│         Direction: (b)-[t2]->(c)          │
│           Properties: t2.amount           │
│                   t2.ts                   │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│             SCAN_REL_TABLE[1]             │
│   -------------------------------------   │
│             Tables: Transfer              │
│                 Alias: t1                 │
│         Direction: (b)<-[t1]-(a)          │
│           Properties: t1.amount           │
│                   t1.ts                   │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└─────────────────────┬─────────────────────┘
┌─────────────────────┴─────────────────────┐
│            SCAN_NODE_TABLE[0]             │
│   -------------------------------------   │
│              Tables: Account              │
│                 Alias: b                  │
│   -------------------------------------   │
│            NumOutputTuples: 0             │
│   -------------------------------------   │
│          ExecutionTime: 0.000000          │
│   -------------------------------------   │
│            TotalTime: 0.000000            │
└───────────────────────────────────────────┘

```

## H3: a pairwise condition over a path filters enumerated paths

Verdict H3: confirmed

- A recursive pattern's own predicates `(r, n | WHERE …)` are split on AND and each conjunct
  may depend on the rel or the node, not both (`src/binder/bind/bind_graph_pattern.cpp:525-559`);
  they are evaluated per scanned edge batch during traversal (`src/graph/on_disk_graph.cpp:255-270`)
  and cannot relate consecutive edges.
- The recursive extend is `RECURSIVE_EXTEND` (`VAR_LEN_JOINS`), then `PATH_PROPERTY_PROBE` and
  hash joins back to the bound nodes (`src/planner/plan/append_extend.cpp:145-232`); paths are
  written out completely by `PathsOutputWriter` (`src/function/gds/output_writer.cpp:261-288`).
- Push-down does not enter recursive extends and stops at `RECURSIVE_EXTEND` and
  `PATH_PROPERTY_PROBE` (`src/optimizer/filter_push_down_optimizer.cpp:44-66`,
  `src/optimizer/filter_push_down_optimizer.cpp:365-367`). A predicate over `rels(p)` is a
  FILTER over every path up to the bound.

`EXPLAIN` of `c05_paths_k3_count` (`FILTER[21]` is the `all(…)` quantifier and `FILTER[22]`
the total window; both sit above `HASH_JOIN_PROBE[19]`, so the path predicate runs after
`RECURSIVE_EXTEND[6]` has produced every path up to the bound):

```
┌─────────────────────────────────────────────────┐
│┌───────────────────────────────────────────────┐│
││                 Physical Plan                 ││
│└───────────────────────────────────────────────┘│
└─────────────────────────────────────────────────┘
┌─────────────────────────────────────────────────┐
│              RESULT_COLLECTOR[28]               │
│   -------------------------------------------   │
│               Expressions: paths                │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                 PROJECTION[27]                  │
│   -------------------------------------------   │
│               Expressions: paths                │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│               AGGREGATE_SCAN[26]                │
│   -------------------------------------------   │
│                Aggregate: paths                 │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│             AGGREGATE_FINALIZE[25]              │
│   -------------------------------------------   │
│                Aggregate: paths                 │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                  AGGREGATE[24]                  │
│   -------------------------------------------   │
│                Aggregate: paths                 │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                 PROJECTION[23]                  │
│   -------------------------------------------   │
│                  Expressions:                   │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                   FILTER[22]                    │
│   -------------------------------------------   │
│   LESS_THAN(-(LIST_EXTRACT(PROPERTIES(RELS(p)   │
│                       ts)                       │
│                      +(0)                       │
│         LIST_EXTRACT(PROPERTIES(RELS(p)         │
│                       ts)                       │
│                       1))                       │
│             TO_INTERVAL(24 hours))              │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                   FILTER[21]                    │
│   -------------------------------------------   │
│                     -(+(0)                      │
│                       1))                       │
│              i->properties(rels(p)              │
│        'ts')[i + 1] > properties(rels(p)        │
│                    'ts')[i])                    │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│                   FLATTEN[20]                   │
│   -------------------------------------------   │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │
│   -------------------------------------------   │
│             ExecutionTime: 0.000000             │
│   -------------------------------------------   │
│               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐
│               HASH_JOIN_PROBE[19]               │
│   -------------------------------------------   │
│                   Keys: b._ID                   │
│   -------------------------------------------   │
│               NumOutputTuples: 0                │                                                    ────────────────────────────────────────────────────                                                    ──────────────────────────────────────────────────────────────────────────────┐
│   -------------------------------------------   │                                                                                                                                                                                                                                          │
│             ExecutionTime: 0.000000             │                                                                                                                                                                                                                                          │
│   -------------------------------------------   │                                                                                                                                                                                                                                          │
│               TotalTime: 0.000000               │                                                                                                                                                                                                                                          │
└────────────────────────┬────────────────────────┘                                                                                                                                                                                                                                          │
┌────────────────────────┴────────────────────────┐                                                                                                                                                                                                                 ┌────────────────────────┴────────────────────────┐
│               HASH_JOIN_PROBE[15]               │                                                                                                                                                                                                                 │               HASH_JOIN_BUILD[18]               │
│   -------------------------------------------   │                                                                                                                                                                                                                 │   -------------------------------------------   │
│                   Keys: a._ID                   │                                                                                                                                                                                                                 │                   Keys: b._ID                   │
│   -------------------------------------------   │                                                                                                                                                                                                                 │                  Payloads: b.id                 │
│               NumOutputTuples: 0                │                                                                                                                                                                                                                 │                   b.createdAt                   │
│   -------------------------------------------   │────────────────────────────────────────────────────                                                                                                        ──────────────────────────┐                          │   -------------------------------------------   │
│             ExecutionTime: 0.000000             │                                                                                                                                                                                      │                          │               NumOutputTuples: 0                │
│   -------------------------------------------   │                                                                                                                                                                                      │                          │   -------------------------------------------   │
│               TotalTime: 0.000000               │                                                                                                                                                                                      │                          │             ExecutionTime: 0.000000             │
│                                                 │                                                                                                                                                                                      │                          │   -------------------------------------------   │
│                                                 │                                                                                                                                                                                      │                          │               TotalTime: 0.000000               │
└────────────────────────┬────────────────────────┘                                                                                                                                                                                      │                          └────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐                                                                                                                                                             ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐
│             PATH_PROPERTY_PROBE[11]             │                                                                                                                                                             │               HASH_JOIN_BUILD[14]               │ │                 SEMI_MASKER[17]                 │
│   -------------------------------------------   │                                                                                                                                                             │   -------------------------------------------   │ │   -------------------------------------------   │
│   -------------------------------------------   │                                                                                                                                                             │                   Keys: a._ID                   │ │         Operators: RECURSIVE_EXTEND[6]          │
│               NumOutputTuples: 0                │                                                                                                                                                             │              Payloads: a.createdAt              │ │   -------------------------------------------   │
│   -------------------------------------------   │                                                                                                                                                             │                      a.id                       │ │               NumOutputTuples: 0                │
│             ExecutionTime: 0.000000             │──────────────────────────┬───────────────────────────────────────────────────┬───────────────────────────────────────────────────┐                          │   -------------------------------------------   │ │   -------------------------------------------   │
│   -------------------------------------------   │                          │                                                   │                                                   │                          │               NumOutputTuples: 0                │ │             ExecutionTime: 0.000000             │
│               TotalTime: 0.000000               │                          │                                                   │                                                   │                          │   -------------------------------------------   │ │   -------------------------------------------   │
│                                                 │                          │                                                   │                                                   │                          │             ExecutionTime: 0.000000             │ │               TotalTime: 0.000000               │
│                                                 │                          │                                                   │                                                   │                          │   -------------------------------------------   │ │                                                 │
│                                                 │                          │                                                   │                                                   │                          │               TotalTime: 0.000000               │ │                                                 │
└────────────────────────┬────────────────────────┘                          │                                                   │                                                   │                          └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘
┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐
│             TABLE_FUNCTION_CALL[10]             │ │               HASH_JOIN_BUILD[1]                │ │               HASH_JOIN_BUILD[5]                │ │                  DUMMY_SINK[9]                  │ │                 SEMI_MASKER[13]                 │ │               SCAN_NODE_TABLE[16]               │
│   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │
│              Function: READ_FTABLE              │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │         Operators: RECURSIVE_EXTEND[6]          │ │                 Tables: Account                 │
│                Expressions: a._ID               │ │               NumOutputTuples: 0                │ │               NumOutputTuples: 0                │ │               NumOutputTuples: 0                │ │   -------------------------------------------   │ │                    Alias: b                     │
│                      b._ID                      │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │               NumOutputTuples: 0                │ │                Properties: b.id                 │
│                      +(0)                       │ │             ExecutionTime: 0.000000             │ │             ExecutionTime: 0.000000             │ │             ExecutionTime: 0.000000             │ │   -------------------------------------------   │ │                   b.createdAt                   │
│                   pathNodeIDs                   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │             ExecutionTime: 0.000000             │ │   -------------------------------------------   │
│                   pathEdgeIDs                   │ │               TotalTime: 0.000000               │ │               TotalTime: 0.000000               │ │               TotalTime: 0.000000               │ │   -------------------------------------------   │ │               NumOutputTuples: 0                │
│   -------------------------------------------   │ │                                                 │ │                                                 │ │                                                 │ │               TotalTime: 0.000000               │ │   -------------------------------------------   │
│               NumOutputTuples: 0                │ │                                                 │ │                                                 │ │                                                 │ │                                                 │ │             ExecutionTime: 0.000000             │
│   -------------------------------------------   │ │                                                 │ │                                                 │ │                                                 │ │                                                 │ │   -------------------------------------------   │
│             ExecutionTime: 0.000000             │ │                                                 │ │                                                 │ │                                                 │ │                                                 │ │               TotalTime: 0.000000               │
│   -------------------------------------------   │ │                                                 │ │                                                 │ │                                                 │ │                                                 │ │                                                 │
│               TotalTime: 0.000000               │ │                                                 │ │                                                 │ │                                                 │ │                                                 │ │                                                 │
└─────────────────────────────────────────────────┘ └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘ └─────────────────────────────────────────────────┘
                                                    ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐
                                                    │               SCAN_NODE_TABLE[0]                │ │                  PROJECTION[4]                  │ │                 SEMI_MASKER[8]                  │ │               SCAN_NODE_TABLE[12]               │
                                                    │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │ │   -------------------------------------------   │
                                                    │                 Tables: Account                 │ │                Expressions: r.ts                │ │          Operators: SCAN_NODE_TABLE[0]          │ │                 Tables: Account                 │
                                                    │                    Alias: _                     │ │                    r.amount                     │ │                SCAN_NODE_TABLE[2]               │ │                    Alias: a                     │
                                                    │                Properties: _.id                 │ │                   r.currency                    │ │   -------------------------------------------   │ │             Properties: a.createdAt             │
                                                    │                   _.createdAt                   │ │                    r.channel                    │ │               NumOutputTuples: 0                │ │                      a.id                       │
                                                    │   -------------------------------------------   │ │                      r._ID                      │ │   -------------------------------------------   │ │   -------------------------------------------   │
                                                    │               NumOutputTuples: 0                │ │   -------------------------------------------   │ │             ExecutionTime: 0.000000             │ │               NumOutputTuples: 0                │
                                                    │   -------------------------------------------   │ │               NumOutputTuples: 0                │ │   -------------------------------------------   │ │   -------------------------------------------   │
                                                    │             ExecutionTime: 0.000000             │ │   -------------------------------------------   │ │               TotalTime: 0.000000               │ │             ExecutionTime: 0.000000             │
                                                    │   -------------------------------------------   │ │             ExecutionTime: 0.000000             │ │                                                 │ │   -------------------------------------------   │
                                                    │               TotalTime: 0.000000               │ │   -------------------------------------------   │ │                                                 │ │               TotalTime: 0.000000               │
                                                    │                                                 │ │               TotalTime: 0.000000               │ │                                                 │ │                                                 │
                                                    └─────────────────────────────────────────────────┘ └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘ └─────────────────────────────────────────────────┘
                                                                                                        ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐
                                                                                                        │                SCAN_REL_TABLE[3]                │ │             TABLE_FUNCTION_CALL[7]              │
                                                                                                        │   -------------------------------------------   │ │   -------------------------------------------   │
                                                                                                        │                Tables: Transfer                 │ │              Function: READ_FTABLE              │
                                                                                                        │                    Alias: r                     │ │                Expressions: a._ID               │
                                                                                                        │             Direction: (_)-[r]->(_)             │ │                      b._ID                      │
                                                                                                        │                Properties: r.ts                 │ │                      +(0)                       │
                                                                                                        │                    r.amount                     │ │                   pathNodeIDs                   │
                                                                                                        │                   r.currency                    │ │                   pathEdgeIDs                   │
                                                                                                        │                    r.channel                    │ │   -------------------------------------------   │
                                                                                                        │                      r._ID                      │ │               NumOutputTuples: 0                │
                                                                                                        │   -------------------------------------------   │ │   -------------------------------------------   │
                                                                                                        │               NumOutputTuples: 0                │ │             ExecutionTime: 0.000000             │
                                                                                                        │   -------------------------------------------   │ │   -------------------------------------------   │
                                                                                                        │             ExecutionTime: 0.000000             │ │               TotalTime: 0.000000               │
                                                                                                        │   -------------------------------------------   │ │                                                 │
                                                                                                        │               TotalTime: 0.000000               │ │                                                 │
                                                                                                        └────────────────────────┬────────────────────────┘ └────────────────────────┬────────────────────────┘
                                                                                                        ┌────────────────────────┴────────────────────────┐ ┌────────────────────────┴────────────────────────┐
                                                                                                        │               SCAN_NODE_TABLE[2]                │ │               RECURSIVE_EXTEND[6]               │
                                                                                                        │   -------------------------------------------   │ │   -------------------------------------------   │
                                                                                                        │                 Tables: Account                 │ │                  VAR_LEN_JOINS                  │
                                                                                                        │                    Alias: _                     │ │   -------------------------------------------   │
                                                                                                        │   -------------------------------------------   │ │               NumOutputTuples: 0                │
                                                                                                        │               NumOutputTuples: 0                │ │   -------------------------------------------   │
                                                                                                        │   -------------------------------------------   │ │             ExecutionTime: 0.000000             │
                                                                                                        │             ExecutionTime: 0.000000             │ │   -------------------------------------------   │
                                                                                                        │   -------------------------------------------   │ │               TotalTime: 0.000000               │
                                                                                                        │               TotalTime: 0.000000               │ │                                                 │
                                                                                                        └─────────────────────────────────────────────────┘ └─────────────────────────────────────────────────┘

```

## Timed window of the native runner

`Connection::query` and `Connection::execute` return after the plan has run and the
auto-transaction has committed; the result is a filled `FactorizedTable` and nothing streams.
- `ClientContext::executeNoLock` runs the plan inside `runFuncInTransaction` and commits before
  it returns (`src/main/client_context.cpp:772-888`, `src/main/client_context.cpp:917-939`).
- `QueryProcessor::execute` schedules the task tree, waits for it, and returns
  `sink->getQueryResult()` (`src/processor/processor.cpp:68-91`,
  `src/common/task_system/task_scheduler.cpp:59-110`).
- `ResultCollector::getQueryResult` wraps the filled `FactorizedTable` in a
  `MaterializedQueryResult`, which only iterates it
  (`src/processor/operator/result_collector.cpp:116-118`,
  `src/main/query_result/materialized_query_result.cpp:16-19`).
- `lbug_connection_execute` calls `executeWithParams` synchronously
  (`src/c_api/connection.cpp:193-215`).

The native runner therefore times `lbug_connection_execute` alone and drains the result after
the timer stops.

## Cypher at the tag that the workload depends on

- List indexing is 1-based; a negative index counts from the end; 0 or out of range throws
  (`src/include/function/list/functions/list_extract_function.h:14-41`).
- `range(a, b)` includes both ends (`src/function/list/list_range_function.cpp:11-51`), so
  `range(1, length(p) - 1)` is empty for a path of length 1.
- `rels(p)` returns the path's rels in hop order, source to destination
  (`src/function/path/rels_function.cpp:12-29`, `src/function/gds/output_writer.cpp:345-384`).
  `rels(p)[i].ts` is a parser error, because a property lookup binds only to an atom and
  nothing may follow a list operator (`src/antlr4/Cypher.g4:577-583`,
  `src/antlr4/Cypher.g4:606-607`). The workload reads timestamps as
  `properties(rels(p), 'ts')[i]` (`src/include/function/path/vector_path_functions.h:46-50`,
  `src/function/path/properties_function.cpp:23-48`).
- `all(x IN list WHERE …)` is a list lambda; a NULL predicate counts as false and `all` over an
  empty list is true (`src/antlr4/Cypher.g4:621-632`, `src/function/list/list_all.cpp:9-23`,
  `src/function/list/quantifier_functions.cpp:13-66`).
- The default path semantic is WALK; the grammar accepts `TRAIL` and `ACYCLIC` but has no
  `WALK` keyword, so the workload leaves the semantic implicit
  (`src/include/common/enums/path_semantic.h:9-13`, `src/antlr4/Cypher.g4:499-504`,
  `src/parser/transform/transform_graph_pattern.cpp:99-127`,
  `src/binder/bind/bind_graph_pattern.cpp:589`). The upper bound defaults to and may not
  exceed `var_length_extend_max_depth`, 30 (`src/include/main/client_config.h:50`).
- `TIMESTAMP - TIMESTAMP` is an INTERVAL (`src/function/vector_arithmetic_functions.cpp:171-173`).
  INTERVAL `<` and `>` normalize months and days before comparing, `=` compares the raw fields
  (`src/common/types/interval_t.cpp:23-46`); the workload compares intervals only with `<`.
- A literal such as `1.08` is DOUBLE (`src/parser/transform/transform_expression.cpp:690-701`).
- `sum` and `max` do not bind for DECIMAL: DECIMAL is not among the numerical type IDs and
  aggregates match type IDs exactly (`src/function/aggregate/sum.cpp:8-14`,
  `src/common/types/types.cpp:1267-1273`, `src/function/built_in_function_utils.cpp:513-527`).
  The workload sums `CAST(t.amount * 100 AS INT64)`, exact cents.
